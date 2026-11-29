package com.soulmask.cam.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import com.soulmask.cam.ar.TrackedFace
import com.soulmask.cam.config.EffectSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin

class ArBeautyRenderer(private val moduleContext: Context) {

    private var beautyProgram = 0
    private var overlayProgram = 0
    private var catEarsTexId = 0
    private var blackMaskTexId = 0

    // Small FBO for reading back downscaled RGB frame for MediaPipe
    private var readbackFbo = 0
    private var readbackTex = 0
    private val detectW = 256
    private val detectH = 256
    private val readbackBuf: ByteBuffer = ByteBuffer.allocateDirect(detectW * detectH * 4)
        .order(ByteOrder.nativeOrder())
    private val detectBitmap: Bitmap = Bitmap.createBitmap(detectW, detectH, Bitmap.Config.ARGB_8888)

    private val quadPosBuf: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    private val quadUvBuf: FloatBuffer = createFloatBuffer(
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    )

    fun init() {
        beautyProgram = createProgram(VERT_OES, FRAG_BEAUTY_OES)
        overlayProgram = createProgram(VERT_OVERLAY, FRAG_OVERLAY)
        catEarsTexId = loadAssetTexture("cat_ears.png")
        blackMaskTexId = loadAssetTexture("black_mask.png")
        initReadbackFbo()
    }

    private fun initReadbackFbo() {
        val fbos = IntArray(1)
        val texs = IntArray(1)
        GLES20.glGenFramebuffers(1, fbos, 0)
        GLES20.glGenTextures(1, texs, 0)
        readbackFbo = fbos[0]
        readbackTex = texs[0]

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, readbackTex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, detectW, detectH, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, readbackFbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, readbackTex, 0
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    fun captureForDetection(oesTexId: Int, stMatrix: FloatArray): Bitmap {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, readbackFbo)
        GLES20.glViewport(0, 0, detectW, detectH)
        drawBeautyPass(oesTexId, stMatrix, detectW, detectH, EffectSettings(smoothLevel = 0f, whitenLevel = 0f, rosyLevel = 0f))
        readbackBuf.rewind()
        GLES20.glReadPixels(0, 0, detectW, detectH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readbackBuf)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        readbackBuf.rewind()
        detectBitmap.copyPixelsFromBuffer(readbackBuf)
        return detectBitmap
    }

