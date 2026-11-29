package com.soulmask.cam.xposed

import android.app.AndroidAppHelper
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Camera
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.view.Surface
import com.soulmask.cam.ar.YuvFrameProcessor
import com.soulmask.cam.config.EffectConfig
import com.soulmask.cam.gl.SurfaceInterceptor
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

@Suppress("DEPRECATION")
class CameraHookEntry : IXposedHookLoadPackage {

    private val activeInterceptors = ConcurrentHashMap<Surface, SurfaceInterceptor>()
    @Volatile
    private var yuvProcessor: YuvFrameProcessor? = null
    @Volatile
    private var lastCam1W = 640
    @Volatile
    private var lastCam1H = 480
    @Volatile
    private var lastSensorRot = 270

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        // Self-hook so MainActivity can display whether LSPosed is active
        if (lpparam.packageName == EffectConfig.MODULE_PACKAGE) {
            try {
                XposedHelpers.findAndHookMethod(
                    "com.soulmask.cam.ui.MainActivity",
                    lpparam.classLoader,
                    "isModuleActivated",
                    XC_MethodReplacement.returnConstant(true)
                )
            } catch (_: Throwable) {}
            return
        }
        if (lpparam.packageName == "android") return

        val xPrefs = EffectConfig.createXPrefs()
        XposedBridge.log("SoulMaskCam v2: loaded into ${lpparam.packageName} (process=${lpparam.processName})")

