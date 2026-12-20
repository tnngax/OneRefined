package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.BlurConfig

@Composable
internal fun ActiveHooksSection(
    config: BlurConfig,
    enabled: Boolean,
    onToggleClockBlur: (Boolean) -> Unit,
    onClockOpacityChange: (Float) -> Unit,
    onClockDateOnTopChange: (Boolean) -> Unit,
    onToggleWidgetBlur: (Boolean) -> Unit,
    onWidgetOpacityChange: (Float) -> Unit,
    onToggleMusicBlur: (Boolean) -> Unit,
    onMusicOpacityChange: (Float) -> Unit,
    onToggleNotificationBlur: (Boolean) -> Unit,
    onNotificationOpacityChange: (Float) -> Unit,
    onToggleLockNotifStack: (Boolean) -> Unit,
    onToggleShortcutBlur: (Boolean) -> Unit,
    onShortcutOpacityChange: (Float) -> Unit,
    onOpacityChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sectionAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.42f,
        label = "settings_section_alpha",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .alpha(sectionAlpha),
    ) {
        Text(
            text = stringResource(R.string.section_active_hooks),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp),
        )

        Spacer(modifier = Modifier.height(10.dp))

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BlurTargetCard(
                icon = Icons.Rounded.Schedule,
                iconContentDescription = stringResource(R.string.cd_clock_icon),
                title = stringResource(R.string.clock_title),
                controlsEnabled = enabled,
                enabled = config.clockBlurEnabled,
                opacity = config.clockBlurOpacity,
                opacityPercent = config.clockOpacityPercent,
                switchContentDescription = stringResource(R.string.clock_toggle_cd),
                sliderContentDescription = stringResource(R.string.clock_opacity_slider_cd),
                cardTestTag = "clock_blur_card",
                switchTestTag = "clock_blur_switch",
                sliderTestTag = "clock_opacity_slider",
                valueTestTag = "clock_opacity_value",
                onToggle = onToggleClockBlur,
                onOpacityChange = onClockOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
                extraContent = {
                    Spacer(modifier = Modifier.height(18.dp))
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    ClockLayoutPicker(
                        dateOnTop = config.clockDateOnTop,
                        controlsEnabled = enabled,
                        onSelectDateOnTop = onClockDateOnTopChange,
                    )
                },
            )

            BlurTargetCard(
                icon = Icons.Rounded.Widgets,
                iconContentDescription = stringResource(R.string.cd_widget_icon),
                title = stringResource(R.string.widget_title),
                controlsEnabled = enabled,
                enabled = config.widgetBlurEnabled,
                opacity = config.widgetBlurOpacity,
                opacityPercent = config.widgetOpacityPercent,
                switchContentDescription = stringResource(R.string.widget_toggle_cd),
                sliderContentDescription = stringResource(R.string.widget_opacity_slider_cd),
                cardTestTag = "widget_blur_card",
                switchTestTag = "widget_blur_switch",
                sliderTestTag = "widget_opacity_slider",
                valueTestTag = "widget_opacity_value",
                onToggle = onToggleWidgetBlur,
                onOpacityChange = onWidgetOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )

            BlurTargetCard(
                icon = Icons.Rounded.MusicNote,
                iconContentDescription = stringResource(R.string.cd_music_icon),
                title = stringResource(R.string.music_title),
                controlsEnabled = enabled,
                enabled = config.musicBlurEnabled,
                opacity = config.musicBlurOpacity,
                opacityPercent = config.musicOpacityPercent,
                switchContentDescription = stringResource(R.string.music_toggle_cd),
                sliderContentDescription = stringResource(R.string.music_opacity_slider_cd),
                cardTestTag = "music_blur_card",
                switchTestTag = "music_blur_switch",
                sliderTestTag = "music_opacity_slider",
                valueTestTag = "music_opacity_value",
                onToggle = onToggleMusicBlur,
                onOpacityChange = onMusicOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )

            BlurTargetCard(
                icon = Icons.Rounded.Notifications,
                iconContentDescription = stringResource(R.string.cd_notification_icon),
                title = stringResource(R.string.notification_title),
                controlsEnabled = enabled,
                enabled = config.notificationBlurEnabled,
                opacity = config.notificationBlurOpacity,
                opacityPercent = config.notificationOpacityPercent,
                switchContentDescription = stringResource(R.string.notification_toggle_cd),
                sliderContentDescription = stringResource(R.string.notification_opacity_slider_cd),
                cardTestTag = "notification_blur_card",
                switchTestTag = "notification_blur_switch",
                sliderTestTag = "notification_opacity_slider",
                valueTestTag = "notification_opacity_value",
                onToggle = onToggleNotificationBlur,
                onOpacityChange = onNotificationOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )

            SimpleToggleCard(
                icon = Icons.Rounded.Layers,
                iconContentDescription = stringResource(R.string.cd_lock_notif_stack_icon),
                title = stringResource(R.string.lock_notif_stack_title),
                controlsEnabled = enabled,
                checked = config.lockNotifStackEnabled,
                switchContentDescription = stringResource(R.string.lock_notif_stack_toggle_cd),
                cardTestTag = "lock_notif_stack_card",
                switchTestTag = "lock_notif_stack_switch",
                onToggle = onToggleLockNotifStack,
            )

            BlurTargetCard(
                icon = Icons.Rounded.TouchApp,
                iconContentDescription = stringResource(R.string.cd_shortcut_icon),
                title = stringResource(R.string.shortcut_title),
                controlsEnabled = enabled,
                enabled = config.shortcutBlurEnabled,
                opacity = config.shortcutBlurOpacity,
                opacityPercent = config.shortcutOpacityPercent,
                switchContentDescription = stringResource(R.string.shortcut_toggle_cd),
                sliderContentDescription = stringResource(R.string.shortcut_opacity_slider_cd),
                cardTestTag = "shortcut_blur_card",
                switchTestTag = "shortcut_blur_switch",
                sliderTestTag = "shortcut_opacity_slider",
                valueTestTag = "shortcut_opacity_value",
                onToggle = onToggleShortcutBlur,
                onOpacityChange = onShortcutOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )
        }
    }
}

