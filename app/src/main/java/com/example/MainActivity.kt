package com.example

import android.content.Intent
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.PopupWindow
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.menu.SeslMenuItem
import androidx.core.content.ContextCompat
import androidx.core.view.MenuItemCompat
import androidx.core.view.MenuProvider
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.data.AppUpdateChecker
import com.example.data.PendingChanges
import com.example.databinding.ActivityMainBinding
import com.example.ui.AppSettingsActivity
import com.example.ui.ApplyChangesResult
import com.example.ui.ClockPosMessage
import com.example.ui.DarkModeUtils
import com.example.ui.HomeScreenPrefsFragment
import com.example.ui.LockScreenPrefsFragment
import com.example.ui.MainUiState
import com.example.ui.MainViewModel
import com.example.ui.ModuleStatus
import com.google.android.material.tabs.TabLayout
import dev.oneuiproject.oneui.layout.Badge
import dev.oneuiproject.oneui.utils.ActivityUtils
import dev.oneuiproject.oneui.widget.Toast
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val viewModel: MainViewModel by viewModels {
        MainViewModel.factory(applicationContext)
    }

    private var selectedTabIndex: Int = TAB_LOCK_SCREEN
    private var restartPopup: PopupWindow? = null
    private var isRestartEnabled: Boolean = false
    private var hasAppUpdate: Boolean = false
    private var latestPendingChanges: PendingChanges = PendingChanges()

    override fun onCreate(savedInstanceState: Bundle?) {
        DarkModeUtils.applySavedNightMode(this)
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        selectedTabIndex = savedInstanceState?.getInt(KEY_SELECTED_TAB, TAB_LOCK_SCREEN)
            ?: TAB_LOCK_SCREEN

        setupToolbarMenu()
        setupBottomNavigation()

        if (savedInstanceState == null) {
            showTabFragment(selectedTabIndex)
        } else {
            binding.bottomNavigation.getTabAt(selectedTabIndex)?.select()
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    renderMainChrome(state)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshModuleStatus()
        viewModel.checkForAppUpdates(AppUpdateChecker.isNetworkAvailable(this))
    }

    override fun onPause() {
        viewModel.flushPendingSave()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SELECTED_TAB, selectedTabIndex)
    }

    override fun onDestroy() {
        restartPopup?.dismiss()
        restartPopup = null
        super.onDestroy()
    }

    private fun setupToolbarMenu() {
        addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menuInflater.inflate(R.menu.menu_main_toolbar, menu)
                    applyRestartMenuState(menu)
                    applyAppSettingsMenuState(menu)
                }

                override fun onPrepareMenu(menu: Menu) {
                    applyRestartMenuState(menu)
                    applyAppSettingsMenuState(menu)
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.action_restart -> {
                            if (isRestartEnabled) {
                                showRestartMenuPopup()
                            }
                            true
                        }
                        R.id.action_app_settings -> {
                            openAppSettings()
                            true
                        }
                        else -> false
                    }
                }
            },
            this,
            Lifecycle.State.RESUMED,
        )
    }

    private fun applyRestartMenuState(menu: Menu?) {
        val item = menu?.findItem(R.id.action_restart) ?: return
        item.isVisible = true
        item.isEnabled = isRestartEnabled
        val hasNewContent = latestPendingChanges.totalCount > 0
        (item as? SeslMenuItem)?.badgeText = if (hasNewContent) {
            Badge.DOT.toBadgeText()
        } else {
            Badge.NONE.toBadgeText()
        }
        MenuItemCompat.setContentDescription(
            item,
            if (hasNewContent) {
                getString(R.string.toolbar_restart_cd) + ", " +
                    getString(androidx.appcompat.R.string.sesl_action_menu_overflow_badge_description)
            } else {
                getString(R.string.toolbar_restart_cd)
            },
        )
    }

    internal fun applyAppSettingsMenuState(menu: Menu?, updateAvailable: Boolean = hasAppUpdate) {
        val item = menu?.findItem(R.id.action_app_settings) ?: return
        (item as? SeslMenuItem)?.badgeText = if (updateAvailable) {
            Badge.DOT.toBadgeText()
        } else {
            Badge.NONE.toBadgeText()
        }
        val baseLabel = getString(R.string.toolbar_settings_cd)
        MenuItemCompat.setContentDescription(
            item,
            if (updateAvailable) {
                "$baseLabel, ${getString(androidx.appcompat.R.string.sesl_action_menu_overflow_badge_description)}"
            } else {
                baseLabel
            },
        )
    }

    private fun showRestartMenuPopup() {
        if (!isRestartEnabled) return
        val anchor = findViewById<View>(R.id.action_restart) ?: binding.toolbarLayout.toolbar
        restartPopup?.dismiss()

        val contentView = layoutInflater.inflate(R.layout.popup_restart_menu, null)
        bindRestartPopupContent(
            contentView = contentView,
            pendingChanges = latestPendingChanges,
            onRestartLauncher = {
                restartPopup?.dismiss()
                viewModel.restartLauncher()
            },
            onRestartSystemUi = {
                restartPopup?.dismiss()
                viewModel.restartSystemUi()
            },
        )
        val popup = PopupWindow(
            contentView,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            elevation = resources.getDimension(androidx.appcompat.R.dimen.sesl_menu_popup_elevation)
            setBackgroundDrawable(resolvePopupMenuBackground())
            animationStyle = androidx.appcompat.R.style.Animation_AppCompat_DropDownUp
        }

        restartPopup = popup
        contentView.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val xOffset = anchor.width - contentView.measuredWidth
        popup.showAsDropDown(anchor, xOffset, 0)
    }

    internal fun bindRestartPopupContent(
        contentView: View,
        pendingChanges: PendingChanges,
        onRestartLauncher: () -> Unit,
        onRestartSystemUi: () -> Unit,
    ) {
        val newContentCd = getString(androidx.appcompat.R.string.sesl_action_menu_overflow_badge_description)

        val launcherRow = contentView.findViewById<View>(R.id.popup_restart_launcher)
        val launcherBadge = contentView.findViewById<View>(R.id.popup_restart_launcher_badge)
        launcherBadge.isVisible = pendingChanges.needsHomeForceStop
        launcherRow.contentDescription = if (pendingChanges.needsHomeForceStop) {
            "${getString(R.string.action_restart_launcher)}, $newContentCd"
        } else {
            getString(R.string.action_restart_launcher)
        }
        launcherRow.setOnClickListener { onRestartLauncher() }

        val systemUiRow = contentView.findViewById<View>(R.id.popup_restart_systemui)
        val systemUiBadge = contentView.findViewById<View>(R.id.popup_restart_systemui_badge)
        systemUiBadge.isVisible = pendingChanges.needsSystemUiRestart
        systemUiRow.contentDescription = if (pendingChanges.needsSystemUiRestart) {
            "${getString(R.string.action_restart_systemui)}, $newContentCd"
        } else {
            getString(R.string.action_restart_systemui)
        }
        systemUiRow.setOnClickListener { onRestartSystemUi() }
    }

    private fun resolvePopupMenuBackground(): Drawable? {
        val tv = TypedValue()
        if (theme.resolveAttribute(androidx.appcompat.R.attr.popupMenuStyle, tv, true)) {
            val ta = obtainStyledAttributes(tv.data, intArrayOf(android.R.attr.popupBackground))
            try {
                ta.getDrawable(0)?.let { return it }
            } finally {
                ta.recycle()
            }
        }
        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val fallbackRes = if (isNight) {
            androidx.appcompat.R.drawable.sesl_menu_popup_background_dark
        } else {
            androidx.appcompat.R.drawable.sesl_menu_popup_background
        }
        return ContextCompat.getDrawable(this, fallbackRes)
    }

    private fun setupBottomNavigation() {
        val tabLayout = binding.bottomNavigation
        tabLayout.removeAllTabs()
        tabLayout.addTab(
            tabLayout.newTab().setText(R.string.tab_lock_screen),
            selectedTabIndex == TAB_LOCK_SCREEN,
        )
        tabLayout.addTab(
            tabLayout.newTab().setText(R.string.tab_home_screen),
            selectedTabIndex == TAB_HOME_SCREEN,
        )
        tabLayout.addOnTabSelectedListener(
            object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab) {
                    val position = tab.position
                    if (position != selectedTabIndex) {
                        selectedTabIndex = position
                        showTabFragment(position)
                    }
                }

                override fun onTabUnselected(tab: TabLayout.Tab) = Unit

                override fun onTabReselected(tab: TabLayout.Tab) = Unit
            },
        )
    }

    private fun showTabFragment(tabIndex: Int) {
        val tag = when (tabIndex) {
            TAB_HOME_SCREEN -> TAG_HOME_SCREEN
            else -> TAG_LOCK_SCREEN
        }
        val existing = supportFragmentManager.findFragmentByTag(tag)
        val fragment: Fragment = existing ?: when (tabIndex) {
            TAB_HOME_SCREEN -> HomeScreenPrefsFragment()
            else -> LockScreenPrefsFragment()
        }
        supportFragmentManager
            .beginTransaction()
            .replace(binding.fragmentContainer.id, fragment, tag)
            .commit()
    }

    private fun openAppSettings() {
        val intent = Intent(this, AppSettingsActivity::class.java)
        runCatching {
            ActivityUtils.startPopOverActivity(
                this,
                intent,
                null,
                ActivityUtils.POP_OVER_POSITION_TOP or ActivityUtils.POP_OVER_POSITION_CENTER_HORIZONTAL,
            )
        }.onFailure {
            startActivity(intent)
        }
    }

    private fun renderMainChrome(state: MainUiState) {
        val restartAllowed = state.moduleStatus == ModuleStatus.Active
        val prevHasBadge = latestPendingChanges.totalCount > 0
        val newPending = state.pendingChanges
        val nextHasBadge = newPending.totalCount > 0
        latestPendingChanges = newPending

        val prevHasUpdate = hasAppUpdate
        val nextHasUpdate = state.hasAppUpdate
        hasAppUpdate = nextHasUpdate

        if (isRestartEnabled != restartAllowed ||
            prevHasBadge != nextHasBadge ||
            prevHasUpdate != nextHasUpdate
        ) {
            isRestartEnabled = restartAllowed
            if (!restartAllowed) {
                restartPopup?.dismiss()
            }
            applyRestartMenuState(binding.toolbarLayout.toolbar.menu)
            applyAppSettingsMenuState(binding.toolbarLayout.toolbar.menu)
            invalidateOptionsMenu()
        }

        val pendingStatus = state.pendingStatusMessage
        if (pendingStatus != null && pendingStatus != ModuleStatus.Checking) {
            viewModel.consumeStatusMessage()
            val msgRes = when (pendingStatus) {
                ModuleStatus.Active -> R.string.status_recheck_active_toast
                ModuleStatus.NeedsRoot -> R.string.status_recheck_needs_root_toast
                ModuleStatus.NeedsXposed -> R.string.status_recheck_needs_xposed_toast
                ModuleStatus.Inactive, ModuleStatus.Checking -> null
            }
            if (msgRes != null) {
                Toast.makeText(this, getString(msgRes), Toast.LENGTH_SHORT).show()
            }
        }

        val pendingApply = state.pendingApplyResult
        if (pendingApply != null) {
            viewModel.consumeApplyResult()
        }

        val pendingClockPos = state.pendingClockPosMessage
        if (pendingClockPos != null) {
            viewModel.consumeClockPosMessage()
        }
    }

    companion object {
        private const val KEY_SELECTED_TAB = "selected_tab_index"
        private const val TAB_LOCK_SCREEN = 0
        private const val TAB_HOME_SCREEN = 1
        private const val TAG_LOCK_SCREEN = "lock_screen_prefs"
        private const val TAG_HOME_SCREEN = "home_screen_prefs"
    }
}
