package com.example.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SwitchPreferenceCompat
import com.example.R
import dev.oneuiproject.oneui.preference.LayoutPreference
import kotlinx.coroutines.launch

class HomeScreenPrefsFragment : PreferenceFragmentCompat() {

    private val viewModel: MainViewModel by activityViewModels {
        MainViewModel.factory(requireContext().applicationContext)
    }

    private var isBindingState = false
    private var latestState: MainUiState? = null

    private lateinit var statusPref: LayoutPreference
    private lateinit var homeDockBlurSwitch: SwitchPreferenceCompat
    private lateinit var homeDockOpacitySlider: OpacitySliderPreference
    private lateinit var homeWidgetBlurSwitch: SwitchPreferenceCompat
    private lateinit var homeWidgetOpacitySlider: OpacitySliderPreference
    private lateinit var homeWidgetUnblurPref: Preference
    private lateinit var homeSearchPillSwitch: SwitchPreferenceCompat
    private lateinit var homeSearchPillOpacitySlider: OpacitySliderPreference
    private lateinit var homeWidgetLabelsSwitch: SwitchPreferenceCompat
    private lateinit var homeIconStyleSpinner: StyleSpinnerPreference
    private lateinit var homeFolderBlurSwitch: SwitchPreferenceCompat
    private lateinit var homeFolderOpacitySlider: OpacitySliderPreference
    private lateinit var homeRecentsStackSwitch: SwitchPreferenceCompat

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.home_screen_preferences, rootKey)
        disablePersistence(preferenceScreen)

        statusPref = findPreference("module_status")!!
        homeDockBlurSwitch = findPreference("home_dock_blur_enabled")!!
        homeDockOpacitySlider = findPreference("home_dock_blur_opacity")!!
        homeWidgetBlurSwitch = findPreference("home_widget_blur_enabled")!!
        homeWidgetOpacitySlider = findPreference("home_widget_blur_opacity")!!
        homeWidgetUnblurPref = findPreference("home_widget_unblur")!!
        homeSearchPillSwitch = findPreference("home_search_pill_enabled")!!
        homeSearchPillOpacitySlider = findPreference("home_search_pill_opacity")!!
        homeWidgetLabelsSwitch = findPreference("home_widget_labels_enabled")!!
        homeIconStyleSpinner = findPreference("home_dark_icons_enabled")!!
        homeFolderBlurSwitch = findPreference("home_folder_blur_enabled")!!
        homeFolderOpacitySlider = findPreference("home_folder_blur_opacity")!!
        homeRecentsStackSwitch = findPreference("home_recents_stack_enabled")!!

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
        homeDockBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleHomeDockBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(homeDockOpacitySlider) { viewModel.onHomeDockOpacityChange(it) }

        homeWidgetBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleHomeWidgetBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(homeWidgetOpacitySlider) { viewModel.onHomeWidgetOpacityChange(it) }

        homeWidgetUnblurPref.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), WidgetExclusionPickerActivity::class.java))
            true
        }

        homeSearchPillSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleHomeSearchPill(newValue as Boolean)
            true
        }
        bindOpacitySlider(homeSearchPillOpacitySlider) { viewModel.onHomeSearchPillOpacityChange(it) }

        homeWidgetLabelsSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleHomeWidgetLabels(newValue as Boolean)
            true
        }

        homeIconStyleSpinner.setOptions(
            entriesResId = R.array.home_icon_style_entries,
            valuesResId = R.array.home_icon_style_values,
        ) { value ->
            if (!isBindingState) viewModel.onToggleHomeDarkIcons(value == "1")
        }

        homeFolderBlurSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleHomeFolderBlur(newValue as Boolean)
            true
        }
        bindOpacitySlider(homeFolderOpacitySlider) { viewModel.onHomeFolderOpacityChange(it) }

        homeRecentsStackSwitch.setOnPreferenceChangeListener { _, newValue ->
            if (!isBindingState) viewModel.onToggleHomeRecentsStack(newValue as Boolean)
            true
        }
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

            homeDockBlurSwitch.isEnabled = active
            homeDockBlurSwitch.isChecked = cfg.homeDockBlurEnabled
            homeDockOpacitySlider.isEnabled = active && cfg.homeDockBlurEnabled
            homeDockOpacitySlider.setSliderValue(cfg.homeDockOpacityPercent)

            homeWidgetBlurSwitch.isEnabled = active
            homeWidgetBlurSwitch.isChecked = cfg.homeWidgetBlurEnabled
            homeWidgetOpacitySlider.isEnabled = active && cfg.homeWidgetBlurEnabled
            homeWidgetOpacitySlider.setSliderValue(cfg.homeWidgetOpacityPercent)

            val excludedCount = cfg.homeWidgetUnblurPackages.size
            homeWidgetUnblurPref.isEnabled = active
            homeWidgetUnblurPref.summary = if (excludedCount == 0) {
                getString(R.string.home_widget_unblur_none)
            } else {
                getString(R.string.home_widget_unblur_count, excludedCount)
            }

            homeSearchPillSwitch.isEnabled = active
            homeSearchPillSwitch.isChecked = cfg.homeSearchPillEnabled
            homeSearchPillOpacitySlider.isEnabled = active && cfg.homeSearchPillEnabled
            homeSearchPillOpacitySlider.setSliderValue(cfg.homeSearchPillOpacityPercent)

            homeWidgetLabelsSwitch.isEnabled = active
            homeWidgetLabelsSwitch.isChecked = cfg.homeWidgetLabelsEnabled

            homeIconStyleSpinner.isEnabled = active
            homeIconStyleSpinner.setSelectedValue(if (cfg.homeDarkIconsEnabled) "1" else "0")

            homeFolderBlurSwitch.isEnabled = active
            homeFolderBlurSwitch.isChecked = cfg.homeFolderBlurEnabled
            homeFolderOpacitySlider.isEnabled = active && cfg.homeFolderBlurEnabled
            homeFolderOpacitySlider.setSliderValue(cfg.homeFolderOpacityPercent)

            homeRecentsStackSwitch.isEnabled = active
            homeRecentsStackSwitch.isChecked = cfg.homeRecentsStackEnabled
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
