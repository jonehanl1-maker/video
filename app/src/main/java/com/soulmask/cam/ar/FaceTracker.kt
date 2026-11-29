package com.soulmask.cam.ar

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import java.io.File
import java.io.FileOutputStream
import kotlin.math.atan2
import kotlin.math.hypot

data class TrackedFace(
    val valid: Boolean = false,
    val foreheadX: Float = 0.5f,
    val foreheadY: Float = 0.25f,
    val eyeDistance: Float = 0.2f,
    val rollRad: Float = 0f,
    val noseBridgeX: Float = 0.5f,
    val noseBridgeY: Float = 0.48f,
    val leftCheekX: Float = 0.32f,
    val leftCheekY: Float = 0.56f,
    val rightCheekX: Float = 0.68f,
    val rightCheekY: Float = 0.56f,
    val leftJawX: Float = 0.35f,
    val leftJawY: Float = 0.72f,
    val rightJawX: Float = 0.65f,
    val rightJawY: Float = 0.72f,
    val chinX: Float = 0.5f,
    val chinY: Float = 0.78f
)

class FaceTracker(moduleContext: Context, hostCacheDir: File? = null) {
    private var landmarker: FaceLandmarker? = null
    private var lastFace = TrackedFace(valid = false)
    private var lastDetectTimeMs = 0L

    init {
        try {
            preloadNativeLibIfNeeded(moduleContext)
            val cacheDir = hostCacheDir ?: moduleContext.cacheDir
            val modelFile = extractAssetToCache(moduleContext, cacheDir, "face_landmarker.task")
            if (modelFile != null) {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath(modelFile.absolutePath)
                    .setDelegate(Delegate.CPU)
                    .build()
                val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                    .setBaseOptions(baseOptions)
                    .setRunningMode(RunningMode.VIDEO)
                    .setNumFaces(1)
                    .setMinFaceDetectionConfidence(0.45f)
                    .setMinFacePresenceConfidence(0.45f)
                    .setMinTrackingConfidence(0.45f)
                    .build()
                landmarker = FaceLandmarker.createFromOptions(moduleContext, options)
                Log.i(TAG, "MediaPipe FaceLandmarker initialized successfully")
            } else {
                Log.w(TAG, "face_landmarker.task missing from assets")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "FaceLandmarker init error: ${t.message}", t)
        }
    }

    private fun preloadNativeLibIfNeeded(moduleContext: Context) {
        if (nativeLoaded) return
        synchronized(FaceTracker::class.java) {
            if (nativeLoaded) return
            val libDir = moduleContext.applicationInfo.nativeLibraryDir
            val soFile = File(libDir, "libmediapipe_tasks_vision_jni.so")
            if (soFile.exists()) {
                try {
                    System.load(soFile.absolutePath)
                    nativeLoaded = true
                    Log.i(TAG, "Loaded MediaPipe JNI from module libDir: ${soFile.absolutePath}")
                } catch (t: Throwable) {
                    Log.w(TAG, "System.load failed (${t.message}), will let MediaPipe load normally")
                }
            }
        }
    }

    fun detect(bitmap: Bitmap): TrackedFace {
        val lm = landmarker ?: return lastFace
        val now = SystemClock.uptimeMillis()
        if (now - lastDetectTimeMs < 40L) {
            return lastFace
        }
        lastDetectTimeMs = now

        return try {
            val mpImage = BitmapImageBuilder(bitmap).build()
            val result = lm.detectForVideo(mpImage, now)
            val landmarks = result.faceLandmarks().firstOrNull()
            if (landmarks == null || landmarks.size < 468) {
                lastFace = lastFace.copy(valid = false)
                return lastFace
            }

            val forehead = landmarks[10]
            val leftEyeOuter = landmarks[33]
            val rightEyeOuter = landmarks[263]
            val noseBridge = landmarks[6]
            val leftCheek = landmarks[234]
            val rightCheek = landmarks[454]
            val leftJaw = landmarks[172]
            val rightJaw = landmarks[397]
            val chin = landmarks[152]

            val dx = rightEyeOuter.x() - leftEyeOuter.x()
            val dy = rightEyeOuter.y() - leftEyeOuter.y()
            val eyeDist = hypot(dx, dy)
            val roll = atan2(dy, dx)

            val raw = TrackedFace(
                valid = true,
                foreheadX = forehead.x(),
                foreheadY = forehead.y(),
                eyeDistance = eyeDist,
                rollRad = roll,
                noseBridgeX = noseBridge.x(),
                noseBridgeY = noseBridge.y(),
                leftCheekX = leftCheek.x(),
                leftCheekY = leftCheek.y(),
                rightCheekX = rightCheek.x(),
                rightCheekY = rightCheek.y(),
                leftJawX = leftJaw.x(),
                leftJawY = leftJaw.y(),
                rightJawX = rightJaw.x(),
                rightJawY = rightJaw.y(),
                chinX = chin.x(),
                chinY = chin.y()
            )
            lastFace = smoothFace(lastFace, raw, alpha = 0.55f)
            lastFace
        } catch (t: Throwable) {
            Log.w(TAG, "detect error: ${t.message}")
            lastFace
        }
    }

    private fun smoothFace(prev: TrackedFace, cur: TrackedFace, alpha: Float): TrackedFace {
        if (!prev.valid) return cur
        fun lerp(a: Float, b: Float) = a + (b - a) * alpha
        return TrackedFace(
            valid = true,
            foreheadX = lerp(prev.foreheadX, cur.foreheadX),
            foreheadY = lerp(prev.foreheadY, cur.foreheadY),
            eyeDistance = lerp(prev.eyeDistance, cur.eyeDistance),
            rollRad = lerp(prev.rollRad, cur.rollRad),
            noseBridgeX = lerp(prev.noseBridgeX, cur.noseBridgeX),
            noseBridgeY = lerp(prev.noseBridgeY, cur.noseBridgeY),
            leftCheekX = lerp(prev.leftCheekX, cur.leftCheekX),
            leftCheekY = lerp(prev.leftCheekY, cur.leftCheekY),
            rightCheekX = lerp(prev.rightCheekX, cur.rightCheekX),
            rightCheekY = lerp(prev.rightCheekY, cur.rightCheekY),
            leftJawX = lerp(prev.leftJawX, cur.leftJawX),
            leftJawY = lerp(prev.leftJawY, cur.leftJawY),
            rightJawX = lerp(prev.rightJawX, cur.rightJawX),
            rightJawY = lerp(prev.rightJawY, cur.rightJawY),
            chinX = lerp(prev.chinX, cur.chinX),
            chinY = lerp(prev.chinY, cur.chinY)
        )
    }

    fun release() {
        try { landmarker?.close() } catch (_: Throwable) {}
        landmarker = null
    }

    private fun extractAssetToCache(moduleCtx: Context, cacheDir: File, assetName: String): File? {
        val out = File(cacheDir, "soulmask_$assetName")
        if (out.exists() && out.length() > 100_000L) return out
        return try {
            moduleCtx.assets.open(assetName).use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            out
        } catch (t: Throwable) {
            Log.w(TAG, "Asset $assetName extract failed: ${t.message}")
            null
        }
    }

    companion object {
        private const val TAG = "SoulMaskCam"
        @Volatile
        private var nativeLoaded = false
    }
}
