package com.example.ui

import android.content.res.ColorStateList
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.example.R
import com.example.data.EnvironmentInfo
import dev.oneuiproject.oneui.R as OneUiIconsR

internal object ModuleStatusCardBinder {
    fun bind(
        root: View,
        state: MainUiState,
        onRecheck: () -> Unit,
    ) {
        val context = root.context
        val statusIconBg = root.findViewById<View>(R.id.status_icon_bg) ?: return
        val statusIcon = root.findViewById<ImageView>(R.id.status_icon) ?: return
        val statusProgress = root.findViewById<SeslProgressBar>(R.id.status_progress) ?: return
        val titleView = root.findViewById<TextView>(R.id.module_status_title) ?: return
        val bodyView = root.findViewById<TextView>(R.id.module_status_body) ?: return
        val recheckButton = root.findViewById<View>(R.id.recheck_status_button) ?: return
        val recheckProgress = root.findViewById<SeslProgressBar>(R.id.recheck_status_progress) ?: return
        val recheckLabel = root.findViewById<TextView>(R.id.recheck_status_label) ?: return

        val status = state.moduleStatus
        val (accentRes, bgRes, iconRes) = when (status) {
            ModuleStatus.Checking -> Triple(
                R.color.status_active_color,
                R.color.status_active_bg,
                OneUiIconsR.drawable.ic_oui_selected,
            )
            ModuleStatus.Active -> Triple(
                R.color.status_active_color,
                R.color.status_active_bg,
                OneUiIconsR.drawable.ic_oui_selected,
            )
            ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> Triple(
                R.color.status_warning_color,
                R.color.status_warning_bg,
                OneUiIconsR.drawable.ic_oui_error,
            )
            ModuleStatus.Inactive -> Triple(
                R.color.status_error_color,
                R.color.status_error_bg,
                OneUiIconsR.drawable.ic_oui_error,
            )
        }

        val accentColor = ContextCompat.getColor(context, accentRes)
        val bgColor = ContextCompat.getColor(context, bgRes)

        if (status == ModuleStatus.Checking) {
            statusIconBg.isVisible = false
            statusProgress.isVisible = true
            statusIcon.isVisible = false
        } else {
            statusIconBg.isVisible = true
            statusIconBg.backgroundTintList = ColorStateList.valueOf(bgColor)
            statusProgress.isVisible = false
            statusIcon.isVisible = true
            statusIcon.setImageResource(iconRes)
            statusIcon.imageTintList = ColorStateList.valueOf(accentColor)
        }

        titleView.text = when (status) {
            ModuleStatus.Checking -> context.getString(R.string.status_checking_title)
            ModuleStatus.Active -> context.getString(R.string.status_active_title)
            ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> context.getString(R.string.status_needs_setup_title)
            ModuleStatus.Inactive -> context.getString(R.string.status_inactive_title)
        }

        val bodyText = resolveStatusBody(root, status, state.envInfo)
        bodyView.isVisible = !bodyText.isNullOrBlank()
        bodyView.text = bodyText.orEmpty()

        val showRecheck = status == ModuleStatus.NeedsRoot ||
            status == ModuleStatus.NeedsXposed ||
            status == ModuleStatus.Inactive
        val isRechecking = showRecheck && state.isProbingEnv
        recheckButton.isVisible = showRecheck
        recheckButton.isEnabled = !isRechecking
        recheckButton.isClickable = !isRechecking
        recheckProgress.isVisible = isRechecking
        val buttonText = context.getString(
            if (isRechecking) R.string.status_checking_title else R.string.status_recheck_button,
        )
        recheckLabel.text = buttonText
        recheckButton.contentDescription = buttonText
        recheckButton.setOnClickListener {
            if (!isRechecking) onRecheck()
        }
    }

    private fun resolveStatusBody(
        root: View,
        status: ModuleStatus,
        envInfo: EnvironmentInfo?,
    ): String? {
        val context = root.context
        return when (status) {
            ModuleStatus.Checking -> null
            ModuleStatus.NeedsRoot -> {
                val prompt = context.getString(R.string.status_needs_root_body)
                val xposedText = envInfo?.xposed?.format()
                if (xposedText != null) {
                    context.getString(R.string.status_active_env_format, xposedText, prompt)
                } else {
                    prompt
                }
            }
            ModuleStatus.NeedsXposed -> {
                val prompt = context.getString(R.string.status_needs_xposed_body)
                val rootText = envInfo?.root?.format()
                if (rootText != null) {
                    context.getString(R.string.status_active_env_format, rootText, prompt)
                } else {
                    prompt
                }
            }
            ModuleStatus.Inactive -> context.getString(R.string.status_inactive_body)
            ModuleStatus.Active -> {
                val rootText = envInfo?.root?.format()
                val xposedText = envInfo?.xposed?.format()
                when {
                    rootText != null && xposedText != null ->
                        context.getString(R.string.status_active_env_format, rootText, xposedText)
                    rootText != null ->
                        context.getString(
                            R.string.status_active_env_format,
                            rootText,
                            context.getString(R.string.status_xposed_unknown),
                        )
                    xposedText != null ->
                        context.getString(
                            R.string.status_active_env_format,
                            context.getString(R.string.status_root_unknown),
                            xposedText,
                        )
                    else -> context.getString(R.string.status_active_unknown)
                }
            }
        }
    }
}
