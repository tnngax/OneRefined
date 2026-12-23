package com.example.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.FileNotFoundException

/**
 * ContentProvider exposing the OneRefined configuration values to SystemUI,
 * ClockPack, and One UI Home as a fallback when LSPosed's remote/shared preferences
 * are unavailable or blocked by SELinux/storage policies.
 *
 * Updates are strictly limited to clock position keys from allowed system/module callers.
 */
class LockBlurPrefsProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val ctx = context?.applicationContext ?: context ?: return null
        if (!isCallerAllowed(ctx)) return null

        val config = SettingsRepository(ctx).loadConfig(healStaleStores = false)
        val cursor = MatrixCursor(COLUMNS, 1)
        cursor.addRow(
            arrayOf<Any>(
                if (config.clockBlurEnabled) 1 else 0,
                config.clockBlurOpacity,
                if (config.widgetBlurEnabled) 1 else 0,
                config.widgetBlurOpacity,
                if (config.musicBlurEnabled) 1 else 0,
                config.musicBlurOpacity,
                if (config.notificationBlurEnabled) 1 else 0,
                config.notificationBlurOpacity,
                if (config.shortcutBlurEnabled) 1 else 0,
                config.shortcutBlurOpacity,
                if (config.clockDateOnTop) 1 else 0,
                if (config.homeWidgetBlurEnabled) 1 else 0,
                config.homeWidgetBlurOpacity,
                if (config.homeDockBlurEnabled) 1 else 0,
                config.homeDockBlurOpacity,
                if (config.homeSearchPillEnabled) 1 else 0,
                config.homeSearchPillOpacity,
                PrefsContract.encodePackageSet(config.homeWidgetUnblurPackages),
                if (config.homeWidgetLabelsEnabled) 1 else 0,
                if (config.homeIconEnabled) 1 else 0,
                if (config.homeDarkIconsEnabled) 1 else 0,
                if (config.lockNotifStackEnabled) 1 else 0,
                if (config.homeFolderBlurEnabled) 1 else 0,
                config.homeFolderBlurOpacity,
                if (config.homeRecentsStackEnabled) 1 else 0,
                if (config.clockPosEnabled) 1 else 0,
                config.clockPosXRatio,
                config.clockPosYRatio,
                config.clockPosScale,
                if (config.depthWallpaperEnabled) 1 else 0,
            ),
        )
        return cursor
    }

    private fun isCallerAllowed(ctx: Context): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.myUid() || callingUid == Process.SYSTEM_UID) {
            return true
        }
        val packages = ctx.packageManager.getPackagesForUid(callingUid) ?: return false
        return packages.any { pkg ->
            pkg == PrefsContract.SYSTEMUI_PACKAGE ||
                pkg == PrefsContract.CLOCKPACK_PACKAGE ||
                pkg == PrefsContract.HOME_PACKAGE ||
                pkg == PrefsContract.MODULE_PACKAGE_NAME
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw UnsupportedOperationException("LockBlurPrefsProvider is read-only")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw UnsupportedOperationException("LockBlurPrefsProvider is read-only")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        val ctx = context?.applicationContext ?: context ?: return 0
        if (!isCallerAllowed(ctx) || values == null || values.size() == 0) return 0

        val hasEnabled = values.containsKey(PrefsContract.KEY_CLOCK_POS_ENABLED)
        val hasX = values.containsKey(PrefsContract.KEY_CLOCK_POS_X_RATIO)
        val hasY = values.containsKey(PrefsContract.KEY_CLOCK_POS_Y_RATIO)
        val hasScale = values.containsKey(PrefsContract.KEY_CLOCK_POS_SCALE)
        val hasDepth = values.containsKey(PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED)
        if (!hasEnabled && !hasX && !hasY && !hasScale && !hasDepth) return 0

        val repo = SettingsRepository(ctx)
        val current = repo.loadConfig(healStaleStores = false)
        var nextEnabled = current.clockPosEnabled
        var nextX = current.clockPosXRatio
        var nextY = current.clockPosYRatio
        var nextScale = current.clockPosScale
        var nextDepth = current.depthWallpaperEnabled

        if (hasEnabled) {
            nextEnabled = when (val raw = values.get(PrefsContract.KEY_CLOCK_POS_ENABLED)) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                else -> current.clockPosEnabled
            }
        }
        if (hasX) {
            val rawX = values.getAsFloat(PrefsContract.KEY_CLOCK_POS_X_RATIO)
            if (rawX != null && rawX.isFinite()) {
                nextX = rawX.coerceIn(0f, 1f)
            }
        }
        if (hasY) {
            val rawY = values.getAsFloat(PrefsContract.KEY_CLOCK_POS_Y_RATIO)
            if (rawY != null && rawY.isFinite()) {
                nextY = if (rawY < 0f) -1f else rawY.coerceIn(0f, 1f)
            }
        }
        if (hasScale) {
            val rawScale = values.getAsFloat(PrefsContract.KEY_CLOCK_POS_SCALE)
            if (rawScale != null && rawScale.isFinite()) {
                nextScale = rawScale.coerceIn(
                    PrefsContract.MIN_CLOCK_POS_SCALE,
                    PrefsContract.MAX_CLOCK_POS_SCALE,
                )
            }
        }
        if (hasDepth) {
            nextDepth = when (val raw = values.get(PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED)) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                else -> current.depthWallpaperEnabled
            }
        }

        val updated = current.copy(
            clockPosEnabled = nextEnabled,
            clockPosXRatio = nextX,
            clockPosYRatio = nextY,
            clockPosScale = nextScale,
            depthWallpaperEnabled = nextDepth,
        )
        repo.saveConfig(updated)
        return 1
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context?.applicationContext ?: context ?: return null
        if (!isCallerAllowed(ctx)) throw SecurityException("Caller not allowed")

        return when (uri.lastPathSegment) {
            "depth_input" -> {
                if (!mode.contains("w")) throw SecurityException("Write mode required for depth_input")
                val file = DepthWallpaperProcessor.inputFile(ctx)
                file.parentFile?.mkdirs()
                ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE or
                        ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY,
                )
            }
            "depth_mask" -> {
                if (mode.contains("w")) throw SecurityException("Read-only URI: depth_mask")
                val file = DepthWallpaperProcessor.maskFile(ctx)
                if (!file.exists()) throw FileNotFoundException("Depth mask not generated yet")
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            else -> throw FileNotFoundException("Unknown URI path: $uri")
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context?.applicationContext ?: context ?: return null
        if (!isCallerAllowed(ctx)) return null

        if (method == PrefsContract.METHOD_GENERATE_DEPTH) {
            val status = DepthWallpaperProcessor.generateFromInputFile(ctx)
            return Bundle().apply {
                putString(PrefsContract.METHOD_RESULT_STATUS, status)
            }
        }
        return super.call(method, arg, extras)
    }

    companion object {
        val COLUMNS = arrayOf(
            PrefsContract.KEY_CLOCK_ENABLED,
            PrefsContract.KEY_CLOCK_OPACITY,
            PrefsContract.KEY_WIDGET_ENABLED,
            PrefsContract.KEY_WIDGET_OPACITY,
            PrefsContract.KEY_MUSIC_ENABLED,
            PrefsContract.KEY_MUSIC_OPACITY,
            PrefsContract.KEY_NOTIFICATION_ENABLED,
            PrefsContract.KEY_NOTIFICATION_OPACITY,
            PrefsContract.KEY_SHORTCUT_ENABLED,
            PrefsContract.KEY_SHORTCUT_OPACITY,
            PrefsContract.KEY_CLOCK_DATE_ON_TOP,
            PrefsContract.KEY_HOME_WIDGET_ENABLED,
            PrefsContract.KEY_HOME_WIDGET_OPACITY,
            PrefsContract.KEY_HOME_DOCK_ENABLED,
            PrefsContract.KEY_HOME_DOCK_OPACITY,
            PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED,
            PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
            PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
            PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED,
            PrefsContract.KEY_HOME_ICON_ENABLED,
            PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
            PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED,
            PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED,
            PrefsContract.KEY_HOME_FOLDER_OPACITY,
            PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED,
            PrefsContract.KEY_CLOCK_POS_ENABLED,
            PrefsContract.KEY_CLOCK_POS_X_RATIO,
            PrefsContract.KEY_CLOCK_POS_Y_RATIO,
            PrefsContract.KEY_CLOCK_POS_SCALE,
            PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED,
        )
    }
}
