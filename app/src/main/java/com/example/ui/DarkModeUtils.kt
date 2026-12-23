package com.example.ui

import android.content.Context
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

object DarkModeUtils {
    const val DARK_MODE_DISABLED = 0
    const val DARK_MODE_ENABLED = 1
    const val DARK_MODE_AUTO = 2

    private const val PREFS_NAME = "DarkModeUtils"
    private const val KEY_DARK_MODE = "dark_mode"
    private const val KEY_WALLPAPER_THEME_STATE = "wallpapertheme_state"

    fun getDarkMode(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_DARK_MODE, DARK_MODE_AUTO)
    }

    fun saveDarkMode(context: Context, mode: Int) {
        val sanitized = when (mode) {
            DARK_MODE_DISABLED, DARK_MODE_ENABLED, DARK_MODE_AUTO -> mode
            else -> DARK_MODE_AUTO
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DARK_MODE, sanitized)
            .apply()
    }

    fun applySavedNightMode(context: Context) {
        val mode = getDarkMode(context)
        val nightMode = when (mode) {
            DARK_MODE_DISABLED -> AppCompatDelegate.MODE_NIGHT_NO
            DARK_MODE_ENABLED -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }

    fun setDarkMode(activity: AppCompatActivity, mode: Int) {
        saveDarkMode(activity, mode)
        applySavedNightMode(activity)
        activity.delegate.applyDayNight()
    }

    fun isSamsungColorPaletteActive(context: Context): Boolean {
        return runCatching {
            Settings.System.getInt(context.contentResolver, KEY_WALLPAPER_THEME_STATE, -1) == 1
        }.getOrDefault(false)
    }
}
