package com.soulmask.cam.ar

import android.graphics.Bitmap
import android.media.Image
import android.util.Log
import com.soulmask.cam.config.EffectSettings
import com.soulmask.cam.config.ModuleAssetLoader
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

class YuvFrameProcessor(loader: ModuleAssetLoader) {

    private val faceTracker = FaceTracker(loader)
    private val catEarsSprite: YuvSprite? = loadSprite(loader, "cat_ears.png", 256, 128)
    private val blackMaskSprite: YuvSprite? = loadSprite(loader, "black_mask.png", 256, 205)

    private class YuvSprite(
        val w: Int,
        val h: Int,
        val yData: ByteArray,
        val uData: ByteArray,
        val vData: ByteArray,
        val alpha: IntArray
    )

    private fun loadSprite(loader: ModuleAssetLoader, assetName: String, dstW: Int, dstH: Int): YuvSprite? {
        return try {
            val raw = loader.decodeBitmap(assetName) ?: return null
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

    fun processNv21InPlace(
        nv21: ByteArray,
        width: Int,
        height: Int,
        sensorRotation: Int,
        settings: EffectSettings
    ) {
        if (nv21.size < width * height * 3 / 2) return

        if (settings.whitenLevel > 0.02f || settings.smoothLevel > 0.02f) {
            applyFastBeautyY(nv21, width, height, settings.smoothLevel, settings.whitenLevel)
        }
        if (!settings.catEarsEnabled && !settings.blackMaskEnabled) return

        val uprightBmp = nv21ToSmallUprightBitmap(nv21, width, height, sensorRotation)
        val face = faceTracker.detect(uprightBmp)
        uprightBmp.recycle()
        if (!face.valid) return

        if (settings.blackMaskEnabled && blackMaskSprite != null) {
            val maskCx = face.noseBridgeX * 0.45f + face.chinX * 0.55f
            val maskCy = face.noseBridgeY * 0.42f + face.chinY * 0.58f
            val maskW = face.faceWidth * 1.14f
            val maskH = (face.chinY - face.noseBridgeY) * 1.24f
            blendSpriteOntoNv21(
                nv21, width, height, sensorRotation, blackMaskSprite,
                maskCx, maskCy, maskW, maskH, face.rollRad
            )
        }

        if (settings.catEarsEnabled && catEarsSprite != null) {
            val earW = face.eyeDistance * 2.15f
            val earH = earW * 0.48f
            val earCx = face.foreheadX
            val earCy = face.foreheadY - earH * 0.35f
            blendSpriteOntoNv21(
                nv21, width, height, sensorRotation, catEarsSprite,
                earCx, earCy, earW, earH, face.rollRad
            )
        }
    }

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
        val smoothWeight = smooth * 0.55f
        if (smoothWeight > 0.05f) {
            for (y in 0 until h) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val c = nv21[row + x].toInt() and 0xFF
                    val l = nv21[row + x - 1].toInt() and 0xFF
                    val r = nv21[row + x + 1].toInt() and 0xFF
                    val diff = kotlin.math.abs(l - c) + kotlin.math.abs(r - c)
                    val blended = if (diff < 32) {
                        val avg = (l + c + c + r) shr 2
                        c + ((avg - c) * smoothWeight).toInt()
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
                val r = ((y1192 + 1634 * vVal) shr 10).coerceIn(0, 255)
                val g = ((y1192 - 833 * vVal - 400 * uVal) shr 10).coerceIn(0, 255)
                val b = ((y1192 + 2066 * uVal) shr 10).coerceIn(0, 255)
                pixels[oy * outW + ox] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH)
        return bmp
    }

    private fun uprightToSensor(nx: Float, ny: Float, sw: Int, sh: Int, rot: Int): Pair<Int, Int> {
        val (u, v) = when (rot) {
            270 -> Pair(1f - ny, 1f - nx)
            90 -> Pair(ny, 1f - nx)
            180 -> Pair(1f - nx, 1f - ny)
            else -> Pair(nx, ny)
        }
        return Pair(
            (u * (sw - 1)).toInt().coerceIn(0, sw - 1),
            (v * (sh - 1)).toInt().coerceIn(0, sh - 1)
        )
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
        val stepsX = (boxW * max(sw, sh)).toInt().coerceIn(48, 360)
        val stepsY = (boxH * max(sw, sh)).toInt().coerceIn(48, 360)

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
