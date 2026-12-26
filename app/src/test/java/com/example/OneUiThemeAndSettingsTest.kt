package com.example

import android.content.Context
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.appcompat.view.menu.SeslMenuItem
import androidx.apppickerview.widget.AppPickerView
import androidx.core.view.MenuItemCompat
import androidx.preference.Preference
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppUpdateChecker
import com.example.data.BlurConfig
import com.example.data.EnvironmentInfo
import com.example.data.PendingChanges
import com.example.data.UpdateCheckResult
import com.example.hook.LockClockPositionOverlay
import com.example.ui.AppSettingsActivity
import com.example.ui.AppSettingsFragment
import com.example.ui.ClassicAboutActivity
import com.example.ui.DarkModeUtils
import com.example.ui.HomeScreenPrefsFragment
import com.example.ui.LockScreenPrefsFragment
import com.example.ui.MainUiState
import com.example.ui.ModuleStatus
import com.example.ui.ModuleStatusCardBinder
import com.example.ui.OpacitySliderPreference
import com.example.ui.StyleSpinnerPreference
import com.example.ui.SwitchActionPreference
import com.example.ui.WidgetExclusionPickerActivity
import com.google.android.material.tabs.TabLayout
import dev.oneuiproject.oneui.layout.AppInfoLayout
import dev.oneuiproject.oneui.layout.Badge
import dev.oneuiproject.oneui.layout.ToolbarLayout
import dev.oneuiproject.oneui.widget.RoundedFrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OneUiThemeAndSettingsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("DarkModeUtils", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun darkModeUtilsPersistsModesAndValidatesFallback() {
        assertEquals(DarkModeUtils.DARK_MODE_AUTO, DarkModeUtils.getDarkMode(context))

        DarkModeUtils.saveDarkMode(context, DarkModeUtils.DARK_MODE_ENABLED)
        assertEquals(DarkModeUtils.DARK_MODE_ENABLED, DarkModeUtils.getDarkMode(context))

        DarkModeUtils.saveDarkMode(context, DarkModeUtils.DARK_MODE_DISABLED)
        assertEquals(DarkModeUtils.DARK_MODE_DISABLED, DarkModeUtils.getDarkMode(context))

        DarkModeUtils.saveDarkMode(context, 999)
        assertEquals(DarkModeUtils.DARK_MODE_AUTO, DarkModeUtils.getDarkMode(context))
    }

    @Test
    fun samsungColorPaletteDetectionReadsWallpaperThemeState() {
        Settings.System.putInt(context.contentResolver, "wallpapertheme_state", 0)
        assertFalse(DarkModeUtils.isSamsungColorPaletteActive(context))

        Settings.System.putInt(context.contentResolver, "wallpapertheme_state", 1)
        assertTrue(DarkModeUtils.isSamsungColorPaletteActive(context))
    }

    @Test
    fun mainActivityHostsOneUiToolbarBottomNavAndPrefsFragments() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val initialFrag = activity.supportFragmentManager.findFragmentById(R.id.fragment_container)
        assertTrue(initialFrag is LockScreenPrefsFragment)
        val lockPrefs = initialFrag as LockScreenPrefsFragment
        assertTrue(lockPrefs.findPreference<Preference>("clock_blur_opacity") is OpacitySliderPreference)
        assertTrue(lockPrefs.findPreference<Preference>("clock_date_on_top") is StyleSpinnerPreference)
        assertTrue(lockPrefs.findPreference<Preference>("clock_pos_enabled") is SwitchActionPreference)
        listOf(
            "clock_blur_enabled",
            "clock_blur_opacity",
            "clock_date_on_top",
            "clock_pos_enabled",
            "widget_blur_enabled",
            "widget_blur_opacity",
            "music_blur_enabled",
            "music_blur_opacity",
            "notification_blur_enabled",
            "notification_blur_opacity",
            "lock_notif_stack_enabled",
            "shortcut_blur_enabled",
            "shortcut_blur_opacity",
        ).forEach { key ->
            val pref = lockPrefs.findPreference<Preference>(key)
            assertNotNull("Expected lock preference $key", pref)
            assertNull("Expected no icon on $key", pref?.icon)
            assertFalse("Expected no icon space reserved on $key", pref?.isIconSpaceReserved == true)
        }

        val tabs = activity.findViewById<TabLayout>(R.id.bottom_navigation)
        assertNotNull(tabs)
        assertNull("Expected bottom_navigation to inherit uniform footer background", tabs.background)
        assertEquals(2, tabs.tabCount)
        assertEquals(activity.getString(R.string.tab_lock_screen), tabs.getTabAt(0)?.text?.toString())
        assertEquals(activity.getString(R.string.tab_home_screen), tabs.getTabAt(1)?.text?.toString())

        tabs.getTabAt(1)?.select()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val homeFrag = activity.supportFragmentManager.findFragmentById(R.id.fragment_container)
        assertTrue(homeFrag is HomeScreenPrefsFragment)
        val homePrefs = homeFrag as HomeScreenPrefsFragment
        assertNull(homePrefs.findPreference<Preference>("home_icon_enabled"))
        val homeIconPref = homePrefs.findPreference<Preference>("home_dark_icons_enabled")
        assertTrue(homeIconPref is StyleSpinnerPreference)
        assertEquals(activity.getString(R.string.home_dark_icons_title), homeIconPref?.title?.toString())
        assertTrue(homeIconPref?.parent?.title.isNullOrEmpty())
        val homeWidgetPref = homePrefs.findPreference<Preference>("home_widget_blur_enabled")
        val homeWidgetLabelsPref = homePrefs.findPreference<Preference>("home_widget_labels_enabled")
        assertNotNull(homeWidgetPref?.parent)
        assertEquals(homeWidgetPref?.parent, homeWidgetLabelsPref?.parent)
        listOf(
            "home_dock_blur_enabled",
            "home_dock_blur_opacity",
            "home_widget_blur_enabled",
            "home_widget_blur_opacity",
            "home_widget_unblur",
            "home_search_pill_enabled",
            "home_search_pill_opacity",
            "home_widget_labels_enabled",
            "home_dark_icons_enabled",
            "home_folder_blur_enabled",
            "home_folder_blur_opacity",
            "home_recents_stack_enabled",
        ).forEach { key ->
            val pref = homePrefs.findPreference<Preference>(key)
            assertNotNull("Expected home preference $key", pref)
            assertNull("Expected no icon on $key", pref?.icon)
            assertFalse("Expected no icon space reserved on $key", pref?.isIconSpaceReserved == true)
        }

        val inflater = LayoutInflater.from(activity)
        assertNull(inflater.inflate(R.layout.pref_oneui_opacity, null).findViewById<View>(android.R.id.icon))
        assertNull(inflater.inflate(R.layout.pref_oneui_style_spinner, null).findViewById<View>(android.R.id.icon))
        val switchActionView = inflater.inflate(R.layout.pref_oneui_switch_action, null)
        assertNull(switchActionView.findViewById<View>(android.R.id.icon))
        assertNotNull(switchActionView.findViewById<View>(R.id.action_button))

        val opacityItemView = inflater.inflate(R.layout.pref_oneui_opacity, null)
        val opacityHolder = androidx.preference.PreferenceViewHolder.createInstanceForTests(opacityItemView)
        val subItemPref = homePrefs.findPreference<Preference>("home_dock_blur_opacity")!!
        subItemPref.isEnabled = false
        subItemPref.onBindViewHolder(opacityHolder)

        val spinnerItemView = inflater.inflate(R.layout.pref_oneui_style_spinner, null)
        val spinnerHolder = androidx.preference.PreferenceViewHolder.createInstanceForTests(spinnerItemView)
        homeIconPref!!.isEnabled = false
        homeIconPref.onBindViewHolder(spinnerHolder)

        val subTitle = opacityItemView.findViewById<TextView>(android.R.id.title)
        val iconTitle = spinnerItemView.findViewById<TextView>(android.R.id.title)
        assertEquals(subTitle.alpha, iconTitle.alpha, 0.001f)
        assertEquals(subTitle.currentTextColor, iconTitle.currentTextColor)
    }

    @Test
    fun blurConfigGuardsOpacityAgainstNaNAndInfinity() {
        val config = BlurConfig(
            clockBlurOpacity = Float.NaN,
            widgetBlurOpacity = Float.POSITIVE_INFINITY,
            musicBlurOpacity = Float.NEGATIVE_INFINITY,
        )
        assertEquals(50, config.clockOpacityPercent)
        assertEquals(50, config.widgetOpacityPercent)
        assertEquals(50, config.musicOpacityPercent)
    }

    @Test
    fun appSettingsActivityHostsPreferencesWithoutIconsOrSummaries() {
        val controller = Robolectric.buildActivity(AppSettingsActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val fragment = activity.supportFragmentManager.findFragmentById(R.id.frag_container)
        assertTrue(fragment is AppSettingsFragment)
        val prefs = fragment as AppSettingsFragment
        assertNull("Expected color_palette to be removed", prefs.findPreference<Preference>("color_palette"))
        listOf("dark_mode", "dark_mode_auto", "about").forEach { key ->
            val pref = prefs.findPreference<Preference>(key)
            assertNotNull("Expected preference $key", pref)
            assertNull("Expected no icon on $key", pref?.icon)
            assertTrue("Expected empty summary on $key", pref?.summary.isNullOrEmpty())
        }
    }

    @Test
    fun classicAboutActivityRemovesDemoButtonAndShowsAppInfoLayout() {
        val controller = Robolectric.buildActivity(ClassicAboutActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val appInfoLayout = activity.findViewById<AppInfoLayout>(R.id.appInfoLayout)
        assertNotNull(appInfoLayout)
        assertNotNull(activity.findViewById<View>(R.id.btn_about_github))
    }

    @Test
    fun appUpdateCheckerComparesFlexibleReleaseTagsAndParsesJson() {
        assertTrue(AppUpdateChecker.compareVersions("v1", "v2")!! < 0)
        assertTrue(AppUpdateChecker.compareVersions("v2", "v2.5")!! < 0)
        assertTrue(AppUpdateChecker.compareVersions("v2.5", "v2.10")!! < 0)
        assertTrue(AppUpdateChecker.compareVersions("v2.5.1", "v2.5")!! > 0)
        assertEquals(0, AppUpdateChecker.compareVersions("v3", "3.0"))
        assertEquals(0, AppUpdateChecker.compareVersions("V3.0", "3.0.0"))
        assertNull(AppUpdateChecker.compareVersions("nightly", "3.0"))
        assertNull(AppUpdateChecker.compareVersions("", "3.0"))

        val newerJson = """
            {
              "tag_name": "v3.1",
              "html_url": "https://github.com/tnngax/OneRefined/releases/tag/v3.1"
            }
        """.trimIndent()
        val available = AppUpdateChecker.parseLatestReleaseJson(newerJson, "3.0")
        assertTrue(available is UpdateCheckResult.UpdateAvailable)
        available as UpdateCheckResult.UpdateAvailable
        assertEquals("v3.1", available.latestVersion)
        assertEquals("https://github.com/tnngax/OneRefined/releases/tag/v3.1", available.releaseUrl)

        val olderJson = """
            {
              "tag_name": "v2.0",
              "html_url": "https://github.com/tnngax/OneRefined/releases/tag/v2.0"
            }
        """.trimIndent()
        assertTrue(AppUpdateChecker.parseLatestReleaseJson(olderJson, "3.0") is UpdateCheckResult.UpToDate)

        val untrustedUrlJson = """
            {
              "tag_name": "v4",
              "html_url": "https://evil.example/app.apk"
            }
        """.trimIndent()
        val safeResult = AppUpdateChecker.parseLatestReleaseJson(untrustedUrlJson, "3.0")
            as UpdateCheckResult.UpdateAvailable
        assertEquals(AppUpdateChecker.RELEASES_PAGE_URL, safeResult.releaseUrl)

        assertEquals(
            UpdateCheckResult.NoConnection,
            AppUpdateChecker.parseLatestReleaseJson("not-json", "3.0"),
        )
    }

    @Test
    fun updateAvailableAddsDotBadgeToOverflowSettingsMenuItemAndAboutPreference() {
        try {
            AppUpdateChecker.setLatestResultForTests(
                UpdateCheckResult.UpdateAvailable(
                    latestVersion = "v9.9.9",
                    releaseUrl = AppUpdateChecker.RELEASES_PAGE_URL,
                ),
            )
            val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
            val mainActivity = mainController.get()
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            val toolbar = mainActivity.findViewById<ToolbarLayout>(R.id.toolbar_layout).toolbar
            val settingsItem = toolbar.menu.findItem(R.id.action_app_settings)
            assertNotNull(settingsItem)
            mainActivity.applyAppSettingsMenuState(toolbar.menu, updateAvailable = true)
            assertEquals(Badge.DOT.toBadgeText(), (settingsItem as SeslMenuItem).badgeText)
            assertTrue(
                MenuItemCompat.getContentDescription(settingsItem)?.toString()
                    ?.contains(mainActivity.getString(androidx.appcompat.R.string.sesl_action_menu_overflow_badge_description)) == true,
            )

            mainActivity.applyAppSettingsMenuState(toolbar.menu, updateAvailable = false)
            assertEquals(Badge.NONE.toBadgeText(), settingsItem.badgeText)

            val settingsController = Robolectric.buildActivity(AppSettingsActivity::class.java).setup()
            val settingsActivity = settingsController.get()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val prefs = settingsActivity.supportFragmentManager
                .findFragmentById(R.id.frag_container) as AppSettingsFragment
            val aboutPref = prefs.findPreference<Preference>("about")
            assertNotNull(aboutPref)
            assertTrue("Expected dot badge on Thông tin OneRefined when update is available", aboutPref!!.dotVisibility)

            AppUpdateChecker.setLatestResultForTests(UpdateCheckResult.UpToDate("3.2.2"))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Expected dot badge cleared when up to date", aboutPref.dotVisibility)
        } finally {
            AppUpdateChecker.setLatestResultForTests(null)
        }
    }

    @Test
    fun recheckButtonShowsOneUiSpinnerAndCheckingLabelWhenProbing() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val card = LayoutInflater.from(activity).inflate(R.layout.view_module_status_card, null)
        val env = EnvironmentInfo(hasRoot = false, root = null, xposed = null)

        val idleState = MainUiState(
            isModuleActive = false,
            envInfo = env,
            isProbingEnv = false,
        )
        assertEquals(ModuleStatus.Inactive, idleState.moduleStatus)
        ModuleStatusCardBinder.bind(card, idleState) {}

        val button = card.findViewById<View>(R.id.recheck_status_button)
        val progress = card.findViewById<View>(R.id.recheck_status_progress)
        val label = card.findViewById<TextView>(R.id.recheck_status_label)
        assertEquals(View.VISIBLE, button.visibility)
        assertTrue(button.isEnabled)
        assertEquals(View.GONE, progress.visibility)
        assertEquals(activity.getString(R.string.status_recheck_button), label.text.toString())

        val probingState = idleState.copy(isProbingEnv = true)
        ModuleStatusCardBinder.bind(card, probingState) {}
        assertEquals(View.VISIBLE, button.visibility)
        assertFalse(button.isEnabled)
        assertEquals(View.VISIBLE, progress.visibility)
        assertEquals(activity.getString(R.string.status_checking_title), label.text.toString())
    }

    @Test
    fun restartPopupShowsNewContentBadgeOnlyOnAffectedTargetRows() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val toolbarLayout = activity.findViewById<ToolbarLayout>(R.id.toolbar_layout)
        val restartItem = toolbarLayout.toolbar.menu.findItem(R.id.action_restart)
        assertNotNull(restartItem)
        assertNull((restartItem as? SeslMenuItem)?.badgeText)

        val popupView = LayoutInflater.from(activity).inflate(R.layout.popup_restart_menu, null)
        val launcherBadge = popupView.findViewById<View>(R.id.popup_restart_launcher_badge)
        val systemUiBadge = popupView.findViewById<View>(R.id.popup_restart_systemui_badge)

        activity.bindRestartPopupContent(popupView, PendingChanges(lockCount = 0, homeCount = 0), {}, {})
        assertEquals(View.GONE, launcherBadge.visibility)
        assertEquals(View.GONE, systemUiBadge.visibility)

        activity.bindRestartPopupContent(popupView, PendingChanges(lockCount = 1, homeCount = 0), {}, {})
        assertEquals(View.GONE, launcherBadge.visibility)
        assertEquals(View.VISIBLE, systemUiBadge.visibility)

        activity.bindRestartPopupContent(popupView, PendingChanges(lockCount = 0, homeCount = 1), {}, {})
        assertEquals(View.VISIBLE, launcherBadge.visibility)
        assertEquals(View.GONE, systemUiBadge.visibility)

        activity.bindRestartPopupContent(popupView, PendingChanges(lockCount = 2, homeCount = 1), {}, {})
        assertEquals(View.VISIBLE, launcherBadge.visibility)
        assertEquals(View.VISIBLE, systemUiBadge.visibility)
    }

    @Test
    fun lockEditorOverlayHidesDoneButtonUntilChangesDetected() {
        val overlay = LockClockPositionOverlay(
            context = context,
            isVietnamese = true,
            onDragStart = {},
            onDragTo = { _, _ -> },
            onDragEnd = {},
            onResizeTo = { _, _, _ -> },
            onResizeEnd = {},
            onToggleDepth = {},
            onCancelDepthProcessing = {},
            onReset = {},
            onCancel = {},
            onDone = {},
        )

        assertFalse(overlay.isDoneButtonVisible())

        overlay.setHasChanges(true)
        assertTrue(overlay.isDoneButtonVisible())

        overlay.setDepthProcessing(true)
        assertTrue(overlay.isDoneButtonVisible())
        overlay.setDepthProcessing(false)
        assertTrue(overlay.isDoneButtonVisible())

        overlay.setHasChanges(false)
        assertFalse(overlay.isDoneButtonVisible())
    }

    @Test
    fun statusCardHidesCircleDuringCheckingAndShowsCheckmarkWhenActive() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val card = LayoutInflater.from(activity).inflate(R.layout.view_module_status_card, null)

        val statusIconBg = card.findViewById<View>(R.id.status_icon_bg)
        val statusIcon = card.findViewById<android.widget.ImageView>(R.id.status_icon)
        val statusProgress = card.findViewById<View>(R.id.status_progress)

        val checkingState = MainUiState(
            isModuleActive = false,
            envInfo = null,
            isProbingEnv = true,
        )
        assertEquals(ModuleStatus.Checking, checkingState.moduleStatus)
        ModuleStatusCardBinder.bind(card, checkingState) {}
        assertEquals(View.GONE, statusIconBg.visibility)
        assertEquals(View.GONE, statusIcon.visibility)
        assertEquals(View.VISIBLE, statusProgress.visibility)

        val activeState = MainUiState(
            isModuleActive = true,
            envInfo = EnvironmentInfo(hasRoot = true, root = null, xposed = null),
            isProbingEnv = false,
        )
        assertEquals(ModuleStatus.Active, activeState.moduleStatus)
        ModuleStatusCardBinder.bind(card, activeState) {}
        assertEquals(View.VISIBLE, statusIconBg.visibility)
        assertEquals(View.VISIBLE, statusIcon.visibility)
        assertEquals(View.GONE, statusProgress.visibility)
        assertEquals(
            dev.oneuiproject.oneui.R.drawable.ic_oui_selected,
            Shadows.shadowOf(statusIcon.drawable).createdFromResId,
        )
    }

    @Test
    fun widgetExclusionPickerActivityUsesOneUiToolbarAndAppPickerView() {
        val controller = Robolectric.buildActivity(WidgetExclusionPickerActivity::class.java).setup()
        val activity = controller.get()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val toolbarLayout = activity.findViewById<ToolbarLayout>(R.id.toolbar_layout)
        assertNotNull(toolbarLayout)
        assertTrue(toolbarLayout.showNavigationButtonAsBack)
        assertFalse(toolbarLayout.isExpandable)
        assertFalse(toolbarLayout.isExpanded)
        assertEquals(
            activity.getString(R.string.home_widget_unblur_title),
            toolbarLayout.collapsedTitle?.toString(),
        )
        assertNull(toolbarLayout.collapsedSubtitle)
        assertNull(toolbarLayout.expandedSubtitle)
        assertNotNull(activity.findViewById<RoundedFrameLayout>(R.id.picker_content_container))
        val appPickerView = activity.findViewById<AppPickerView>(R.id.app_picker_view)
        assertNotNull(appPickerView)
        assertFalse(appPickerView.seslIsIndexTipEnabled())

        val info = WidgetExclusionPickerActivity.createWidgetAppLabelInfo("com.example.widget", "Sample Widget")
        assertEquals("com.example.widget", info.packageName)
        assertEquals("Sample Widget", info.label)
        assertEquals("", info.activityName)
    }

    @Test
    fun widgetExclusionPickerSectionIndexContainsOnlyPresentAppInitials() {
        val sectionData = WidgetExclusionPickerActivity.buildSectionIndex(
            listOf(
                null, // "All apps" row
                "1.1.1.1",
                "Ảnh",
                "Bộ sưu tập",
                "Chrome",
                "Đồng hồ",
                "\u200EZalo",
            ),
        )
        assertEquals(
            listOf("#", "A", "B", "C", "Đ", "Z"),
            sectionData.sections.toList(),
        )
        assertEquals(0, sectionData.sectionToPosition[0])
        assertEquals(2, sectionData.sectionToPosition[1])
        assertEquals(0, sectionData.positionToSection[0])
        assertEquals(0, sectionData.positionToSection[1])
        assertEquals(4, sectionData.positionToSection[5])
        assertEquals(5, sectionData.positionToSection[6])

        val emptyData = WidgetExclusionPickerActivity.buildSectionIndex(listOf(null))
        assertEquals(0, emptyData.sections.size)
    }
}
