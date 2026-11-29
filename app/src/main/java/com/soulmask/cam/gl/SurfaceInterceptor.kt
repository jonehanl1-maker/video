package com.soulmask.cam.gl

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.soulmask.cam.ar.FaceTracker
import com.soulmask.cam.config.EffectSettings

/**
 * Intercepts a camera output Surface:
 * Camera -> inputSurface (SurfaceTexture OES) -> OpenGL Beauty + AR -> targetSurface (App Preview/Encoder)
 */
class SurfaceInterceptor(
    private val moduleContext: Context,
    private val targetSurface: Surface,
    private val width: Int = 720,
    private val height: Int = 1280,
    private val settingsProvider: () -> EffectSettings
) {
    private val glThread = HandlerThread("SoulMaskGL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTexId = 0
    private var surfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null
        private set

    private var renderer: ArBeautyRenderer? = null
    private var faceTracker: FaceTracker? = null
    private val stMatrix = FloatArray(16)
    @Volatile
    private var released = false

    fun startBlocking(): Surface? {
        val lock = Object()
        glHandler.post {
            try {
                initEgl()
                initOesTexture()
                renderer = ArBeautyRenderer(moduleContext).apply { init() }
                faceTracker = FaceTracker(moduleContext)

                val st = SurfaceTexture(oesTexId).apply {
                    setDefaultBufferSize(width, height)
                    setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
                }
                surfaceTexture = st
                inputSurface = Surface(st)
            } catch (t: Throwable) {
                Log.e(TAG, "SurfaceInterceptor init failed: ${t.message}", t)
            } finally {
                synchronized(lock) { lock.notifyAll() }
            }
        }
        synchronized(lock) {
            if (inputSurface == null && !released) {
                try { lock.wait(3000L) } catch (_: InterruptedException) {}
            }
        }
        return inputSurface
    }

    private fun onFrameAvailable() {
        if (released) return
        val st = surfaceTexture ?: return
        val r = renderer ?: return
        try {
            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            val settings = settingsProvider()
            val face = if (settings.catEarsEnabled || settings.blackMaskEnabled) {
                val bmp = r.captureForDetection(oesTexId, stMatrix)
                faceTracker?.detect(bmp) ?: com.soulmask.cam.ar.TrackedFace(false)
            } else {
                com.soulmask.cam.ar.TrackedFace(false)
            }

            val surfW = querySurface(EGL14.EGL_WIDTH).coerceAtLeast(1)
            val surfH = querySurface(EGL14.EGL_HEIGHT).coerceAtLeast(1)
            r.renderFrame(oesTexId, stMatrix, surfW, surfH, settings, face)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (t: Throwable) {
            Log.w(TAG, "Frame render error: ${t.message}")
        }
    }

    private fun querySurface(what: Int): Int {
        val v = IntArray(1)
        EGL14.eglQuerySurface(eglDisplay, eglSurface, what, v, 0)
        return v[0]
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0)

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], targetSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
    }

    private fun initOesTexture() {
        val texs = IntArray(1)
        GLES20.glGenTextures(1, texs, 0)
        oesTexId = texs[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun release() {
        released = true
        glHandler.post {
            try {
                faceTracker?.release()
                renderer?.release()
                inputSurface?.release()
                surfaceTexture?.release()
                if (oesTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (_: Throwable) {
            } finally {
                glThread.quitSafely()
            }
        }
    }

    companion object {
        private const val TAG = "SoulMaskCam"
    }
}
