package com.soulmask.cam.config

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile

class ModuleAssetLoader(
    val hostContext: Context,
    private val moduleApkPath: String?
) {
    private fun openAsset(assetName: String): InputStream? {
        if (!moduleApkPath.isNullOrEmpty()) {
            try {
                ZipFile(moduleApkPath).use { zf ->
                    val entry = zf.getEntry("assets/$assetName")
                    if (entry != null) {
                        val bytes = zf.getInputStream(entry).use { it.readBytes() }
                        return bytes.inputStream()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ZipFile openAsset($assetName) failed: ${t.message}")
            }
        }
        return try {
            hostContext.assets.open(assetName)
        } catch (t: Throwable) {
            Log.w(TAG, "Context openAsset($assetName) failed: ${t.message}")
            null
        }
    }

    fun decodeBitmap(assetName: String): Bitmap? {
        return try {
            openAsset(assetName)?.use { BitmapFactory.decodeStream(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "decodeBitmap($assetName) failed: ${t.message}")
            null
        }
    }

    fun extractAssetToCache(assetName: String): File? {
        val out = File(hostContext.cacheDir, "soulmask_v3_$assetName")
        if (out.exists() && out.length() > 100_000L) return out
        return try {
            val ins = openAsset(assetName) ?: return null
            ins.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            out
        } catch (t: Throwable) {
            Log.w(TAG, "extractAssetToCache($assetName) failed: ${t.message}")
            null
        }
    }

    fun ensureMediaPipeNativeLoaded() {
        if (nativeLoaded) return
        synchronized(ModuleAssetLoader::class.java) {
            if (nativeLoaded) return
            if (moduleApkPath.isNullOrEmpty()) {
                try {
                    System.loadLibrary("mediapipe_tasks_vision_jni")
                    nativeLoaded = true
                } catch (_: Throwable) {}
                return
            }

            val abi = if (Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) "arm64-v8a" else "armeabi-v7a"
            val shortAbi = if (abi == "arm64-v8a") "arm64" else "arm"
            val apkParent = File(moduleApkPath).parentFile
            val preExtracted = File(apkParent, "lib/$shortAbi/libmediapipe_tasks_vision_jni.so")
            if (preExtracted.exists() && preExtracted.canRead()) {
                try {
                    System.load(preExtracted.absolutePath)
                    nativeLoaded = true
                    Log.i(TAG, "Loaded MediaPipe JNI from ${preExtracted.absolutePath}")
                    return
                } catch (t: Throwable) {
                    Log.w(TAG, "Direct .so load failed: ${t.message}")
                }
            }

            try {
                val targetSo = File(hostContext.codeCacheDir, "libmediapipe_tasks_vision_jni.so")
                if (!targetSo.exists() || targetSo.length() < 100_000L) {
                    ZipFile(moduleApkPath).use { zf ->
                        val entry = zf.getEntry("lib/$abi/libmediapipe_tasks_vision_jni.so")
                        if (entry != null) {
                            zf.getInputStream(entry).use { ins ->
                                FileOutputStream(targetSo).use { out -> ins.copyTo(out) }
                            }
                            targetSo.setReadable(true, false)
                            targetSo.setExecutable(true, false)
                        }
                    }
                }
                if (targetSo.exists()) {
                    System.load(targetSo.absolutePath)
                    nativeLoaded = true
                    Log.i(TAG, "Loaded MediaPipe JNI from extracted cache: ${targetSo.absolutePath}")
                }
                Unit
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load MediaPipe JNI in hooked process: ${t.message}", t)
            }
        }
    }

    companion object {
        private const val TAG = "SoulMaskCam"
        @Volatile
        private var nativeLoaded = false
    }
}
