package com.soulmask.cam.ar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.Image
import android.util.Log
import com.soulmask.cam.config.EffectSettings
import java.io.File
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * In-place CPU processor for NV21 (Camera1 onPreviewFrame) and YUV_420_888 (Camera2 ImageReader).
 * WeChat and QQ VoIP video calls capture frames via these CPU callbacks, so editing the YUV buffer
 * directly ensures BOTH local preview and remote video receive the beauty + cat ears + mask effect.
 */
class YuvFrameProcessor(moduleContext: Context, hostCacheDir: File?) {

    private val faceTracker = FaceTracker(moduleContext, hostCacheDir)
    private val catEarsSprite: YuvSprite? = loadSprite(moduleContext, "cat_ears.png", 256, 128)
    private val blackMaskSprite: YuvSprite? = loadSprite(moduleContext, "black_mask.png", 256, 192)

    private class YuvSprite(
        val w: Int,
        val h: Int,
        val yData: ByteArray,
        val uData: ByteArray,
        val vData: ByteArray,
        val alpha: IntArray // 0..255
    )

    private fun loadSprite(ctx: Context, assetName: String, dstW: Int, dstH: Int): YuvSprite? {
        return try {
            val raw = ctx.assets.open(assetName).use { BitmapFactory.decodeStream(it) } ?: return null
            val bmp = Bitmap.createScaledBitmap(raw, dstW, dstH, true)
            if (bmp != raw) raw.recycle()
            val pixels = IntArray(dstW * dstH)
            bmp.getPixels(pixels, 0, dstW, 0, 0, dstW, dstH)
            bmp.recycle()

            val yArr = ByteArray(dstW * dstH)
            val uArr = ByteArray(dstW * dstH)
            val vArr = ByteArray(dstW * dstH)
            val aArr = IntArray(dstW * dstH)

            for (i in pixels.indices) {
                val p = pixels[i]
                val a = (p ushr 24) and 0xFF
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                yArr[i] = y.coerceIn(0, 255).toByte()
                uArr[i] = u.coerceIn(0, 255).toByte()
                vArr[i] = v.coerceIn(0, 255).toByte()
                aArr[i] = a
            }
            YuvSprite(dstW, dstH, yArr, uArr, vArr, aArr)
        } catch (t: Throwable) {
            Log.w(TAG, "loadSprite($assetName) failed: ${t.message}")
            null
        }
    }

    /**
     * Process Camera1 NV21 byte[] in-place.
     * sensorRotation: typically 270 for front camera (landscape sensor -> portrait upright).
     */
    fun processNv21InPlace(
        nv21: ByteArray,
        width: Int,
        height: Int,
        sensorRotation: Int,
        settings: EffectSettings
    ) {
        if (nv21.size < width * height * 3 / 2) return

        // 1. Fast Y-plane beauty (whitening + gentle smoothing)
        if (settings.whitenLevel > 0.02f || settings.smoothLevel > 0.02f) {
            applyFastBeautyY(nv21, width, height, settings.smoothLevel, settings.whitenLevel)
        }

        if (!settings.catEarsEnabled && !settings.blackMaskEnabled) return

        // 2. Build small upright RGB bitmap for MediaPipe face landmark detection
        val uprightBmp = nv21ToSmallUprightBitmap(nv21, width, height, sensorRotation)
        val face = faceTracker.detect(uprightBmp)
        uprightBmp.recycle()
        if (!face.valid) return

        // 3. Draw black mask & cat ears directly onto NV21 buffer (mapping upright coords back to sensor coords)
        if (settings.blackMaskEnabled && blackMaskSprite != null) {
            val maskCx = face.noseBridgeX
            val maskCy = (face.noseBridgeY + face.chinY) * 0.50f
            val maskW = (face.rightCheekX - face.leftCheekX) * 1.18f
            val maskH = (face.chinY - face.noseBridgeY) * 1.25f
            blendSpriteOntoNv21(
                nv21, width, height, sensorRotation, blackMaskSprite,
                maskCx, maskCy, maskW, maskH, face.rollRad
            )
        }

        if (settings.catEarsEnabled && catEarsSprite != null) {
            val earW = face.eyeDistance * 2.15f
            val earH = earW * 0.45f
            val earCx = face.foreheadX
            val earCy = face.foreheadY - earH * 0.35f
            blendSpriteOntoNv21(
                nv21, width, height, sensorRotation, catEarsSprite,
                earCx, earCy, earW, earH, face.rollRad
            )
        }
    }

