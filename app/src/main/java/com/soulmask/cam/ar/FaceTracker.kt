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
    // Forehead / head orientation for cat ears (normalized 0..1)
    val foreheadX: Float = 0.5f,
    val foreheadY: Float = 0.25f,
    val eyeDistance: Float = 0.2f,
    val rollRad: Float = 0f,
    // Mask anchor points (normalized 0..1):
    // noseBridge, leftCheek, rightCheek, chin, leftJaw, rightJaw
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

class FaceTracker(moduleContext: Context) {
    private var landmarker: FaceLandmarker? = null
    private var lastFace = TrackedFace(valid = false)
    private var lastDetectTimeMs = 0L

    init {
        try {
            val modelFile = extractAssetToCache(moduleContext, "face_landmarker.task")
            if (modelFile != null) {
                val baseOptions = BaseOptions.builder()
                    .setModelAssetPath(modelFile.absolutePath)
                    .setDelegate(Delegate.CPU) // Safe across hooked processes & all GPUs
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
                Log.i(TAG, "MediaPipe FaceLandmarker initialized")
            } else {
                Log.w(TAG, "face_landmarker.task missing from assets; AR tracking disabled")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to init FaceLandmarker: ${t.message}", t)
        }
    }

    fun detect(bitmap: Bitmap): TrackedFace {
        val lm = landmarker ?: return lastFace
        val now = SystemClock.uptimeMillis()
        // Run detection at ~20-25 Hz to keep 30fps video smooth on mobile CPU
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

            // Key MediaPipe 468/478 landmark indices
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
        try {
            landmarker?.close()
        } catch (_: Throwable) {
        }
        landmarker = null
    }

    private fun extractAssetToCache(context: Context, assetName: String): File? {
        val out = File(context.cacheDir, assetName)
        if (out.exists() && out.length() > 100_000L) return out
        return try {
            context.assets.open(assetName).use { input ->
                FileOutputStream(out).use { output ->
                    input.copyTo(output)
                }
            }
            out
        } catch (t: Throwable) {
            Log.w(TAG, "Asset $assetName not found: ${t.message}")
            null
        }
    }

    companion object {
        private const val TAG = "SoulMaskCam"
    }
}
