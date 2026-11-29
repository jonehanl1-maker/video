package com.soulmask.cam.xposed

import android.app.AndroidAppHelper
import android.content.Context
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.view.Surface
import com.soulmask.cam.config.EffectConfig
import com.soulmask.cam.gl.SurfaceInterceptor
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.ConcurrentHashMap

class CameraHookEntry : IXposedHookLoadPackage {

    private val activeInterceptors = ConcurrentHashMap<Surface, SurfaceInterceptor>()

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName == EffectConfig.MODULE_PACKAGE) return
        if (lpparam.packageName == "android") return

        val xPrefs = EffectConfig.createXPrefs()
        XposedBridge.log("SoulMaskCam: loaded into ${lpparam.packageName}")

        // Hook Camera2 SessionConfiguration (Android 9+)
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
                            val modCtx = getModuleContext() ?: return

                            val newOutputs = sessionConfig.outputConfigurations.map { outCfg ->
                                val origSurface = outCfg.surface
                                if (origSurface != null && origSurface.isValid && isRenderableSurface(origSurface)) {
                                    val interceptor = SurfaceInterceptor(
                                        moduleContext = modCtx,
                                        targetSurface = origSurface,
                                        settingsProvider = { EffectConfig.readFromXposed(xPrefs) }
                                    )
                                    val hooked = interceptor.startBlocking()
                                    if (hooked != null) {
                                        activeInterceptors[origSurface]?.release()
                                        activeInterceptors[origSurface] = interceptor
                                        OutputConfiguration(hooked)
                                    } else {
                                        outCfg
                                    }
                                } else {
                                    outCfg
                                }
                            }

                            val replaced = SessionConfiguration(
                                sessionConfig.sessionType,
                                newOutputs,
                                sessionConfig.executor,
                                sessionConfig.stateCallback
                            )
                            param.args[0] = replaced
                            XposedBridge.log("SoulMaskCam: hooked Camera2 SessionConfiguration (${newOutputs.size} outputs)")
                        }
                    }
                )
            } catch (t: Throwable) {
                XposedBridge.log("SoulMaskCam: SessionConfiguration hook skipped: ${t.message}")
            }
        }

        // Hook legacy Camera2 createCaptureSession(List<Surface>, StateCallback, Handler)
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
                        val modCtx = getModuleContext() ?: return

                        val replaced = surfaces.map { orig ->
                            if (orig.isValid && isRenderableSurface(orig)) {
                                val interceptor = SurfaceInterceptor(
                                    moduleContext = modCtx,
                                    targetSurface = orig,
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

        // Clean up interceptors when CameraDevice closes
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
        } catch (_: Throwable) {
        }
    }

    private fun isRenderableSurface(surface: Surface): Boolean {
        // Avoid hooking ImageReader YUV CPU surfaces that EGL cannot attach directly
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