    /**
     * Process Camera2 ImageReader YUV_420_888 Image in-place.
     */
    fun processYuv420ImageInPlace(image: Image, sensorRotation: Int, settings: EffectSettings) {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val uvRowStride = uPlane.rowStride
        val uvPixStride = uPlane.pixelStride

        // Copy to temporary NV21, process, write back
        val nv21 = ByteArray(w * h * 3 / 2)
        for (row in 0 until h) {
            yBuf.position(row * yRowStride)
            yBuf.get(nv21, row * w, w)
        }
        val uvOffset = w * h
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                val idx = row * uvRowStride + col * uvPixStride
                nv21[uvOffset + row * w + col * 2] = vBuf.get(idx)
                nv21[uvOffset + row * w + col * 2 + 1] = uBuf.get(idx)
            }
        }

        processNv21InPlace(nv21, w, h, sensorRotation, settings)

        // Write processed pixels back into Image planes
        for (row in 0 until h) {
            yBuf.position(row * yRowStride)
            yBuf.put(nv21, row * w, w)
        }
        for (row in 0 until h / 2) {
            for (col in 0 until w / 2) {
                val idx = row * uvRowStride + col * uvPixStride
                vBuf.put(idx, nv21[uvOffset + row * w + col * 2])
                uBuf.put(idx, nv21[uvOffset + row * w + col * 2 + 1])
            }
        }
        yBuf.rewind()
        uBuf.rewind()
        vBuf.rewind()
    }

    private fun applyFastBeautyY(nv21: ByteArray, w: Int, h: Int, smooth: Float, whiten: Float) {
        val frameSize = w * h
        val lift = (whiten * 22f).toInt()
        val smoothWeight = (smooth * 0.55f)
        if (smoothWeight > 0.05f) {
            // Fast horizontal edge-preserving blur on Y plane
            for (y in 0 until h) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val c = nv21[row + x].toInt() and 0xFF
                    val l = nv21[row + x - 1].toInt() and 0xFF
                    val r = nv21[row + x + 1].toInt() and 0xFF
                    val diff = kotlin.math.abs(l - c) + kotlin.math.abs(r - c)
                    val blended = if (diff < 32) {
                        val avg = (l + c + c + r) shr 2
                        (c + ((avg - c) * smoothWeight).toInt())
                    } else c
                    nv21[row + x] = (blended + lift).coerceIn(16, 240).toByte()
                }
            }
        } else if (lift > 0) {
            for (i in 0 until frameSize) {
                val c = nv21[i].toInt() and 0xFF
                nv21[i] = (c + lift).coerceIn(16, 240).toByte()
            }
        }
    }

    private fun nv21ToSmallUprightBitmap(nv21: ByteArray, w: Int, h: Int, rot: Int): Bitmap {
        val outW = 192
        val outH = 256
        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(outW * outH)
        val uvBase = w * h

        for (oy in 0 until outH) {
            val ny = oy.toFloat() / outH
            for (ox in 0 until outW) {
                val nx = ox.toFloat() / outW
                val (sx, sy) = uprightToSensor(nx, ny, w, h, rot)
                val yVal = (nv21[sy * w + sx].toInt() and 0xFF) - 16
                val uvIdx = uvBase + (sy shr 1) * w + (sx and 1.inv())
                val vVal = (nv21[uvIdx].toInt() and 0xFF) - 128
                val uVal = (nv21[uvIdx + 1].toInt() and 0xFF) - 128

                val y1192 = 1192 * max(0, yVal)
                var r = y1192 + 1634 * vVal
                var g = y1192 - 833 * vVal - 400 * uVal
                var b = y1192 + 2066 * uVal
                r = (r shr 10).coerceIn(0, 255)
                g = (g shr 10).coerceIn(0, 255)
                b = (b shr 10).coerceIn(0, 255)
                pixels[oy * outW + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    // Maps portrait upright normalized [0..1] coords to raw landscape camera sensor pixel coords
    private fun uprightToSensor(nx: Float, ny: Float, sw: Int, sh: Int, rot: Int): Pair<Int, Int> {
        val (u, v) = when (rot) {
            270 -> Pair(1f - ny, 1f - nx) // Typical Android front camera (270° + mirrored)
            90 -> Pair(ny, 1f - nx)
            180 -> Pair(1f - nx, 1f - ny)
            else -> Pair(nx, ny)
        }
        val sx = (u * (sw - 1)).toInt().coerceIn(0, sw - 1)
        val sy = (v * (sh - 1)).toInt().coerceIn(0, sh - 1)
        return Pair(sx, sy)
    }

    private fun blendSpriteOntoNv21(
        nv21: ByteArray,
        sw: Int,
        sh: Int,
        rot: Int,
        sprite: YuvSprite,
        cx: Float,
        cy: Float,
        boxW: Float,
        boxH: Float,
        rollRad: Float
    ) {
        if (boxW <= 0.01f || boxH <= 0.01f) return
        val cosA = cos(rollRad)
        val sinA = sin(rollRad)
        val uvBase = sw * sh

        // Sample in sprite space and splat onto sensor pixels
        val stepsX = (boxW * max(sw, sh)).toInt().coerceIn(32, 360)
        val stepsY = (boxH * max(sw, sh)).toInt().coerceIn(32, 360)

        for (py in 0 until stepsY) {
            val v = py.toFloat() / stepsY
            val sprY = (v * (sprite.h - 1)).toInt()
            val ly = (v - 0.5f) * boxH
            for (px in 0 until stepsX) {
                val u = px.toFloat() / stepsX
                val sprX = (u * (sprite.w - 1)).toInt()
                val si = sprY * sprite.w + sprX
                val alpha = sprite.alpha[si]
                if (alpha < 12) continue

                val lx = (u - 0.5f) * boxW
                val nx = cx + lx * cosA - ly * sinA
                val ny = cy + lx * sinA + ly * cosA
                if (nx < 0f || nx > 1f || ny < 0f || ny > 1f) continue

                val (sx, sy) = uprightToSensor(nx, ny, sw, sh, rot)
                val yIdx = sy * sw + sx
                val invA = 255 - alpha

                val dstY = nv21[yIdx].toInt() and 0xFF
                val srcY = sprite.yData[si].toInt() and 0xFF
                nv21[yIdx] = ((srcY * alpha + dstY * invA) shr 8).toByte()

                if ((sx and 1) == 0 && (sy and 1) == 0) {
                    val uvIdx = uvBase + (sy shr 1) * sw + sx
                    if (uvIdx + 1 < nv21.size) {
                        val dstV = nv21[uvIdx].toInt() and 0xFF
                        val dstU = nv21[uvIdx + 1].toInt() and 0xFF
                        val srcV = sprite.vData[si].toInt() and 0xFF
                        val srcU = sprite.uData[si].toInt() and 0xFF
                        nv21[uvIdx] = ((srcV * alpha + dstV * invA) shr 8).toByte()
                        nv21[uvIdx + 1] = ((srcU * alpha + dstU * invA) shr 8).toByte()
                    }
                }
            }
        }
    }

    fun release() {
        faceTracker.release()
    }

    companion object {
        private const val TAG = "SoulMaskCam"
    }
}
