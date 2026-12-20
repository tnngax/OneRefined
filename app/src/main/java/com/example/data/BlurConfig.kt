package com.example.data

import androidx.annotation.Keep
import com.example.BuildConfig
import kotlin.math.roundToInt

object PrefsContract {
    const val MODULE_PACKAGE_NAME = BuildConfig.APPLICATION_ID
    const val PREFS_NAME = "lockblur_prefs"
    const val KEY_CLOCK_ENABLED = "clock_blur_enabled"
    const val KEY_CLOCK_OPACITY = "clock_blur_opacity"
    const val KEY_WIDGET_ENABLED = "widget_blur_enabled"
    const val KEY_WIDGET_OPACITY = "widget_blur_opacity"
    const val KEY_MUSIC_ENABLED = "music_blur_enabled"
    const val KEY_MUSIC_OPACITY = "music_blur_opacity"
    const val KEY_NOTIFICATION_ENABLED = "notification_blur_enabled"
    const val KEY_NOTIFICATION_OPACITY = "notification_blur_opacity"
    const val KEY_SHORTCUT_ENABLED = "shortcut_blur_enabled"
    const val KEY_SHORTCUT_OPACITY = "shortcut_blur_opacity"
    const val KEY_CLOCK_DATE_ON_TOP = "clock_date_on_top"
    const val KEY_HOME_WIDGET_ENABLED = "home_widget_blur_enabled"
    const val KEY_HOME_WIDGET_OPACITY = "home_widget_blur_opacity"
    const val KEY_HOME_DOCK_ENABLED = "home_dock_blur_enabled"
    const val KEY_HOME_DOCK_OPACITY = "home_dock_blur_opacity"
    const val KEY_HOME_SEARCH_PILL_ENABLED = "home_search_pill_enabled"
    const val KEY_HOME_SEARCH_PILL_OPACITY = "home_search_pill_opacity"
    const val KEY_HOME_WIDGET_UNBLUR_PACKAGES = "home_widget_unblur_packages"
    const val KEY_HOME_WIDGET_LABELS_ENABLED = "home_widget_labels_enabled"
    const val KEY_HOME_DARK_ICONS_ENABLED = "home_dark_icons_enabled"
    const val KEY_HOME_ICON_ENABLED = "home_icon_enabled"
    const val KEY_LOCK_NOTIF_STACK_ENABLED = "lock_notif_stack_enabled"
    const val KEY_HOME_FOLDER_BLUR_ENABLED = "home_folder_blur_enabled"
    const val KEY_HOME_FOLDER_OPACITY = "home_folder_blur_opacity"
    const val KEY_HOME_RECENTS_STACK_ENABLED = "home_recents_stack_enabled"
    const val DEFAULT_CLOCK_ENABLED = true
    const val DEFAULT_CLOCK_OPACITY = 0.50f
    const val DEFAULT_WIDGET_ENABLED = true
    const val DEFAULT_WIDGET_OPACITY = 0.50f
    const val DEFAULT_MUSIC_ENABLED = true
    const val DEFAULT_MUSIC_OPACITY = 0.50f
    const val DEFAULT_NOTIFICATION_ENABLED = true
    const val DEFAULT_NOTIFICATION_OPACITY = 0.50f
    const val DEFAULT_SHORTCUT_ENABLED = true
    const val DEFAULT_SHORTCUT_OPACITY = 0.50f
    const val DEFAULT_CLOCK_DATE_ON_TOP = false
    const val DEFAULT_HOME_WIDGET_ENABLED = true
    const val DEFAULT_HOME_WIDGET_OPACITY = 0.50f
    const val DEFAULT_HOME_DOCK_ENABLED = true
    const val DEFAULT_HOME_DOCK_OPACITY = 0.50f
    const val DEFAULT_HOME_SEARCH_PILL_ENABLED = true
    const val DEFAULT_HOME_SEARCH_PILL_OPACITY = 0.50f
    const val DEFAULT_HOME_WIDGET_UNBLUR_PACKAGES = ""
    const val DEFAULT_HOME_WIDGET_LABELS_ENABLED = true
    const val DEFAULT_HOME_DARK_ICONS_ENABLED = false
    const val DEFAULT_HOME_ICON_ENABLED = false
    const val DEFAULT_LOCK_NOTIF_STACK_ENABLED = true
    const val DEFAULT_HOME_FOLDER_BLUR_ENABLED = true
    const val DEFAULT_HOME_FOLDER_OPACITY = 0.50f
    const val DEFAULT_HOME_RECENTS_STACK_ENABLED = true
    const val ACTION_PREFS_UPDATED = "com.tn.onerefined.ACTION_PREFS_UPDATED"
    const val ACTION_STATUS_PING = "com.tn.onerefined.ACTION_STATUS_PING"
    const val PREFS_PROVIDER_AUTHORITY = "com.tn.onerefined.prefs"
    const val PREFS_PROVIDER_URI = "content://$PREFS_PROVIDER_AUTHORITY/config"
    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    const val CLOCKPACK_PACKAGE = "com.samsung.android.app.clockpack"
    const val HOME_PACKAGE = "com.sec.android.app.launcher"

