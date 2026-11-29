package com.soulmask.cam.config

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import de.robv.android.xposed.XSharedPreferences

data class EffectSettings(
    val moduleEnabled: Boolean = true,
    val catEarsEnabled: Boolean = true,
    val blackMaskEnabled: Boolean = true,
    val smoothLevel: Float = 0.65f,   // 磨皮 0.0 - 1.0
    val whitenLevel: Float = 0.35f,   // 美白 0.0 - 1.0
    val rosyLevel: Float = 0.20f      // 红润 0.0 - 1.0
)

object EffectConfig {
    const val MODULE_PACKAGE = "com.soulmask.cam"
    const val PREFS_NAME = "soul_mask_prefs"

    const val KEY_ENABLED = "module_enabled"
    const val KEY_CAT_EARS = "cat_ears_enabled"
    const val KEY_BLACK_MASK = "black_mask_enabled"
    const val KEY_SMOOTH = "smooth_level"
    const val KEY_WHITEN = "whiten_level"
    const val KEY_ROSY = "rosy_level"

    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    fun getAppPrefs(context: Context): SharedPreferences {
        return try {
            // LSPosed API 93+ intercepts MODE_WORLD_READABLE safely
            context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            // Fallback when LSPosed module is not yet activated
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun readFromApp(context: Context): EffectSettings {
        val p = getAppPrefs(context)
        return EffectSettings(
            moduleEnabled = p.getBoolean(KEY_ENABLED, true),
            catEarsEnabled = p.getBoolean(KEY_CAT_EARS, true),
            blackMaskEnabled = p.getBoolean(KEY_BLACK_MASK, true),
            smoothLevel = p.getFloat(KEY_SMOOTH, 0.65f),
            whitenLevel = p.getFloat(KEY_WHITEN, 0.35f),
            rosyLevel = p.getFloat(KEY_ROSY, 0.20f)
        )
    }

    fun saveFromApp(context: Context, s: EffectSettings) {
        getAppPrefs(context).edit()
            .putBoolean(KEY_ENABLED, s.moduleEnabled)
            .putBoolean(KEY_CAT_EARS, s.catEarsEnabled)
            .putBoolean(KEY_BLACK_MASK, s.blackMaskEnabled)
            .putFloat(KEY_SMOOTH, s.smoothLevel)
            .putFloat(KEY_WHITEN, s.whitenLevel)
            .putFloat(KEY_ROSY, s.rosyLevel)
            .apply()
    }

    fun createXPrefs(): XSharedPreferences {
        return XSharedPreferences(MODULE_PACKAGE, PREFS_NAME).apply {
            makeWorldReadable()
        }
    }

    fun readFromXposed(xPrefs: XSharedPreferences): EffectSettings {
        xPrefs.reload()
        return EffectSettings(
            moduleEnabled = xPrefs.getBoolean(KEY_ENABLED, true),
            catEarsEnabled = xPrefs.getBoolean(KEY_CAT_EARS, true),
            blackMaskEnabled = xPrefs.getBoolean(KEY_BLACK_MASK, true),
            smoothLevel = xPrefs.getFloat(KEY_SMOOTH, 0.65f),
            whitenLevel = xPrefs.getFloat(KEY_WHITEN, 0.35f),
            rosyLevel = xPrefs.getFloat(KEY_ROSY, 0.20f)
        )
    }
}
