package com.example

import android.app.Application
import com.example.ui.DarkModeUtils

class OneRefinedApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DarkModeUtils.applySavedNightMode(this)
    }
}
