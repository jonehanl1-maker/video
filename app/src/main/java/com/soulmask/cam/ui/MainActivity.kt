package com.soulmask.cam.ui

import android.Manifest
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.soulmask.cam.R
import com.soulmask.cam.config.EffectConfig
import com.soulmask.cam.config.EffectSettings
import com.soulmask.cam.config.ModuleAssetLoader
import com.soulmask.cam.gl.SurfaceInterceptor
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: TextureView
    private lateinit var statusBadge: TextView
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var interceptor: SurfaceInterceptor? = null
    @Volatile
    private var remotePrefs: SharedPreferences? = null
    @Volatile
    private var currentSettings = EffectSettings()

    private val serviceListener = object : XposedServiceHelper.OnServiceListener {
        override fun onServiceBind(service: XposedService) {
            val rp = try {
                service.getRemotePreferences(EffectConfig.PREFS_NAME)
            } catch (_: Throwable) {
                null
            }
            remotePrefs = rp
            if (rp != null) {
                EffectConfig.writeToPrefs(rp, currentSettings)
            }
            runOnUiThread {
                statusBadge.text = "SoulMaskCam v3.0 · API ${service.apiVersion} 已连接"
            }
        }

        override fun onServiceDied(service: XposedService) {
            remotePrefs = null
            runOnUiThread {
                statusBadge.text = "SoulMaskCam v3.0 · 框架服务已断开"
            }
        }
    }

    private val requestCamPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startPreviewIfReady()
        else Toast.makeText(this, "需要相机权限以实时预览美颜和贴纸", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        statusBadge = findViewById(R.id.statusBadge)
        currentSettings = EffectConfig.readFromPrefs(EffectConfig.localPrefs(this))
        bindControls()

        XposedServiceHelper.registerListener(serviceListener)

        previewView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                startPreviewIfReady()
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                stopCamera()
                return true
            }
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestCamPerm.launch(Manifest.permission.CAMERA)
        }
    }

    private fun bindControls() {
        val swGlobal = findViewById<MaterialSwitch>(R.id.switchGlobal)
        val swEars = findViewById<MaterialSwitch>(R.id.switchCatEars)
        val swMask = findViewById<MaterialSwitch>(R.id.switchBlackMask)
        val slSmooth = findViewById<Slider>(R.id.sliderSmooth)
        val slWhiten = findViewById<Slider>(R.id.sliderWhiten)
        val slRosy = findViewById<Slider>(R.id.sliderRosy)

        swGlobal.isChecked = currentSettings.moduleEnabled
        swEars.isChecked = currentSettings.catEarsEnabled
        swMask.isChecked = currentSettings.blackMaskEnabled
        slSmooth.value = currentSettings.smoothLevel
        slWhiten.value = currentSettings.whitenLevel
        slRosy.value = currentSettings.rosyLevel

        fun update(block: (EffectSettings) -> EffectSettings) {
            currentSettings = block(currentSettings)
            EffectConfig.writeToPrefs(EffectConfig.localPrefs(this), currentSettings)
            EffectConfig.writeToPrefs(remotePrefs, currentSettings)
        }

        swGlobal.setOnCheckedChangeListener { _, v -> update { it.copy(moduleEnabled = v) } }
        swEars.setOnCheckedChangeListener { _, v -> update { it.copy(catEarsEnabled = v) } }
        swMask.setOnCheckedChangeListener { _, v -> update { it.copy(blackMaskEnabled = v) } }
        slSmooth.addOnChangeListener { _, v, _ -> update { it.copy(smoothLevel = v) } }
        slWhiten.addOnChangeListener { _, v, _ -> update { it.copy(whitenLevel = v) } }
        slRosy.addOnChangeListener { _, v, _ -> update { it.copy(rosyLevel = v) } }
    }

    private fun startPreviewIfReady() {
        if (!previewView.isAvailable) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return

        val camMgr = getSystemService(CAMERA_SERVICE) as CameraManager
        val frontId = camMgr.cameraIdList.firstOrNull { id ->
            camMgr.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: camMgr.cameraIdList.firstOrNull() ?: return

        val targetSurface = Surface(previewView.surfaceTexture)
        interceptor?.release()
        val loader = ModuleAssetLoader(this, null)
        val ic = SurfaceInterceptor(
            loader = loader,
            targetSurface = targetSurface,
            width = previewView.width.coerceAtLeast(720),
            height = previewView.height.coerceAtLeast(960),
            settingsProvider = { currentSettings }
        )
        interceptor = ic
        val inputSurface = ic.startBlocking() ?: return

        try {
            camMgr.openCamera(frontId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(inputSurface)
                    }
                    @Suppress("DEPRECATION")
                    camera.createCaptureSession(listOf(inputSurface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            captureSession = session
                            session.setRepeatingRequest(req.build(), null, null)
                        }
                        override fun onConfigureFailed(session: CameraCaptureSession) {}
                    }, null)
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close() }
                override fun onError(camera: CameraDevice, error: Int) { camera.close() }
            }, null)
        } catch (_: SecurityException) {}
    }

    private fun stopCamera() {
        try { captureSession?.close() } catch (_: Throwable) {}
        try { cameraDevice?.close() } catch (_: Throwable) {}
        interceptor?.release()
        captureSession = null
        cameraDevice = null
        interceptor = null
    }

    override fun onPause() {
        super.onPause()
        stopCamera()
    }

    override fun onResume() {
        super.onResume()
        if (previewView.isAvailable) startPreviewIfReady()
    }
}
