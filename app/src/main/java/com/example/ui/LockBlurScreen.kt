package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.EnvironmentInfo

private enum class ExtensionTab {
    LockScreen,
    HomeScreen,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LockBlurScreen(
    uiState: MainUiState,
    onToggleClockBlur: (Boolean) -> Unit,
    onOpacityChange: (Float) -> Unit,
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
    onRecheckModuleStatus: () -> Unit,
    onConsumeStatusMessage: () -> Unit,
    onApplyPendingChanges: () -> Unit,
    onRestartLauncher: () -> Unit,
    onRestartSystemUi: () -> Unit,
    onConsumeApplyResult: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var selectedTab by rememberSaveable { mutableStateOf(ExtensionTab.LockScreen) }
    var showRestartMenu by remember { mutableStateOf(false) }

    val activeMessage = stringResource(R.string.status_recheck_active_toast)
    val needsRootMessage = stringResource(R.string.status_recheck_needs_root_toast)
    val needsXposedMessage = stringResource(R.string.status_recheck_needs_xposed_toast)
    val inactiveMessage = stringResource(R.string.status_recheck_inactive_toast)

    val pendingStatus = uiState.pendingStatusMessage
    LaunchedEffect(pendingStatus) {
        if (pendingStatus == null || pendingStatus == ModuleStatus.Checking) return@LaunchedEffect
        val message = when (pendingStatus) {
            ModuleStatus.Active -> activeMessage
            ModuleStatus.NeedsRoot -> needsRootMessage
            ModuleStatus.NeedsXposed -> needsXposedMessage
            ModuleStatus.Inactive -> inactiveMessage
            ModuleStatus.Checking -> return@LaunchedEffect
        }
        onConsumeStatusMessage()
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = message,
            duration = SnackbarDuration.Short,
        )
    }

