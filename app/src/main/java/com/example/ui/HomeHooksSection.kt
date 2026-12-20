package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Dock
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Label
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.ViewCarousel
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.BlurConfig

@Composable
internal fun HomeHooksSection(
    config: BlurConfig,
    enabled: Boolean,
    onToggleHomeDockBlur: (Boolean) -> Unit,
    onHomeDockOpacityChange: (Float) -> Unit,
    onToggleHomeWidgetBlur: (Boolean) -> Unit,
    onHomeWidgetOpacityChange: (Float) -> Unit,
    onHomeWidgetUnblurPackagesChange: (Set<String>) -> Unit,
    onToggleHomeSearchPill: (Boolean) -> Unit,
    onHomeSearchPillOpacityChange: (Float) -> Unit,
    onToggleHomeWidgetLabels: (Boolean) -> Unit,
    onToggleHomeIcon: (Boolean) -> Unit,
    onToggleHomeDarkIcons: (Boolean) -> Unit,
    onToggleHomeFolderBlur: (Boolean) -> Unit,
    onHomeFolderOpacityChange: (Float) -> Unit,
    onToggleHomeRecentsStack: (Boolean) -> Unit,
    onOpacityChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showExclusionSheet by remember { mutableStateOf(false) }
    val sectionAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.42f,
        label = "home_section_alpha",
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .alpha(sectionAlpha),
    ) {
        Text(
            text = stringResource(R.string.section_home_hooks),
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
                icon = Icons.Rounded.Dock,
                iconContentDescription = stringResource(R.string.cd_home_dock_icon),
                title = stringResource(R.string.home_dock_title),
                controlsEnabled = enabled,
                enabled = config.homeDockBlurEnabled,
                opacity = config.homeDockBlurOpacity,
                opacityPercent = config.homeDockOpacityPercent,
                switchContentDescription = stringResource(R.string.home_dock_toggle_cd),
                sliderContentDescription = stringResource(R.string.home_dock_opacity_slider_cd),
                cardTestTag = "home_dock_blur_card",
                switchTestTag = "home_dock_blur_switch",
                sliderTestTag = "home_dock_opacity_slider",
                valueTestTag = "home_dock_opacity_value",
                onToggle = onToggleHomeDockBlur,
                onOpacityChange = onHomeDockOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )

            SimpleToggleCard(
                icon = Icons.Rounded.Widgets,
                iconContentDescription = stringResource(R.string.cd_home_widget_icon),
                title = stringResource(R.string.home_widget_title),
                controlsEnabled = enabled,
                checked = config.homeWidgetBlurEnabled,
                switchContentDescription = stringResource(R.string.home_widget_toggle_cd),
                cardTestTag = "home_widget_blur_card",
                switchTestTag = "home_widget_blur_switch",
                onToggle = onToggleHomeWidgetBlur,
                extraContent = {
                    Spacer(modifier = Modifier.height(14.dp))
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    WidgetExclusionRow(
                        excludedCount = config.homeWidgetUnblurPackages.size,
                        controlsEnabled = enabled,
                        widgetBlurEnabled = config.homeWidgetBlurEnabled,
                        onClick = { showExclusionSheet = true },
                    )
                },
            )

            BlurTargetCard(
                icon = Icons.Rounded.Search,
                iconContentDescription = stringResource(R.string.cd_home_search_pill_icon),
                title = stringResource(R.string.home_search_pill_title),
                controlsEnabled = enabled,
                enabled = config.homeSearchPillEnabled,
                opacity = config.homeSearchPillOpacity,
                opacityPercent = config.homeSearchPillOpacityPercent,
                switchContentDescription = stringResource(R.string.home_search_pill_toggle_cd),
                sliderContentDescription = stringResource(R.string.home_search_pill_opacity_slider_cd),
                cardTestTag = "home_search_pill_card",
                switchTestTag = "home_search_pill_switch",
                sliderTestTag = "home_search_pill_opacity_slider",
                valueTestTag = "home_search_pill_opacity_value",
                onToggle = onToggleHomeSearchPill,
                onOpacityChange = onHomeSearchPillOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )

            SimpleToggleCard(
                icon = Icons.Rounded.Label,
                iconContentDescription = stringResource(R.string.cd_home_widget_labels_icon),
                title = stringResource(R.string.home_widget_labels_title),
                controlsEnabled = enabled,
                checked = config.homeWidgetLabelsEnabled,
                switchContentDescription = stringResource(R.string.home_widget_labels_toggle_cd),
                cardTestTag = "home_widget_labels_card",
                switchTestTag = "home_widget_labels_switch",
                onToggle = onToggleHomeWidgetLabels,
            )

            IconModeCard(
                controlsEnabled = enabled,
                darkSelected = config.homeDarkIconsEnabled,
                onSelectDark = onToggleHomeDarkIcons,
            )

            BlurTargetCard(
                icon = Icons.Rounded.Folder,
                iconContentDescription = stringResource(R.string.cd_home_folder_blur_icon),
                title = stringResource(R.string.home_folder_blur_title),
                controlsEnabled = enabled,
                enabled = config.homeFolderBlurEnabled,
                opacity = config.homeFolderBlurOpacity,
                opacityPercent = config.homeFolderOpacityPercent,
                switchContentDescription = stringResource(R.string.home_folder_blur_toggle_cd),
                sliderContentDescription = stringResource(R.string.home_folder_opacity_slider_cd),
                cardTestTag = "home_folder_blur_card",
                switchTestTag = "home_folder_blur_switch",
                sliderTestTag = "home_folder_opacity_slider",
                valueTestTag = "home_folder_opacity_value",
                onToggle = onToggleHomeFolderBlur,
                onOpacityChange = onHomeFolderOpacityChange,
                onOpacityChangeFinished = onOpacityChangeFinished,
            )

            SimpleToggleCard(
                icon = Icons.Rounded.ViewCarousel,
                iconContentDescription = stringResource(R.string.cd_home_recents_stack_icon),
                title = stringResource(R.string.home_recents_stack_title),
                controlsEnabled = enabled,
                checked = config.homeRecentsStackEnabled,
                switchContentDescription = stringResource(R.string.home_recents_stack_toggle_cd),
                cardTestTag = "home_recents_stack_card",
                switchTestTag = "home_recents_stack_switch",
                onToggle = onToggleHomeRecentsStack,
            )
        }
    }

    if (showExclusionSheet) {
        WidgetExclusionSheet(
            selectedPackages = config.homeWidgetUnblurPackages,
            onSave = onHomeWidgetUnblurPackagesChange,
            onDismiss = { showExclusionSheet = false },
        )
    }
}

