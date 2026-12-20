package com.example.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process

/**
 * Read-only ContentProvider exposing the OneRefined configuration values to SystemUI,
 * ClockPack, and One UI Home as a fallback when LSPosed's remote/shared preferences
 * are unavailable or blocked by SELinux/storage policies.
 *
 * Strictly restricts access to our own UID, SYSTEM_UID, SystemUI, ClockPack, and One UI Home.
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
        throw UnsupportedOperationException("LockBlurPrefsProvider is read-only")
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
        )
    }
}