    fun renderFrame(
        oesTexId: Int,
        stMatrix: FloatArray,
        viewWidth: Int,
        viewHeight: Int,
        settings: EffectSettings,
        face: TrackedFace
    ) {
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        // 1. Draw camera frame with real-time Soul-style beauty shader
        drawBeautyPass(oesTexId, stMatrix, viewWidth, viewHeight, settings)

        if (!face.valid) return

        // Enable alpha blending for AR stickers
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        val aspect = viewWidth.toFloat() / viewHeight.coerceAtLeast(1).toFloat()

        // 2. Draw Soul-style stitched black mask mapped to lower face landmarks
        if (settings.blackMaskEnabled && blackMaskTexId != 0) {
            drawFittedMask(face)
        }

        // 3. Draw fluffy cat ears anchored above forehead with head roll tracking
        if (settings.catEarsEnabled && catEarsTexId != 0) {
            drawCatEars(face, aspect)
        }

        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun drawBeautyPass(
        oesTexId: Int,
        stMatrix: FloatArray,
        width: Int,
        height: Int,
        settings: EffectSettings
    ) {
        GLES20.glUseProgram(beautyProgram)
        val aPos = GLES20.glGetAttribLocation(beautyProgram, "aPosition")
        val aUv = GLES20.glGetAttribLocation(beautyProgram, "aTexCoord")
        val uMat = GLES20.glGetUniformLocation(beautyProgram, "uTexMatrix")
        val uStep = GLES20.glGetUniformLocation(beautyProgram, "uTexelStep")
        val uSmooth = GLES20.glGetUniformLocation(beautyProgram, "uSmooth")
        val uWhiten = GLES20.glGetUniformLocation(beautyProgram, "uWhiten")
        val uRosy = GLES20.glGetUniformLocation(beautyProgram, "uRosy")

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)

        GLES20.glUniformMatrix4fv(uMat, 1, false, stMatrix, 0)
        GLES20.glUniform2f(uStep, 1.5f / width.coerceAtLeast(1), 1.5f / height.coerceAtLeast(1))
        GLES20.glUniform1f(uSmooth, settings.smoothLevel)
        GLES20.glUniform1f(uWhiten, settings.whitenLevel)
        GLES20.glUniform1f(uRosy, settings.rosyLevel)

        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPosBuf)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, quadUvBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    private fun drawFittedMask(face: TrackedFace) {
        // Convert normalized [0..1] image coords (origin top-left in bitmap) to GL NDC [-1..1]
        // Note: glReadPixels read upside-down relative to Android Bitmap, so y stays consistent with GL
        fun toNdcX(nx: Float) = nx * 2f - 1f
        fun toNdcY(ny: Float) = ny * 2f - 1f

        // Expand slightly around cheeks & chin so mask covers jawline cleanly like Soul
        val cx = face.noseBridgeX
        val pad = face.eyeDistance * 0.14f

        val topLeftX = face.leftCheekX - pad
        val topLeftY = (face.noseBridgeY + face.leftCheekY) * 0.5f - pad * 0.5f
        val topRightX = face.rightCheekX + pad
        val topRightY = (face.noseBridgeY + face.rightCheekY) * 0.5f - pad * 0.5f

        val topCenterX = cx
        val topCenterY = face.noseBridgeY + pad * 0.25f

        val botLeftX = face.leftJawX - pad * 0.6f
        val botLeftY = face.leftJawY - pad * 0.2f
        val botRightX = face.rightJawX + pad * 0.6f
        val botRightY = face.rightJawY - pad * 0.2f
        val botCenterX = face.chinX
        val botCenterY = face.chinY - pad * 0.8f

        // 2x1 quad mesh (4 triangles) that bends across the nose bridge & jaw
        val verts = floatArrayOf(
            // Left half
            toNdcX(topLeftX), toNdcY(topLeftY),
            toNdcX(topCenterX), toNdcY(topCenterY),
            toNdcX(botLeftX), toNdcY(botLeftY),
            toNdcX(topCenterX), toNdcY(topCenterY),
            toNdcX(botCenterX), toNdcY(botCenterY),
            toNdcX(botLeftX), toNdcY(botLeftY),
            // Right half
            toNdcX(topCenterX), toNdcY(topCenterY),
            toNdcX(topRightX), toNdcY(topRightY),
            toNdcX(botCenterX), toNdcY(botCenterY),
            toNdcX(topRightX), toNdcY(topRightY),
            toNdcX(botRightX), toNdcY(botRightY),
            toNdcX(botCenterX), toNdcY(botCenterY)
        )
        val uvs = floatArrayOf(
            0f, 0f,  0.5f, 0f,  0f, 1f,
            0.5f, 0f, 0.5f, 1f, 0f, 1f,
            0.5f, 0f, 1f, 0f,  0.5f, 1f,
            1f, 0f,  1f, 1f,   0.5f, 1f
        )

        drawTexturedTriangles(blackMaskTexId, verts, uvs, 12)
    }

    private fun drawCatEars(face: TrackedFace, aspect: Float) {
        val earW = face.eyeDistance * 2.35f
        val earH = earW * 0.50f * aspect
        // Anchor slightly above forehead landmark
        val centerX = face.foreheadX * 2f - 1f
        val centerY = (face.foreheadY * 2f - 1f) + earH * 0.42f

        val hw = earW
        val hh = earH
        val c = cos(face.rollRad)
        val s = sin(face.rollRad)

        fun rot(lx: Float, ly: Float): Pair<Float, Float> {
            val rx = lx * c - (ly / aspect) * s
            val ry = (lx * s + (ly / aspect) * c) * aspect
            return Pair(centerX + rx, centerY + ry)
        }

        val (x0, y0) = rot(-hw, -hh)
        val (x1, y1) = rot(hw, -hh)
        val (x2, y2) = rot(-hw, hh)
        val (x3, y3) = rot(hw, hh)

        val verts = floatArrayOf(
            x0, y0, x1, y1, x2, y2,
            x1, y1, x3, y3, x2, y2
        )
        val uvs = floatArrayOf(
            0f, 1f, 1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f, 0f, 0f
        )
        drawTexturedTriangles(catEarsTexId, verts, uvs, 6)
    }

