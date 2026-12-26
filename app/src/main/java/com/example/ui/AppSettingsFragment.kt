package com.example.ui

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import com.example.R
import com.example.data.AppUpdateChecker
import com.example.data.UpdateCheckResult
import dev.oneuiproject.oneui.preference.HorizontalRadioPreference
import kotlinx.coroutines.launch

class AppSettingsFragment :
    PreferenceFragmentCompat(),
    Preference.OnPreferenceClickListener,
    Preference.OnPreferenceChangeListener {

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.app_settings_preferences, rootKey)
        disablePersistence()
        initPreferences()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppUpdateChecker.latestResult.collect { result ->
                    applyAboutUpdateBadge(result is UpdateCheckResult.UpdateAvailable)
                }
            }
        }
    }

    private fun disablePersistence() {
        findPreference<Preference>("dark_mode")?.isPersistent = false
        findPreference<Preference>("dark_mode_auto")?.isPersistent = false
        findPreference<Preference>("about")?.isPersistent = false
    }

    private fun initPreferences() {
        val context = requireContext()
        val darkMode = DarkModeUtils.getDarkMode(context)
        val isLight = isCurrentlyLightMode()

        val darkModePref = findPreference<HorizontalRadioPreference>("dark_mode")!!
        darkModePref.onPreferenceChangeListener = this
        darkModePref.setDividerEnabled(false)
        darkModePref.setTouchEffectEnabled(false)
        darkModePref.isEnabled = darkMode != DarkModeUtils.DARK_MODE_AUTO
        darkModePref.value = if (isLight) "0" else "1"

        val autoDarkModePref = findPreference<SwitchPreferenceCompat>("dark_mode_auto")!!
        autoDarkModePref.onPreferenceChangeListener = this
        autoDarkModePref.isChecked = darkMode == DarkModeUtils.DARK_MODE_AUTO

        findPreference<Preference>("about")?.onPreferenceClickListener = this
        applyAboutUpdateBadge(AppUpdateChecker.hasUpdateAvailable)
    }

    private fun applyAboutUpdateBadge(hasUpdate: Boolean) {
        val aboutPref = findPreference<Preference>("about") ?: return
        aboutPref.setDotVisibility(hasUpdate)
        aboutPref.setDotContentDescription(
            if (hasUpdate) {
                getString(androidx.appcompat.R.string.sesl_action_menu_overflow_badge_description)
            } else {
                null
            },
        )
    }

    override fun onPreferenceClick(preference: Preference): Boolean {
        return when (preference.key) {
            "about" -> {
                startActivity(Intent(requireActivity(), ClassicAboutActivity::class.java))
                true
            }
            else -> false
        }
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any): Boolean {
        val activity = requireActivity() as AppCompatActivity
        val darkModePref = findPreference<HorizontalRadioPreference>("dark_mode")!!
        when (preference.key) {
            "dark_mode" -> {
                val targetMode = if (newValue == "0") {
                    DarkModeUtils.DARK_MODE_DISABLED
                } else {
                    DarkModeUtils.DARK_MODE_ENABLED
                }
                if (DarkModeUtils.getDarkMode(activity) != targetMode) {
                    DarkModeUtils.setDarkMode(activity, targetMode)
                }
                return true
            }
            "dark_mode_auto" -> {
                val useSystemDefault = newValue as Boolean
                if (useSystemDefault) {
                    darkModePref.isEnabled = false
                    DarkModeUtils.setDarkMode(activity, DarkModeUtils.DARK_MODE_AUTO)
                } else {
                    darkModePref.isEnabled = true
                    val manualMode = if (isCurrentlyLightMode()) {
                        DarkModeUtils.DARK_MODE_DISABLED
                    } else {
                        DarkModeUtils.DARK_MODE_ENABLED
                    }
                    darkModePref.value = if (manualMode == DarkModeUtils.DARK_MODE_DISABLED) "0" else "1"
                    DarkModeUtils.setDarkMode(activity, manualMode)
                }
                return true
            }
        }
        return false
    }

    private fun isCurrentlyLightMode(): Boolean {
        val nightMask = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightMask != Configuration.UI_MODE_NIGHT_YES
    }
}