@Composable
internal fun BlurTargetCard(
    icon: ImageVector,
    iconContentDescription: String,
    title: String,
    controlsEnabled: Boolean,
    enabled: Boolean,
    opacity: Float,
    opacityPercent: Int,
    switchContentDescription: String,
    sliderContentDescription: String,
    cardTestTag: String,
    switchTestTag: String,
    sliderTestTag: String,
    valueTestTag: String,
    onToggle: (Boolean) -> Unit,
    onOpacityChange: (Float) -> Unit,
    onOpacityChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
    extraContent: (@Composable ColumnScope.() -> Unit)? = null,
) {
    val sliderAlpha by animateFloatAsState(
        targetValue = when {
            !controlsEnabled -> 0.85f
            enabled -> 1f
            else -> 0.45f
        },
        label = "${cardTestTag}_slider_alpha",
    )
    val iconContainer by animateColorAsState(
        targetValue = if (enabled) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        label = "${cardTestTag}_icon_bg",
    )
    val iconTint by animateColorAsState(
        targetValue = if (enabled) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        label = "${cardTestTag}_icon_tint",
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(cardTestTag),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(iconContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = iconContentDescription,
                        tint = iconTint,
                        modifier = Modifier.size(24.dp),
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))

                Text(
                    text = title,
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )

                Spacer(modifier = Modifier.width(12.dp))

                UnifiedSwitch(
                    checked = enabled,
                    onCheckedChange = onToggle,
                    enabled = controlsEnabled,
                    contentDescription = switchContentDescription,
                    testTag = switchTestTag,
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            Spacer(modifier = Modifier.height(18.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(sliderAlpha),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.clock_opacity_label),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(R.string.clock_opacity_value, opacityPercent),
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag(valueTestTag),
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))

                Slider(
                    value = opacity,
                    onValueChange = onOpacityChange,
                    onValueChangeFinished = onOpacityChangeFinished,
                    enabled = controlsEnabled && enabled,
                    valueRange = 0f..1f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(sliderTestTag)
                        .semantics { contentDescription = sliderContentDescription },
                )
            }

            if (extraContent != null) {
                extraContent()
            }
        }
    }
}

@Composable
private fun ClockLayoutPicker(
    dateOnTop: Boolean,
    controlsEnabled: Boolean,
    onSelectDateOnTop: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = stringResource(R.string.clock_layout_label),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(modifier = Modifier.height(12.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ClockLayoutOptionRow(
                label = stringResource(R.string.clock_layout_time_top),
                selected = !dateOnTop,
                enabled = controlsEnabled,
                testTag = "clock_layout_time_top_option",
                onClick = { onSelectDateOnTop(false) },
            )
            ClockLayoutOptionRow(
                label = stringResource(R.string.clock_layout_date_top),
                selected = dateOnTop,
                enabled = controlsEnabled,
                testTag = "clock_layout_date_top_option",
                onClick = { onSelectDateOnTop(true) },
            )
        }
    }
}

@Composable
private fun ClockLayoutOptionRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        label = "${testTag}_bg",
    )
    val borderColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
        } else {
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
        },
        label = "${testTag}_border",
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .testTag(testTag),
        shape = RoundedCornerShape(16.dp),
        color = containerColor,
        border = BorderStroke(width = 1.dp, color = borderColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                enabled = enabled,
            )
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.bodyLarge,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@Composable
internal fun UnifiedSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean,
    contentDescription: String,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = modifier
            .semantics { this.contentDescription = contentDescription }
            .testTag(testTag),
        thumbContent = if (checked) {
            {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize),
                )
            }
        } else {
            null
        },
    )
}
