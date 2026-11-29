package com.soulmask.cam.ar

import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.soulmask.cam.config.ModuleAssetLoader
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
    val faceWidth: Float = 0.42f,
    val chinX: Float = 0.5f,
    val chinY: Float = 0.78f
)

class FaceTracker(loader: ModuleAssetLoader) {
    private var landmarker: FaceLandmarker? = null
    private var lastFace = TrackedFace(valid = false)
    private var lastDetectTimeMs = 0L

    init {
        try {
            loader.ensureMediaPipeNativeLoaded()
            val modelFile = loader.extractAssetToCache("face_landmarker.task")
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
                landmarker = FaceLandmarker.createFromOptions(loader.hostContext, options)
                Log.i(TAG, "MediaPipe FaceLandmarker ready")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "FaceLandmarker init error: ${t.message}", t)
        }
    }

    fun detect(bitmap: Bitmap): TrackedFace {
        val lm = landmarker ?: return lastFace
        val now = SystemClock.uptimeMillis()
        if (now - lastDetectTimeMs < 38L) return lastFace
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
            val chin = landmarks[152]

            val dx = rightEyeOuter.x() - leftEyeOuter.x()
            val dy = rightEyeOuter.y() - leftEyeOuter.y()
            val eyeDist = hypot(dx, dy)
            val roll = atan2(dy, dx)
            val fWidth = hypot(rightCheek.x() - leftCheek.x(), rightCheek.y() - leftCheek.y())

            val raw = TrackedFace(
                valid = true,
                foreheadX = forehead.x(),
                foreheadY = forehead.y(),
                eyeDistance = eyeDist,
                rollRad = roll,
                noseBridgeX = noseBridge.x(),
                noseBridgeY = noseBridge.y(),
                faceWidth = fWidth,
                chinX = chin.x(),
                chinY = chin.y()
            )
            lastFace = smoothFace(lastFace, raw, 0.55f)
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
            faceWidth = lerp(prev.faceWidth, cur.faceWidth),
            chinX = lerp(prev.chinX, cur.chinX),
            chinY = lerp(prev.chinY, cur.chinY)
        )
    }

    fun release() {
        try { landmarker?.close() } catch (_: Throwable) {}
        landmarker = null
    }

    companion object {
        private const val TAG = "SoulMaskCam"
    }
}