    val applySystemUiMessage = stringResource(R.string.restart_systemui_success)
    val applyHomeMessage = stringResource(R.string.apply_home_success)
    val applyBothMessage = stringResource(R.string.apply_both_success)
    val applyFailedMessage = stringResource(R.string.apply_changes_failed)
    val pendingApply = uiState.pendingApplyResult
    LaunchedEffect(pendingApply) {
        if (pendingApply == null) return@LaunchedEffect
        val message = when (pendingApply) {
            ApplyChangesResult.SuccessSystemUi -> applySystemUiMessage
            ApplyChangesResult.SuccessHome -> applyHomeMessage
            ApplyChangesResult.SuccessBoth -> applyBothMessage
            ApplyChangesResult.Failed -> applyFailedMessage
        }
        onConsumeApplyResult()
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = message,
            duration = SnackbarDuration.Short,
        )
    }

    val isModuleFullyActive = uiState.moduleStatus == ModuleStatus.Active
    val pendingChangesCount = uiState.pendingChanges.totalCount

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        maxLines = 1,
                    )
                },
                actions = {
                    val canManualRestart = uiState.envInfo?.hasRoot == true && !uiState.isApplyingChanges
                    Box {
                        IconButton(
                            onClick = { showRestartMenu = true },
                            enabled = canManualRestart,
                            modifier = Modifier.testTag("toolbar_restart_button"),
                        ) {
                            if (uiState.isApplyingChanges) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.RestartAlt,
                                    contentDescription = stringResource(R.string.toolbar_restart_cd),
                                )
                            }
                        }
                        DropdownMenu(
                            expanded = showRestartMenu,
                            onDismissRequest = { showRestartMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_restart_launcher)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.Home,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showRestartMenu = false
                                    onRestartLauncher()
                                },
                                modifier = Modifier.testTag("restart_launcher_menu_item"),
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_restart_systemui)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.Smartphone,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showRestartMenu = false
                                    onRestartSystemUi()
                                },
                                modifier = Modifier.testTag("restart_systemui_menu_item"),
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.largeTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
        bottomBar = {
            Column(modifier = Modifier.fillMaxWidth()) {
                AnimatedVisibility(
                    visible = pendingChangesCount > 0,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    PendingChangesBar(
                        count = pendingChangesCount,
                        isApplying = uiState.isApplyingChanges,
                        enabled = isModuleFullyActive && !uiState.isApplyingChanges,
                        onApply = onApplyPendingChanges,
                    )
                }
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.testTag("main_navigation_bar"),
                ) {
                NavigationBarItem(
                    selected = selectedTab == ExtensionTab.LockScreen,
                    onClick = { selectedTab = ExtensionTab.LockScreen },
                    icon = {
                        Icon(
                            imageVector = if (selectedTab == ExtensionTab.LockScreen) {
                                Icons.Rounded.Lock
                            } else {
                                Icons.Outlined.Lock
                            },
                            contentDescription = null,
                        )
                    },
                    label = {
                        Text(
                            text = stringResource(R.string.tab_lock_screen),
                            maxLines = 1,
                        )
                    },
                    modifier = Modifier.testTag("tab_lock_screen"),
                )
                NavigationBarItem(
                    selected = selectedTab == ExtensionTab.HomeScreen,
                    onClick = { selectedTab = ExtensionTab.HomeScreen },
                    icon = {
                        Icon(
                            imageVector = if (selectedTab == ExtensionTab.HomeScreen) {
                                Icons.Rounded.Home
                            } else {
                                Icons.Outlined.Home
                            },
                            contentDescription = null,
                        )
                    },
                    label = {
                        Text(
                            text = stringResource(R.string.tab_home_screen),
                            maxLines = 1,
                        )
                    },
                    modifier = Modifier.testTag("tab_home_screen"),
                )
                }
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 8.dp,
                bottom = 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "status") {
                ModuleStatusCard(
                    status = uiState.moduleStatus,
                    envInfo = uiState.envInfo,
                    isProbingEnv = uiState.isProbingEnv,
                    onRecheck = onRecheckModuleStatus,
                    modifier = Modifier.widthIn(max = 600.dp),
                )
            }
            when (selectedTab) {
                ExtensionTab.LockScreen -> {
                    item(key = "active_hooks") {
                        ActiveHooksSection(
                            config = uiState.config,
                            enabled = isModuleFullyActive,
                            onToggleClockBlur = onToggleClockBlur,
                            onClockOpacityChange = onOpacityChange,
                            onClockDateOnTopChange = onClockDateOnTopChange,
                            onToggleWidgetBlur = onToggleWidgetBlur,
                            onWidgetOpacityChange = onWidgetOpacityChange,
                            onToggleMusicBlur = onToggleMusicBlur,
                            onMusicOpacityChange = onMusicOpacityChange,
                            onToggleNotificationBlur = onToggleNotificationBlur,
                            onNotificationOpacityChange = onNotificationOpacityChange,
                            onToggleLockNotifStack = onToggleLockNotifStack,
                            onToggleShortcutBlur = onToggleShortcutBlur,
                            onShortcutOpacityChange = onShortcutOpacityChange,
                            onOpacityChangeFinished = onOpacityChangeFinished,
                            modifier = Modifier.widthIn(max = 600.dp),
                        )
                    }
                }
                ExtensionTab.HomeScreen -> {
                    item(key = "home_hooks") {
                        HomeHooksSection(
                            config = uiState.config,
                            enabled = isModuleFullyActive,
                            onToggleHomeDockBlur = onToggleHomeDockBlur,
                            onHomeDockOpacityChange = onHomeDockOpacityChange,
                            onToggleHomeWidgetBlur = onToggleHomeWidgetBlur,
                            onHomeWidgetOpacityChange = onHomeWidgetOpacityChange,
                            onHomeWidgetUnblurPackagesChange = onHomeWidgetUnblurPackagesChange,
                            onToggleHomeSearchPill = onToggleHomeSearchPill,
                            onHomeSearchPillOpacityChange = onHomeSearchPillOpacityChange,
                            onToggleHomeWidgetLabels = onToggleHomeWidgetLabels,
                            onToggleHomeIcon = onToggleHomeIcon,
                            onToggleHomeDarkIcons = onToggleHomeDarkIcons,
                            onToggleHomeFolderBlur = onToggleHomeFolderBlur,
                            onHomeFolderOpacityChange = onHomeFolderOpacityChange,
                            onToggleHomeRecentsStack = onToggleHomeRecentsStack,
                            onOpacityChangeFinished = onOpacityChangeFinished,
                            modifier = Modifier.widthIn(max = 600.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingChangesBar(
    count: Int,
    isApplying: Boolean,
    enabled: Boolean,
    onApply: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("pending_changes_bar"),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HorizontalDivider(
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            )
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(max = 600.dp)
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.pending_changes_count, count),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("pending_changes_count"),
                    )
                    Button(
                        onClick = onApply,
                        enabled = enabled,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("apply_changes_button"),
                    ) {
                        if (isApplying) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                        }
                        Text(
                            text = stringResource(R.string.action_apply),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ModuleStatusCard(
    status: ModuleStatus,
    envInfo: EnvironmentInfo?,
    isProbingEnv: Boolean,
    onRecheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val targetContainerColor = when (status) {
        ModuleStatus.Checking -> MaterialTheme.colorScheme.surfaceContainerHigh
        ModuleStatus.Active -> MaterialTheme.colorScheme.primaryContainer
        ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> MaterialTheme.colorScheme.tertiaryContainer
        ModuleStatus.Inactive -> MaterialTheme.colorScheme.errorContainer
    }
    val targetContentColor = when (status) {
        ModuleStatus.Checking -> MaterialTheme.colorScheme.onSurface
        ModuleStatus.Active -> MaterialTheme.colorScheme.onPrimaryContainer
        ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> MaterialTheme.colorScheme.onTertiaryContainer
        ModuleStatus.Inactive -> MaterialTheme.colorScheme.onErrorContainer
    }

    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        label = "status_container",
    )
    val contentColor by animateColorAsState(
        targetValue = targetContentColor,
        label = "status_content",
    )

    val statusTitle = when (status) {
        ModuleStatus.Checking -> stringResource(R.string.status_checking_title)
        ModuleStatus.Active -> stringResource(R.string.status_active_title)
        ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> stringResource(R.string.status_needs_setup_title)
        ModuleStatus.Inactive -> stringResource(R.string.status_inactive_title)
    }
    val statusBody = resolveStatusBody(status, envInfo)
    val showRecheckButton = status == ModuleStatus.NeedsRoot ||
        status == ModuleStatus.NeedsXposed ||
        status == ModuleStatus.Inactive

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("module_status_card"),
        shape = MaterialTheme.shapes.extraLarge,
        color = containerColor,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(contentColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (status == ModuleStatus.Checking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        val statusIcon = when (status) {
                            ModuleStatus.Active -> Icons.Rounded.VerifiedUser
                            ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> Icons.Rounded.GppMaybe
                            ModuleStatus.Inactive -> Icons.Rounded.GppBad
                            ModuleStatus.Checking -> Icons.Rounded.VerifiedUser
                        }
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = stringResource(R.string.cd_status_icon),
                            tint = contentColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = statusTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = contentColor,
                        modifier = Modifier.testTag("module_status_title"),
                    )
                    if (statusBody != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = statusBody,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor.copy(alpha = 0.88f),
                            modifier = Modifier.testTag("module_status_body"),
                        )
                    }
                }
            }

            AnimatedVisibility(visible = showRecheckButton) {
                Column {
                    Spacer(modifier = Modifier.height(14.dp))
                    FilledTonalButton(
                        onClick = onRecheck,
                        enabled = !isProbingEnv,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("recheck_status_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = contentColor.copy(alpha = 0.14f),
                            contentColor = contentColor,
                            disabledContainerColor = contentColor.copy(alpha = 0.08f),
                            disabledContentColor = contentColor.copy(alpha = 0.6f),
                        ),
                    ) {
                        if (isProbingEnv) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = contentColor.copy(alpha = 0.7f),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.status_recheck_button),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun resolveStatusBody(
    status: ModuleStatus,
    envInfo: EnvironmentInfo?,
): String? = when (status) {
    ModuleStatus.Checking -> null
    ModuleStatus.NeedsRoot -> {
        val prompt = stringResource(R.string.status_needs_root_body)
        val xposedText = envInfo?.xposed?.format()
        if (xposedText != null) {
            stringResource(R.string.status_active_env_format, xposedText, prompt)
        } else {
            prompt
        }
    }
    ModuleStatus.NeedsXposed -> {
        val prompt = stringResource(R.string.status_needs_xposed_body)
        val rootText = envInfo?.root?.format()
        if (rootText != null) {
            stringResource(R.string.status_active_env_format, rootText, prompt)
        } else {
            prompt
        }
    }
    ModuleStatus.Inactive -> stringResource(R.string.status_inactive_body)
    ModuleStatus.Active -> {
        val rootText = envInfo?.root?.format()
        val xposedText = envInfo?.xposed?.format()
        when {
            rootText != null && xposedText != null ->
                stringResource(R.string.status_active_env_format, rootText, xposedText)
            rootText != null ->
                stringResource(
                    R.string.status_active_env_format,
                    rootText,
                    stringResource(R.string.status_xposed_unknown),
                )
            xposedText != null ->
                stringResource(
                    R.string.status_active_env_format,
                    stringResource(R.string.status_root_unknown),
                    xposedText,
                )
            else -> stringResource(R.string.status_active_unknown)
        }
    }
}

