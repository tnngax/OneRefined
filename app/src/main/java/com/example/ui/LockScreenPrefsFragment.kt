package com.example.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.example.R
import dev.oneuiproject.oneui.preference.LayoutPreference
import kotlinx.coroutines.launch

class LockScreenPrefsFragment : PreferenceFragmentCompat() {

    private val viewModel: MainViewModel by activityViewModels {
        MainViewModel.factory(requireContext().applicationContext)
    }

    private var isBindingState = false
    private var latestState: MainUiState? = null

    private lateinit var statusPref: LayoutPreference
    private lateinit var clockBlurSwitch: SwitchPreferenceCompat
    private lateinit var clockOpacitySlider: OpacitySliderPreference
    private lateinit var clockStyleSpinner: StyleSpinnerPreference
    private lateinit var clockPosSwitch: SwitchActionPreference
    private lateinit var widgetBlurSwitch: SwitchPreferenceCompat
    private lateinit var widgetOpacitySlider: OpacitySliderPreference
    private lateinit var musicBlurSwitch: SwitchPreferenceCompat
    private lateinit var musicOpacitySlider: OpacitySliderPreference
    private lateinit var notificationBlurSwitch: SwitchPreferenceCompat
    private lateinit var notificationOpacitySlider: OpacitySliderPreference
    private lateinit var lockNotifStackSwitch: SwitchPreferenceCompat
    private lateinit var shortcutBlurSwitch: SwitchPreferenceCompat
    private lateinit var shortcutOpacitySlider: OpacitySliderPreference

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.lock_screen_preferences, rootKey)
        disablePersistence(preferenceScreen)

        statusPref = findPreference("module_status")!!
        clockBlurSwitch = findPreference("clock_blur_enabled")!!
        clockOpacitySlider = findPreference("clock_blur_opacity")!!
        clockStyleSpinner = findPreference("clock_date_on_top")!!
        clockPosSwitch = findPreference("clock_pos_enabled")!!
        widgetBlurSwitch = findPreference("widget_blur_enabled")!!
        widgetOpacitySlider = findPreference("widget_blur_opacity")!!
        musicBlurSwitch = findPreference("music_blur_enabled")!!
        musicOpacitySlider = findPreference("music_blur_opacity")!!
        notificationBlurSwitch = findPreference("notification_blur_enabled")!!
        notificationOpacitySlider = findPreference("notification_blur_opacity")!!
        lockNotifStackSwitch = findPreference("lock_notif_stack_enabled")!!
        shortcutBlurSwitch = findPreference("shortcut_blur_enabled")!!
        shortcutOpacitySlider = findPreference("shortcut_blur_opacity")!!

        wireListeners()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { state ->
                    latestState = state
                    bindState(state)
                }
            }
        }
    }

    private fun wireListeners() {
        clockBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleClockBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(clockOpacitySlider) { viewModel.onOpacityChange(it) }

        clockStyleSpinner.setOptions(
            entriesResId = R.array.clock_layout_entries,
            valuesResId = R.array.clock_layout_values,
        ) { value ->
            if (!isBindingState) viewModel.onClockDateOnTopChange(value == "1")
        }

        clockPosSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleClockPosEnabled(newValue as Boolean)
            true
        }
        clockPosSwitch.onActionClickListener = {
            viewModel.onOpenClockPositionEditor()
        }

        widgetBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleWidgetBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(widgetOpacitySlider) { viewModel.onWidgetOpacityChange(it) }

        musicBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleMusicBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(musicOpacitySlider) { viewModel.onMusicOpacityChange(it) }

        notificationBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleNotificationBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(notificationOpacitySlider) { viewModel.onNotificationOpacityChange(it) }

        lockNotifStackSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleLockNotifStack(newValue as Boolean)
            true
        }

        shortcutBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleShortcutBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(shortcutOpacitySlider) { viewModel.onShortcutOpacityChange(it) }
    }

    private fun bindOpacitySlider(
        slider: OpacitySliderPreference,
        onOpacityChanged: (Float) -> Unit,
    ) {
        slider.setListeners(
            onChanged = { progress ->
                if (!isBindingState) {
                    onOpacityChanged((progress / 100f).coerceIn(0f, 1f))
                }
            },
            onFinished = {
                if (!isBindingState) {
                    viewModel.onOpacityChangeFinished()
                }
            },
        )
    }

    private fun bindState(state: MainUiState) {
        isBindingState = true
        try {
            val active = state.moduleStatus == ModuleStatus.Active
            val cfg = state.config

            statusPref.findViewById<View>(R.id.module_status_card)?.let { card ->
                ModuleStatusCardBinder.bind(card, state, viewModel::recheckModuleStatus)
            }

            clockBlurSwitch.isEnabled = active
            clockBlurSwitch.isChecked = cfg.clockBlurEnabled
            clockOpacitySlider.isEnabled = active && cfg.clockBlurEnabled
            clockOpacitySlider.setSliderValue(cfg.clockOpacityPercent)
            clockStyleSpinner.isEnabled = active
            clockStyleSpinner.setSelectedValue(if (cfg.clockDateOnTop) "1" else "0")

            clockPosSwitch.isEnabled = active
            clockPosSwitch.isChecked = cfg.clockPosEnabled

            widgetBlurSwitch.isEnabled = active
            widgetBlurSwitch.isChecked = cfg.widgetBlurEnabled
            widgetOpacitySlider.isEnabled = active && cfg.widgetBlurEnabled
            widgetOpacitySlider.setSliderValue(cfg.widgetOpacityPercent)

            musicBlurSwitch.isEnabled = active
            musicBlurSwitch.isChecked = cfg.musicBlurEnabled
            musicOpacitySlider.isEnabled = active && cfg.musicBlurEnabled
            musicOpacitySlider.setSliderValue(cfg.musicOpacityPercent)

            notificationBlurSwitch.isEnabled = active
            notificationBlurSwitch.isChecked = cfg.notificationBlurEnabled
            notificationOpacitySlider.isEnabled = active && cfg.notificationBlurEnabled
            notificationOpacitySlider.setSliderValue(cfg.notificationOpacityPercent)

            lockNotifStackSwitch.isEnabled = active
            lockNotifStackSwitch.isChecked = cfg.lockNotifStackEnabled

            shortcutBlurSwitch.isEnabled = active
            shortcutBlurSwitch.isChecked = cfg.shortcutBlurEnabled
            shortcutOpacitySlider.isEnabled = active && cfg.shortcutBlurEnabled
            shortcutOpacitySlider.setSliderValue(cfg.shortcutOpacityPercent)
        } finally {
            isBindingState = false
        }
    }

    override fun onResume() {
        super.onResume()
        latestState?.let { bindState(it) }
    }

    private fun disablePersistence(group: PreferenceGroup) {
        for (i in 0 until group.preferenceCount) {
            val pref = group.getPreference(i)
            pref.isPersistent = false
            pref.isIconSpaceReserved = false
            if (pref is PreferenceGroup) {
                disablePersistence(pref)
            }
        }
    }
}
