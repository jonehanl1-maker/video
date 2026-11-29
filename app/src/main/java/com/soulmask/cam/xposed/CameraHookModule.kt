package com.soulmask.cam.xposed

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.util.Log
import android.view.Surface
import com.soulmask.cam.ar.YuvFrameProcessor
import com.soulmask.cam.config.EffectConfig
import com.soulmask.cam.config.EffectSettings
import com.soulmask.cam.config.ModuleAssetLoader
import com.soulmask.cam.gl.SurfaceInterceptor
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

@Suppress("DEPRECATION")
class CameraHookModule : XposedModule() {

    private val activeInterceptors = ConcurrentHashMap<Any, SurfaceInterceptor>()
    private val surfaceRedirectMap = ConcurrentHashMap<Surface, Surface>()
    @Volatile
    private var hostApp: Context? = null
    @Volatile
    private var remotePrefs: SharedPreferences? = null
    @Volatile
    private var yuvProcessor: YuvFrameProcessor? = null
    @Volatile
    private var lastCam1W = 640
    @Volatile
    private var lastCam1H = 480
    @Volatile
    private var lastSensorRot = 270
    @Volatile
    private var hooksInstalled = false

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        log(Log.INFO, TAG, "API 102 module loaded in process=${param.processName}")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!param.isFirstPackage) return
        if (hooksInstalled) return
        hooksInstalled = true

        remotePrefs = try {
            getRemotePreferences(EffectConfig.PREFS_NAME)
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "getRemotePreferences failed: ${t.message}")
            null
        }

        val apkPath = try {
            moduleApplicationInfo.sourceDir
        } catch (_: Throwable) {
            null
        }
        log(Log.INFO, TAG, "onPackageReady pkg=${param.packageName}, apk=$apkPath")

        hookApplicationContext()
        hookCamera1(apkPath)
        hookCamera2Surface(param.classLoader, apkPath)
        hookImageReader(apkPath)
    }

    private fun readSettings(): EffectSettings = EffectConfig.readFromPrefs(remotePrefs)

    private fun getHostContext(): Context? {
        hostApp?.let { return it }
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val app = atClass.getDeclaredMethod("currentApplication").invoke(null) as? Context
            if (app != null) hostApp = app
            app
        } catch (_: Throwable) {
            null
        }
    }

    private fun createLoader(apkPath: String?): ModuleAssetLoader? {
        val ctx = getHostContext() ?: return null
        return ModuleAssetLoader(ctx, apkPath)
    }

    private fun getOrCreateYuvProcessor(apkPath: String?): YuvFrameProcessor? {
        yuvProcessor?.let { return it }
        synchronized(this) {
            yuvProcessor?.let { return it }
            val loader = createLoader(apkPath) ?: return null
            val proc = YuvFrameProcessor(loader)
            yuvProcessor = proc
            return proc
        }
    }

    private fun hookApplicationContext() {
        try {
            val m = Application::class.java.getDeclaredMethod("onCreate")
            hook(m).intercept { chain ->
                val app = chain.thisObject as? Context
                if (app != null) hostApp = app
                chain.proceed()
            }
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "Application.onCreate hook err: ${t.message}")
        }
    }

    // 1. Camera1 (WeChat & QQ VoIP preview + NV21 stream)
    private fun hookCamera1(apkPath: String?) {
        try {
            val camClass = Camera::class.java

            hook(camClass.getDeclaredMethod("setParameters", Camera.Parameters::class.java))
                .intercept { chain ->
                    val p = chain.getArg(0) as? Camera.Parameters
                    val sz = p?.previewSize
                    if (sz != null) {
                        lastCam1W = sz.width
                        lastCam1H = sz.height
                    }
                    chain.proceed()
                }

            hook(camClass.getDeclaredMethod("setPreviewTexture", SurfaceTexture::class.java))
                .intercept { chain ->
                    val settings = readSettings()
                    val origSt = chain.getArg(0) as? SurfaceTexture
                    if (settings.moduleEnabled && origSt != null) {
                        try {
                            val loader = createLoader(apkPath)
                            if (loader != null) {
                                val ic = SurfaceInterceptor(
                                    loader = loader,
                                    targetSurface = Surface(origSt),
                                    width = lastCam1W,
                                    height = lastCam1H,
                                    settingsProvider = { readSettings() }
                                )
                                ic.startBlocking()
                                val hookedSt = ic.inputSurfaceTexture
                                if (hookedSt != null) {
                                    activeInterceptors[origSt]?.release()
                                    activeInterceptors[origSt] = ic
                                    log(Log.INFO, TAG, "Hooked Camera1.setPreviewTexture")
                                    return@intercept chain.proceed(arrayOf(hookedSt))
                                }
                            }
                        } catch (t: Throwable) {
                            log(Log.WARN, TAG, "Camera1.setPreviewTexture fallback: ${t.message}")
                        }
                    }
                    chain.proceed()
                }

            val cbMethods = listOf("setPreviewCallbackWithBuffer", "setPreviewCallback", "setOneShotPreviewCallback")
            for (name in cbMethods) {
                val method = camClass.getDeclaredMethod(name, Camera.PreviewCallback::class.java)
                hook(method).intercept { chain ->
                    val origCb = chain.getArg(0) as? Camera.PreviewCallback
                    if (origCb != null && !Proxy.isProxyClass(origCb.javaClass)) {
                        val wrapped = Camera.PreviewCallback { data, camera ->
                            try {
                                val settings = readSettings()
                                if (settings.moduleEnabled && data != null) {
                                    val sz = try { camera.parameters.previewSize } catch (_: Throwable) { null }
                                    getOrCreateYuvProcessor(apkPath)?.processNv21InPlace(
                                        data, sz?.width ?: lastCam1W, sz?.height ?: lastCam1H,
                                        lastSensorRot, settings
                                    )
                                }
                            } catch (t: Throwable) {
                                log(Log.WARN, TAG, "Camera1 frame err: ${t.message}")
                            }
                            origCb.onPreviewFrame(data, camera)
                        }
                        log(Log.INFO, TAG, "Hooked Camera1.$name")
                        return@intercept chain.proceed(arrayOf(wrapped))
                    }
                    chain.proceed()
                }
            }

            hook(camClass.getDeclaredMethod("release")).intercept { chain ->
                activeInterceptors.values.forEach { it.release() }
                activeInterceptors.clear()
                chain.proceed()
            }
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "Camera1 hook err: ${t.message}")
        }
    }

    // 2. Camera2 ImageReader (YUV_420_888)
    private fun hookImageReader(apkPath: String?) {
        val methods = listOf("acquireLatestImage", "acquireNextImage")
        for (name in methods) {
            try {
                val m = ImageReader::class.java.getDeclaredMethod(name)
                hook(m).intercept { chain ->
                    val result = chain.proceed()
                    val img = result as? Image
                    if (img != null && img.format == ImageFormat.YUV_420_888) {
                        val settings = readSettings()
                        if (settings.moduleEnabled) {
                            try {
                                getOrCreateYuvProcessor(apkPath)
                                    ?.processYuv420ImageInPlace(img, lastSensorRot, settings)
                            } catch (t: Throwable) {
                                log(Log.WARN, TAG, "ImageReader frame err: ${t.message}")
                            }
                        }
                    }
                    result
                }
            } catch (t: Throwable) {
                log(Log.WARN, TAG, "ImageReader.$name hook err: ${t.message}")
            }
        }
    }

    // 3. Camera2 GPU Surface + CaptureRequest.Builder.addTarget redirect
    private fun hookCamera2Surface(classLoader: ClassLoader, apkPath: String?) {
        try {
            // CRITICAL: Redirect CaptureRequest.Builder.addTarget / removeTarget to hooked Surface!
            hook(CaptureRequest.Builder::class.java.getDeclaredMethod("addTarget", Surface::class.java))
                .intercept { chain ->
                    val orig = chain.getArg(0) as? Surface
                    val redirected = if (orig != null) surfaceRedirectMap[orig] else null
                    if (redirected != null && redirected.isValid) {
                        chain.proceed(arrayOf(redirected))
                    } else {
                        chain.proceed()
                    }
                }

            hook(CaptureRequest.Builder::class.java.getDeclaredMethod("removeTarget", Surface::class.java))
                .intercept { chain ->
                    val orig = chain.getArg(0) as? Surface
                    val redirected = if (orig != null) surfaceRedirectMap[orig] else null
                    if (redirected != null) {
                        chain.proceed(arrayOf(redirected))
                    } else {
                        chain.proceed()
                    }
                }

            val implClass = Class.forName("android.hardware.camera2.impl.CameraDeviceImpl", false, classLoader)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val m = implClass.getDeclaredMethod("createCaptureSession", SessionConfiguration::class.java)
                hook(m).intercept { chain ->
                    val settings = readSettings()
                    val cfg = chain.getArg(0) as? SessionConfiguration
                    if (settings.moduleEnabled && cfg != null) {
                        try {
                            val loader = createLoader(apkPath)
                            if (loader != null) {
                                val newOutputs = cfg.outputConfigurations.map { outCfg ->
                                    val origSurface = outCfg.surface
                                    if (origSurface != null && origSurface.isValid && isRenderableSurface(origSurface)) {
                                        val ic = SurfaceInterceptor(
                                            loader = loader,
                                            targetSurface = origSurface,
                                            settingsProvider = { readSettings() }
                                        )
                                        val hooked = ic.startBlocking()
                                        if (hooked != null) {
                                            activeInterceptors[origSurface]?.release()
                                            activeInterceptors[origSurface] = ic
                                            surfaceRedirectMap[origSurface] = hooked
                                            OutputConfiguration(hooked)
                                        } else outCfg
                                    } else outCfg
                                }
                                val replaced = SessionConfiguration(
                                    cfg.sessionType, newOutputs, cfg.executor, cfg.stateCallback
                                )
                                log(Log.INFO, TAG, "Hooked Camera2 SessionConfiguration (${newOutputs.size})")
                                return@intercept chain.proceed(arrayOf(replaced))
                            }
                        } catch (t: Throwable) {
                            log(Log.WARN, TAG, "SessionConfiguration hook fallback: ${t.message}")
                        }
                    }
                    chain.proceed()
                }
            }

            try {
                val mLegacy = implClass.getDeclaredMethod(
                    "createCaptureSession",
                    List::class.java,
                    CameraCaptureSession.StateCallback::class.java,
                    Handler::class.java
                )
                hook(mLegacy).intercept { chain ->
                    val settings = readSettings()
                    @Suppress("UNCHECKED_CAST")
                    val surfaces = chain.getArg(0) as? List<Surface>
                    if (settings.moduleEnabled && surfaces != null) {
                        try {
                            val loader = createLoader(apkPath)
                            if (loader != null) {
                                val replaced = surfaces.map { orig ->
                                    if (orig.isValid && isRenderableSurface(orig)) {
                                        val ic = SurfaceInterceptor(
                                            loader = loader,
                                            targetSurface = orig,
                                            settingsProvider = { readSettings() }
                                        )
                                        val hooked = ic.startBlocking()
                                        if (hooked != null) {
                                            activeInterceptors[orig]?.release()
                                            activeInterceptors[orig] = ic
                                            surfaceRedirectMap[orig] = hooked
                                            hooked
                                        } else orig
                                    } else orig
                                }
                                log(Log.INFO, TAG, "Hooked Camera2 Surface list (${replaced.size})")
                                return@intercept chain.proceed(arrayOf(replaced, chain.getArg(1), chain.getArg(2)))
                            }
                        } catch (t: Throwable) {
                            log(Log.WARN, TAG, "Legacy Camera2 hook fallback: ${t.message}")
                        }
                    }
                    chain.proceed()
                }
            } catch (_: Throwable) {}

            hook(implClass.getDeclaredMethod("close")).intercept { chain ->
                activeInterceptors.values.forEach { it.release() }
                activeInterceptors.clear()
                surfaceRedirectMap.clear()
                chain.proceed()
            }
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "Camera2 hook err: ${t.message}")
        }
    }

    private fun isRenderableSurface(surface: Surface): Boolean {
        val desc = surface.toString()
        // Only intercept GPU preview/video surfaces; skip CPU ImageReader & still JPEG capture surfaces
        return !desc.contains("ImageReader", ignoreCase = true) &&
            !desc.contains("MediaCodec", ignoreCase = true)
    }

    companion object {
        private const val TAG = "SoulMaskCam"
    }
}
