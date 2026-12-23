package com.example.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.example.BuildConfig
import com.example.R
import com.example.data.AppUpdateChecker
import com.example.data.UpdateCheckResult
import dev.oneuiproject.oneui.layout.AppInfoLayout
import dev.oneuiproject.oneui.widget.Toast
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class ClassicAboutActivity : AppCompatActivity() {

    private lateinit var appInfoLayout: AppInfoLayout
    private var updateJob: Job? = null
    private var latestReleaseUrl: String = AppUpdateChecker.RELEASES_PAGE_URL

    override fun onCreate(savedInstanceState: Bundle?) {
        DarkModeUtils.applySavedNightMode(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_classic_about)

        appInfoLayout = findViewById(R.id.appInfoLayout)
        appInfoLayout.setMainButtonClickListener(
            object : AppInfoLayout.OnClickListener {
                override fun onUpdateClicked(v: View) {
                    openUrl(latestReleaseUrl)
                }

                override fun onRetryClicked(v: View) {
                    startUpdateCheck()
                }
            },
        )

        startUpdateCheck()
    }

    private fun startUpdateCheck() {
        updateJob?.cancel()
        appInfoLayout.updateStatus = AppInfoLayout.Status.Loading
        updateJob = lifecycleScope.launch {
            if (!AppUpdateChecker.isNetworkAvailable(this@ClassicAboutActivity)) {
                appInfoLayout.updateStatus = AppInfoLayout.Status.NoConnection
                return@launch
            }
            when (val result = AppUpdateChecker.checkForUpdates(BuildConfig.VERSION_NAME)) {
                is UpdateCheckResult.UpdateAvailable -> {
                    latestReleaseUrl = result.releaseUrl
                    appInfoLayout.updateStatus = AppInfoLayout.Status.UpdateAvailable
                }
                is UpdateCheckResult.UpToDate -> {
                    appInfoLayout.updateStatus = AppInfoLayout.Status.NoUpdate
                }
                UpdateCheckResult.NoConnection -> {
                    appInfoLayout.updateStatus = AppInfoLayout.Status.NoConnection
                }
            }
        }
    }

    fun openGitHubPage(v: View) {
        openUrl(AppUpdateChecker.REPO_URL)
    }

    private fun openUrl(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_browser_toast), Toast.LENGTH_SHORT).show()
        }
    }
}
