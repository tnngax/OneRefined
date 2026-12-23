package com.example.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.example.R
import com.example.databinding.ActivityAppSettingsBinding

class AppSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAppSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        DarkModeUtils.applySavedNightMode(this)
        super.onCreate(savedInstanceState)
        binding = ActivityAppSettingsBinding.inflate(layoutInflater).apply {
            setContentView(root)
            toolbarLayout.setTitle(getString(R.string.app_settings_title))
            toolbarLayout.showNavigationButtonAsBack = true
        }
        if (savedInstanceState == null) {
            supportFragmentManager
                .beginTransaction()
                .replace(binding.fragContainer.id, AppSettingsFragment())
                .commitNow()
        }
    }
}