    private fun drawTexturedTriangles(texId: Int, verts: FloatArray, uvs: FloatArray, count: Int) {
        GLES20.glUseProgram(overlayProgram)
        val aPos = GLES20.glGetAttribLocation(overlayProgram, "aPosition")
        val aUv = GLES20.glGetAttribLocation(overlayProgram, "aTexCoord")

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)

        val vBuf = createFloatBuffer(verts)
        val uBuf = createFloatBuffer(uvs)

        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vBuf)
        GLES20.glEnableVertexAttribArray(aUv)
        GLES20.glVertexAttribPointer(aUv, 2, GLES20.GL_FLOAT, false, 0, uBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)

        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aUv)
    }

    private fun loadAssetTexture(assetName: String): Int {
        return try {
            val bmp = moduleContext.assets.open(assetName).use { BitmapFactory.decodeStream(it) }
                ?: return 0
            val texs = IntArray(1)
            GLES20.glGenTextures(1, texs, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texs[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            bmp.recycle()
            texs[0]
        } catch (_: Throwable) {
            0
        }
    }

    fun release() {
        if (beautyProgram != 0) GLES20.glDeleteProgram(beautyProgram)
        if (overlayProgram != 0) GLES20.glDeleteProgram(overlayProgram)
        val texs = intArrayOf(catEarsTexId, blackMaskTexId, readbackTex)
        GLES20.glDeleteTextures(texs.size, texs, 0)
        if (readbackFbo != 0) GLES20.glDeleteFramebuffers(1, intArrayOf(readbackFbo), 0)
        detectBitmap.recycle()
    }

    private fun createProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        return p
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        return s
    }

    private fun createFloatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(data)
            .apply { position(0) }

    companion object {
        private const val VERT_OES = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        // Edge-preserving bilateral skin smoothing + whitening + rosy tone
        private const val FRAG_BEAUTY_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES sTexture;
            uniform vec2 uTexelStep;
            uniform float uSmooth;
            uniform float uWhiten;
            uniform float uRosy;
            varying vec2 vTexCoord;

            void main() {
                vec3 center = texture2D(sTexture, vTexCoord).rgb;
                if (uSmooth <= 0.01 && uWhiten <= 0.01 && uRosy <= 0.01) {
                    gl_FragColor = vec4(center, 1.0);
                    return;
                }

                // 8-tap bilateral-like surface blur (preserves glasses/eyes/edges)
                vec2 offs[8];
                offs[0] = vec2(-1.0, -1.0);
                offs[1] = vec2( 1.0, -1.0);
                offs[2] = vec2(-1.0,  1.0);
                offs[3] = vec2( 1.0,  1.0);
                offs[4] = vec2(-2.0,  0.0);
                offs[5] = vec2( 2.0,  0.0);
                offs[6] = vec2( 0.0, -2.0);
                offs[7] = vec2( 0.0,  2.0);

                vec3 sum = center;
                float weightSum = 1.0;
                for (int i = 0; i < 8; i++) {
                    vec3 s = texture2D(sTexture, vTexCoord + offs[i] * uTexelStep).rgb;
                    float dist = length(s - center);
                    float w = exp(-dist * dist * 42.0);
                    sum += s * w;
                    weightSum += w;
                }
                vec3 smoothColor = sum / weightSum;
                vec3 res = mix(center, smoothColor, uSmooth * 0.85);

                // Gentle whitening (soft-light lift)
                vec3 lifted = pow(clamp(res, 0.0, 1.0), vec3(1.0 - uWhiten * 0.28));
                res = mix(res, lifted, uWhiten * 0.75);

                // Warm rosy skin tint
                res.r = clamp(res.r + uRosy * 0.055, 0.0, 1.0);
                res.g = clamp(res.g + uRosy * 0.015, 0.0, 1.0);

                gl_FragColor = vec4(res, 1.0);
            }
        """

        private const val VERT_OVERLAY = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
        """

        private const val FRAG_OVERLAY = """
            precision mediump float;
            uniform sampler2D sTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}