        hookCamera1(lpparam, xPrefs)
        hookCamera2Surface(lpparam, xPrefs)
        hookImageReader(lpparam, xPrefs)
    }

    private fun getOrCreateYuvProcessor(): YuvFrameProcessor? {
        yuvProcessor?.let { return it }
        synchronized(this) {
            yuvProcessor?.let { return it }
            val app = AndroidAppHelper.currentApplication() ?: return null
            val modCtx = getModuleContext() ?: return null
            val proc = YuvFrameProcessor(modCtx, app.cacheDir)
            yuvProcessor = proc
            return proc
        }
    }

    // 1. Camera1 Hook (WeChat & QQ VoIP video calls primarily use Camera1 onPreviewFrame NV21)
    private fun hookCamera1(lpparam: XC_LoadPackage.LoadPackageParam, xPrefs: XSharedPreferences) {
        try {
            val camClass = Camera::class.java

            // Track preview size from Camera.setParameters
            XposedHelpers.findAndHookMethod(
                camClass, "setParameters", Camera.Parameters::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val p = param.args[0] as? Camera.Parameters ?: return
                        val sz = p.previewSize
                        if (sz != null) {
                            lastCam1W = sz.width
                            lastCam1H = sz.height
                        }
                    }
                }
            )

            // Wrap PreviewCallback on all 3 Camera1 callback registration methods
            val cbMethods = listOf("setPreviewCallbackWithBuffer", "setPreviewCallback", "setOneShotPreviewCallback")
            for (methodName in cbMethods) {
                XposedHelpers.findAndHookMethod(
                    camClass, methodName, Camera.PreviewCallback::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val origCb = param.args[0] as? Camera.PreviewCallback ?: return
                            if (Proxy.isProxyClass(origCb.javaClass)) return

                            val wrapped = Camera.PreviewCallback { data, camera ->
                                try {
                                    val settings = EffectConfig.readFromXposed(xPrefs)
                                    if (settings.moduleEnabled && data != null) {
                                        val sz = try { camera.parameters.previewSize } catch (_: Throwable) { null }
                                        val w = sz?.width ?: lastCam1W
                                        val h = sz?.height ?: lastCam1H
                                        getOrCreateYuvProcessor()?.processNv21InPlace(
                                            data, w, h, lastSensorRot, settings
                                        )
                                    }
                                } catch (t: Throwable) {
                                    XposedBridge.log("SoulMaskCam Camera1 frame err: ${t.message}")
                                }
                                origCb.onPreviewFrame(data, camera)
                            }
                            param.args[0] = wrapped
                            XposedBridge.log("SoulMaskCam: hooked Camera1.$methodName in ${lpparam.packageName}")
                        }
                    }
                )
            }
        } catch (t: Throwable) {
            XposedBridge.log("SoulMaskCam: Camera1 hook failed: ${t.message}")
        }
    }

    // 2. Camera2 ImageReader Hook (for newer WeChat/QQ/WebRTC Camera2 YUV_420_888 VoIP pipelines)
    private fun hookImageReader(lpparam: XC_LoadPackage.LoadPackageParam, xPrefs: XSharedPreferences) {
        val hook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val img = param.result as? Image ?: return
                if (img.format != ImageFormat.YUV_420_888) return
                val settings = EffectConfig.readFromXposed(xPrefs)
                if (!settings.moduleEnabled) return
                try {
                    getOrCreateYuvProcessor()?.processYuv420ImageInPlace(img, lastSensorRot, settings)
                } catch (t: Throwable) {
                    XposedBridge.log("SoulMaskCam ImageReader err: ${t.message}")
                }
            }
        }
        try {
            XposedHelpers.findAndHookMethod(ImageReader::class.java, "acquireLatestImage", hook)
            XposedHelpers.findAndHookMethod(ImageReader::class.java, "acquireNextImage", hook)
            XposedBridge.log("SoulMaskCam: hooked ImageReader YUV_420_888 in ${lpparam.packageName}")
        } catch (t: Throwable) {
            XposedBridge.log("SoulMaskCam: ImageReader hook skipped: ${t.message}")
        }
    }

    // 3. Camera2 GPU Surface Hook (for Aperture camera, Telegram, WhatsApp, preview surfaces)
    private fun hookCamera2Surface(lpparam: XC_LoadPackage.LoadPackageParam, xPrefs: XSharedPreferences) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                XposedHelpers.findAndHookMethod(
                    "android.hardware.camera2.impl.CameraDeviceImpl",
                    lpparam.classLoader,
                    "createCaptureSession",
                    SessionConfiguration::class.java,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val settings = EffectConfig.readFromXposed(xPrefs)
                            if (!settings.moduleEnabled) return
                            val sessionConfig = param.args[0] as? SessionConfiguration ?: return
                            val app = AndroidAppHelper.currentApplication() ?: return
                            val modCtx = getModuleContext() ?: return

                            val newOutputs = sessionConfig.outputConfigurations.map { outCfg ->
                                val origSurface = outCfg.surface
                                if (origSurface != null && origSurface.isValid && isRenderableSurface(origSurface)) {
                                    val interceptor = SurfaceInterceptor(
                                        moduleContext = modCtx,
                                        targetSurface = origSurface,
                                        hostCacheDir = app.cacheDir,
                                        settingsProvider = { EffectConfig.readFromXposed(xPrefs) }
                                    )
                                    val hooked = interceptor.startBlocking()
                                    if (hooked != null) {
                                        activeInterceptors[origSurface]?.release()
                                        activeInterceptors[origSurface] = interceptor
                                        OutputConfiguration(hooked)
                                    } else outCfg
                                } else outCfg
                            }
                            param.args[0] = SessionConfiguration(
                                sessionConfig.sessionType,
                                newOutputs,
                                sessionConfig.executor,
                                sessionConfig.stateCallback
                            )
                            XposedBridge.log("SoulMaskCam: hooked Camera2 SessionConfiguration (${newOutputs.size})")
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("SoulMaskCam: SessionConfiguration hook skipped: ${t.message}")
            }
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                lpparam.classLoader,
                "createCaptureSession",
                List::class.java,
                "android.hardware.camera2.CameraCaptureSession\$StateCallback",
                android.os.Handler::class.java,
                object : XC_MethodHook() {
                    @Suppress("UNCHECKED_CAST")
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val settings = EffectConfig.readFromXposed(xPrefs)
                        if (!settings.moduleEnabled) return
                        val surfaces = param.args[0] as? List<Surface> ?: return
                        val app = AndroidAppHelper.currentApplication() ?: return
                        val modCtx = getModuleContext() ?: return

                        val replaced = surfaces.map { orig ->
                            if (orig.isValid && isRenderableSurface(orig)) {
                                val interceptor = SurfaceInterceptor(
                                    moduleContext = modCtx,
                                    targetSurface = orig,
                                    hostCacheDir = app.cacheDir,
                                    settingsProvider = { EffectConfig.readFromXposed(xPrefs) }
                                )
                                val hooked = interceptor.startBlocking()
                                if (hooked != null) {
                                    activeInterceptors[orig]?.release()
                                    activeInterceptors[orig] = interceptor
                                    hooked
                                } else orig
                            } else orig
                        }
                        param.args[0] = replaced
                        XposedBridge.log("SoulMaskCam: hooked Camera2 Surface list (${replaced.size})")
                    }
                }
            )
        } catch (t: Throwable) {
            XposedBridge.log("SoulMaskCam: legacy Camera2 hook skipped: ${t.message}")
        }

        try {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                lpparam.classLoader,
                "close",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        activeInterceptors.values.forEach { it.release() }
                        activeInterceptors.clear()
                    }
                }
            )
        } catch (_: Throwable) {}
    }

    private fun isRenderableSurface(surface: Surface): Boolean {
        val desc = surface.toString()
        return !desc.contains("ImageReader", ignoreCase = true)
    }

    private fun getModuleContext(): Context? {
        return try {
            val app = AndroidAppHelper.currentApplication() ?: return null
            app.createPackageContext(
                EffectConfig.MODULE_PACKAGE,
                Context.CONTEXT_INCLUDE_CODE or Context.CONTEXT_IGNORE_SECURITY
            )
        } catch (t: Throwable) {
            XposedBridge.log("SoulMaskCam: createPackageContext failed: ${t.message}")
            null
        }
    }
}