@Composable
internal fun SimpleToggleCard(
    icon: ImageVector,
    iconContentDescription: String,
    title: String,
    controlsEnabled: Boolean,
    checked: Boolean,
    switchContentDescription: String,
    cardTestTag: String,
    switchTestTag: String,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    extraContent: (@Composable () -> Unit)? = null,
) {
    val iconContainer by animateColorAsState(
        targetValue = if (checked) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        label = "${cardTestTag}_icon_bg",
    )
    val iconTint by animateColorAsState(
        targetValue = if (checked) {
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
                    checked = checked,
                    onCheckedChange = onToggle,
                    enabled = controlsEnabled,
                    contentDescription = switchContentDescription,
                    testTag = switchTestTag,
                )
            }
            if (extraContent != null) {
                extraContent()
            }
        }
    }
}

@Composable
private fun IconModeCard(
    controlsEnabled: Boolean,
    darkSelected: Boolean,
    onSelectDark: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val iconContainer by animateColorAsState(
        targetValue = if (darkSelected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        label = "home_icon_mode_bg",
    )
    val iconTint by animateColorAsState(
        targetValue = if (darkSelected) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
        label = "home_icon_mode_tint",
    )

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("home_dark_icons_card"),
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
                        imageVector = if (darkSelected) {
                            Icons.Rounded.DarkMode
                        } else {
                            Icons.Rounded.LightMode
                        },
                        contentDescription = stringResource(R.string.cd_home_dark_icons_icon),
                        tint = iconTint,
                        modifier = Modifier.size(24.dp),
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))

                Text(
                    text = stringResource(R.string.home_dark_icons_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            }

            Spacer(modifier = Modifier.height(18.dp))

            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
            )

            Spacer(modifier = Modifier.height(16.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.home_icon_style_label),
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
                    IconModeOptionCard(
                        label = stringResource(R.string.home_icon_style_light),
                        selected = !darkSelected,
                        enabled = controlsEnabled,
                        testTag = "home_icon_light_option",
                        onClick = { onSelectDark(false) },
                    )
                    IconModeOptionCard(
                        label = stringResource(R.string.home_icon_style_dark),
                        selected = darkSelected,
                        enabled = controlsEnabled,
                        testTag = "home_icon_dark_option",
                        onClick = { onSelectDark(true) },
                    )
                }
            }
        }
    }
}

@Composable
private fun IconModeOptionCard(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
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
        modifier = modifier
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
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