    fun parsePackageSet(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSortedSet()
    }

    fun encodePackageSet(packages: Set<String>): String {
        if (packages.isEmpty()) return ""
        return packages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSortedSet()
            .joinToString(",")
    }
}

@Keep
object ModuleActivationBridge {
    @JvmStatic
    fun isSelfHooked(): Boolean = false
}

data class BlurConfig(
    val clockBlurEnabled: Boolean = PrefsContract.DEFAULT_CLOCK_ENABLED,
    val clockBlurOpacity: Float = PrefsContract.DEFAULT_CLOCK_OPACITY,
    val widgetBlurEnabled: Boolean = PrefsContract.DEFAULT_WIDGET_ENABLED,
    val widgetBlurOpacity: Float = PrefsContract.DEFAULT_WIDGET_OPACITY,
    val musicBlurEnabled: Boolean = PrefsContract.DEFAULT_MUSIC_ENABLED,
    val musicBlurOpacity: Float = PrefsContract.DEFAULT_MUSIC_OPACITY,
    val notificationBlurEnabled: Boolean = PrefsContract.DEFAULT_NOTIFICATION_ENABLED,
    val notificationBlurOpacity: Float = PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
    val shortcutBlurEnabled: Boolean = PrefsContract.DEFAULT_SHORTCUT_ENABLED,
    val shortcutBlurOpacity: Float = PrefsContract.DEFAULT_SHORTCUT_OPACITY,
    val clockDateOnTop: Boolean = PrefsContract.DEFAULT_CLOCK_DATE_ON_TOP,
    val homeWidgetBlurEnabled: Boolean = PrefsContract.DEFAULT_HOME_WIDGET_ENABLED,
    val homeWidgetBlurOpacity: Float = PrefsContract.DEFAULT_HOME_WIDGET_OPACITY,
    val homeDockBlurEnabled: Boolean = PrefsContract.DEFAULT_HOME_DOCK_ENABLED,
    val homeDockBlurOpacity: Float = PrefsContract.DEFAULT_HOME_DOCK_OPACITY,
    val homeSearchPillEnabled: Boolean = PrefsContract.DEFAULT_HOME_SEARCH_PILL_ENABLED,
    val homeSearchPillOpacity: Float = PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
    val homeWidgetUnblurPackages: Set<String> = emptySet(),
    val homeWidgetLabelsEnabled: Boolean = PrefsContract.DEFAULT_HOME_WIDGET_LABELS_ENABLED,
    val homeIconEnabled: Boolean = PrefsContract.DEFAULT_HOME_ICON_ENABLED,
    val homeDarkIconsEnabled: Boolean = PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED,
    val lockNotifStackEnabled: Boolean = PrefsContract.DEFAULT_LOCK_NOTIF_STACK_ENABLED,
    val homeFolderBlurEnabled: Boolean = PrefsContract.DEFAULT_HOME_FOLDER_BLUR_ENABLED,
    val homeFolderBlurOpacity: Float = PrefsContract.DEFAULT_HOME_FOLDER_OPACITY,
    val homeRecentsStackEnabled: Boolean = PrefsContract.DEFAULT_HOME_RECENTS_STACK_ENABLED,
) {
    val clockOpacityPercent: Int
        get() = (clockBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val widgetOpacityPercent: Int
        get() = (widgetBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val musicOpacityPercent: Int
        get() = (musicBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val notificationOpacityPercent: Int
        get() = (notificationBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val shortcutOpacityPercent: Int
        get() = (shortcutBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val homeWidgetOpacityPercent: Int
        get() = (homeWidgetBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val homeDockOpacityPercent: Int
        get() = (homeDockBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val homeSearchPillOpacityPercent: Int
        get() = (homeSearchPillOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val homeFolderOpacityPercent: Int
        get() = (homeFolderBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    fun computePendingChanges(applied: BlurConfig): PendingChanges {
        var lockCount = 0
        if (clockBlurEnabled != applied.clockBlurEnabled) lockCount += 1
        if (clockOpacityPercent != applied.clockOpacityPercent) lockCount += 1
        if (clockDateOnTop != applied.clockDateOnTop) lockCount += 1
        if (widgetBlurEnabled != applied.widgetBlurEnabled) lockCount += 1
        if (widgetOpacityPercent != applied.widgetOpacityPercent) lockCount += 1
        if (musicBlurEnabled != applied.musicBlurEnabled) lockCount += 1
        if (musicOpacityPercent != applied.musicOpacityPercent) lockCount += 1
        if (notificationBlurEnabled != applied.notificationBlurEnabled) lockCount += 1
        if (notificationOpacityPercent != applied.notificationOpacityPercent) lockCount += 1
        if (shortcutBlurEnabled != applied.shortcutBlurEnabled) lockCount += 1
        if (shortcutOpacityPercent != applied.shortcutOpacityPercent) lockCount += 1
        if (lockNotifStackEnabled != applied.lockNotifStackEnabled) lockCount += 1

        var homeCount = 0
        if (homeDockBlurEnabled != applied.homeDockBlurEnabled) homeCount += 1
        if (homeDockOpacityPercent != applied.homeDockOpacityPercent) homeCount += 1
        if (homeWidgetBlurEnabled != applied.homeWidgetBlurEnabled) homeCount += 1
        if (homeWidgetOpacityPercent != applied.homeWidgetOpacityPercent) homeCount += 1
        if (homeWidgetUnblurPackages != applied.homeWidgetUnblurPackages) homeCount += 1
        if (homeSearchPillEnabled != applied.homeSearchPillEnabled) homeCount += 1
        if (homeSearchPillOpacityPercent != applied.homeSearchPillOpacityPercent) homeCount += 1
        if (homeWidgetLabelsEnabled != applied.homeWidgetLabelsEnabled) homeCount += 1
        if (homeIconEnabled != applied.homeIconEnabled) homeCount += 1
        if (homeDarkIconsEnabled != applied.homeDarkIconsEnabled) homeCount += 1
        if (homeFolderBlurEnabled != applied.homeFolderBlurEnabled) homeCount += 1
        if (homeFolderOpacityPercent != applied.homeFolderOpacityPercent) homeCount += 1
        if (homeRecentsStackEnabled != applied.homeRecentsStackEnabled) homeCount += 1

        return PendingChanges(lockCount = lockCount, homeCount = homeCount)
    }
}

data class PendingChanges(
    val lockCount: Int = 0,
    val homeCount: Int = 0,
) {
    val totalCount: Int
        get() = lockCount + homeCount

    val needsSystemUiRestart: Boolean
        get() = lockCount > 0

    val needsHomeForceStop: Boolean
        get() = homeCount > 0
}
