package com.soulmask.cam.config

import android.content.Context
import android.content.SharedPreferences

data class EffectSettings(
    val moduleEnabled: Boolean = true,
    val catEarsEnabled: Boolean = true,
    val blackMaskEnabled: Boolean = true,
    val smoothLevel: Float = 0.70f,
    val whitenLevel: Float = 0.45f,
    val rosyLevel: Float = 0.22f
)

object EffectConfig {
    const val PREFS_NAME = "soul_mask_prefs"

    const val KEY_ENABLED = "module_enabled"
    const val KEY_CAT_EARS = "cat_ears_enabled"
    const val KEY_BLACK_MASK = "black_mask_enabled"
    const val KEY_SMOOTH = "smooth_level"
    const val KEY_WHITEN = "whiten_level"
    const val KEY_ROSY = "rosy_level"

    fun readFromPrefs(p: SharedPreferences?): EffectSettings {
        if (p == null) return EffectSettings()
        return EffectSettings(
            moduleEnabled = p.getBoolean(KEY_ENABLED, true),
            catEarsEnabled = p.getBoolean(KEY_CAT_EARS, true),
            blackMaskEnabled = p.getBoolean(KEY_BLACK_MASK, true),
            smoothLevel = p.getFloat(KEY_SMOOTH, 0.70f),
            whitenLevel = p.getFloat(KEY_WHITEN, 0.45f),
            rosyLevel = p.getFloat(KEY_ROSY, 0.22f)
        )
    }

    fun writeToPrefs(p: SharedPreferences?, s: EffectSettings) {
        p?.edit()
            ?.putBoolean(KEY_ENABLED, s.moduleEnabled)
            ?.putBoolean(KEY_CAT_EARS, s.catEarsEnabled)
            ?.putBoolean(KEY_BLACK_MASK, s.blackMaskEnabled)
            ?.putFloat(KEY_SMOOTH, s.smoothLevel)
            ?.putFloat(KEY_WHITEN, s.whitenLevel)
            ?.putFloat(KEY_ROSY, s.rosyLevel)
            ?.apply()
    }

    fun localPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
