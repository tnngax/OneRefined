package com.example.ui

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.data.AppUpdateChecker
import com.example.data.BlurConfig
import com.example.data.EnvironmentInfo
import com.example.data.PendingChanges
import com.example.data.SettingsRepository
import com.example.data.UpdateCheckResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ModuleStatus {
    Checking,
    Active,
    NeedsRoot,
    NeedsXposed,
    Inactive,
}

enum class ApplyChangesResult {
    SuccessSystemUi,
    SuccessHome,
    SuccessBoth,
    Failed,
}

enum class ClockPosMessage {
    EditorArmed,
}

data class MainUiState(
    val config: BlurConfig = BlurConfig(),
    val appliedConfig: BlurConfig = BlurConfig(),
    val isModuleActive: Boolean = false,
    val envInfo: EnvironmentInfo? = null,
    val isProbingEnv: Boolean = true,
    val pendingStatusMessage: ModuleStatus? = null,
    val isApplyingChanges: Boolean = false,
    val pendingApplyResult: ApplyChangesResult? = null,
    val pendingClockPosMessage: ClockPosMessage? = null,
    val hasAppUpdate: Boolean = false,
) {
    val pendingChanges: PendingChanges
        get() = config.computePendingChanges(appliedConfig)

    val moduleStatus: ModuleStatus
        get() {
            if (envInfo == null && isProbingEnv) return ModuleStatus.Checking
            val hasRoot = envInfo?.hasRoot == true
            return when {
                hasRoot && isModuleActive -> ModuleStatus.Active
                !hasRoot && isModuleActive -> ModuleStatus.NeedsRoot
                hasRoot && !isModuleActive -> ModuleStatus.NeedsXposed
                else -> ModuleStatus.Inactive
            }
        }
}

class MainViewModel(
    private val repository: SettingsRepository,
) : ViewModel() {

    private var probeJob: Job? = null
    private var restartJob: Job? = null
    private var saveJob: Job? = null
    private var updateCheckJob: Job? = null
    private var lastProbeFinishedAtMs: Long = 0L
    private var lastUpdateCheckAtMs: Long = 0L
    private var notifyOnProbeComplete: Boolean = false

    private val _uiState = MutableStateFlow(
        repository.loadConfig().let { loaded ->
            MainUiState(
                config = loaded,
                appliedConfig = loaded,
                isModuleActive = repository.isModuleActive(),
                isProbingEnv = true,
                hasAppUpdate = AppUpdateChecker.hasUpdateAvailable,
            )
        },
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        probeEnvironmentAsync(forceShowLoading = true)
        viewModelScope.launch {
            AppUpdateChecker.latestResult.collect { result ->
                _uiState.update { current ->
                    current.copy(hasAppUpdate = result is UpdateCheckResult.UpdateAvailable)
                }
            }
        }
    }

    fun checkForAppUpdates(isNetworkAvailable: Boolean, force: Boolean = false) {
        if (!isNetworkAvailable || updateCheckJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastUpdateCheckAtMs > 0L && now - lastUpdateCheckAtMs < AUTO_UPDATE_CHECK_COOLDOWN_MS) {
            return
        }
        lastUpdateCheckAtMs = now
        updateCheckJob = viewModelScope.launch {
            AppUpdateChecker.checkForUpdates(BuildConfig.VERSION_NAME)
        }
    }

    fun refreshModuleStatus() {
        flushPendingSave()
        val config = repository.loadConfig()
        _uiState.update { current ->
            current.copy(config = config)
        }
        val cooldownElapsed = SystemClock.elapsedRealtime() - lastProbeFinishedAtMs >= AUTO_REPROBE_COOLDOWN_MS
        if (lastProbeFinishedAtMs == 0L || cooldownElapsed) {
            probeEnvironmentAsync(forceShowLoading = false)
        }
    }

    fun recheckModuleStatus() {
        flushPendingSave()
        val config = repository.loadConfig()
        _uiState.update { current ->
            current.copy(config = config)
        }
        notifyOnProbeComplete = true
        if (probeJob?.isActive == true) {
            _uiState.update { it.copy(isProbingEnv = true) }
            return
        }
        probeEnvironmentAsync(forceShowLoading = true)
    }

    fun flushPendingSave() {
        val pending = saveJob
        if (pending?.isActive == true) {
            pending.cancel()
            saveJob = null
            repository.saveConfig(_uiState.value.config)
        }
    }

    fun consumeStatusMessage() {
        _uiState.update { it.copy(pendingStatusMessage = null) }
    }

    fun restartLauncher() {
        runManualRestart(restartSystemUi = false, forceStopHome = true)
    }

    fun restartSystemUi() {
        runManualRestart(restartSystemUi = true, forceStopHome = false)
    }

    private fun runManualRestart(
        restartSystemUi: Boolean,
        forceStopHome: Boolean,
    ) {
        if (restartJob?.isActive == true) return
        flushPendingSave()
        val targetConfig = _uiState.value.config

        _uiState.update { it.copy(isApplyingChanges = true) }
        restartJob = viewModelScope.launch {
            val success = repository.applyTargetRestarts(
                restartSystemUi = restartSystemUi,
                forceStopHome = forceStopHome,
            )
            val result = when {
                !success -> ApplyChangesResult.Failed
                restartSystemUi && forceStopHome -> ApplyChangesResult.SuccessBoth
                restartSystemUi -> ApplyChangesResult.SuccessSystemUi
                else -> ApplyChangesResult.SuccessHome
            }
            _uiState.update { current ->
                val updatedApplied = if (!success) {
                    current.appliedConfig
                } else {
                    current.appliedConfig.let { prev ->
                        val afterSystemUi = if (restartSystemUi) {
                            prev.copy(
                                clockBlurEnabled = targetConfig.clockBlurEnabled,
                                clockBlurOpacity = targetConfig.clockBlurOpacity,
                                clockDateOnTop = targetConfig.clockDateOnTop,
                                widgetBlurEnabled = targetConfig.widgetBlurEnabled,
                                widgetBlurOpacity = targetConfig.widgetBlurOpacity,
                                musicBlurEnabled = targetConfig.musicBlurEnabled,
                                musicBlurOpacity = targetConfig.musicBlurOpacity,
                                notificationBlurEnabled = targetConfig.notificationBlurEnabled,
                                notificationBlurOpacity = targetConfig.notificationBlurOpacity,
                                shortcutBlurEnabled = targetConfig.shortcutBlurEnabled,
                                shortcutBlurOpacity = targetConfig.shortcutBlurOpacity,
                                lockNotifStackEnabled = targetConfig.lockNotifStackEnabled,
                            )
                        } else {
                            prev
                        }
                        if (forceStopHome) {
                            afterSystemUi.copy(
                                homeWidgetBlurEnabled = targetConfig.homeWidgetBlurEnabled,
                                homeWidgetBlurOpacity = targetConfig.homeWidgetBlurOpacity,
                                homeDockBlurEnabled = targetConfig.homeDockBlurEnabled,
                                homeDockBlurOpacity = targetConfig.homeDockBlurOpacity,
                                homeSearchPillEnabled = targetConfig.homeSearchPillEnabled,
                                homeSearchPillOpacity = targetConfig.homeSearchPillOpacity,
                                homeWidgetUnblurPackages = targetConfig.homeWidgetUnblurPackages,
                                homeWidgetLabelsEnabled = targetConfig.homeWidgetLabelsEnabled,
                                homeIconEnabled = targetConfig.homeIconEnabled,
                                homeDarkIconsEnabled = targetConfig.homeDarkIconsEnabled,
                                homeFolderBlurEnabled = targetConfig.homeFolderBlurEnabled,
                                homeFolderBlurOpacity = targetConfig.homeFolderBlurOpacity,
                                homeRecentsStackEnabled = targetConfig.homeRecentsStackEnabled,
                            )
                        } else {
                            afterSystemUi
                        }
                    }
                }
                current.copy(
                    appliedConfig = updatedApplied,
                    isApplyingChanges = false,
                    pendingApplyResult = result,
                )
            }
            if (success && restartSystemUi && _uiState.value.envInfo?.hasRoot != true) {
                probeEnvironmentAsync(forceShowLoading = false)
            }
        }
    }

    fun consumeApplyResult() {
        _uiState.update { it.copy(pendingApplyResult = null) }
    }

    fun consumeClockPosMessage() {
        _uiState.update { it.copy(pendingClockPosMessage = null) }
    }

    private fun probeEnvironmentAsync(forceShowLoading: Boolean) {
        if (probeJob?.isActive == true) return
        _uiState.update { current ->
            if (forceShowLoading || current.envInfo == null) {
                current.copy(isProbingEnv = true)
            } else {
                current
            }
        }
        probeJob = viewModelScope.launch {
            val (info, rootlessActive) = coroutineScope {
                val envDeferred = async { repository.detectEnvironment() }
                val pingDeferred = async { repository.probeModuleActiveWithoutRoot() }
                envDeferred.await() to pingDeferred.await()
            }
            val active = info.moduleEnabledFromRoot ?: rootlessActive
            lastProbeFinishedAtMs = SystemClock.elapsedRealtime()
            val shouldNotify = notifyOnProbeComplete
            notifyOnProbeComplete = false
            _uiState.update { current ->
                val updated = current.copy(
                    isModuleActive = active,
                    envInfo = info,
                    isProbingEnv = false,
                )
                if (shouldNotify) {
                    updated.copy(pendingStatusMessage = updated.moduleStatus)
                } else {
                    updated
                }
            }
        }
    }

    fun onToggleClockBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(clockBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(clockBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onClockDateOnTopChange(dateOnTop: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(clockDateOnTop = dateOnTop)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleClockPosEnabled(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(clockPosEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onOpenClockPositionEditor() {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(clockPosEnabled = true)
        _uiState.update {
            it.copy(
                config = updated,
                pendingClockPosMessage = ClockPosMessage.EditorArmed,
            )
        }
        repository.saveConfig(updated)
        repository.launchClockPositionEditor()
    }

    fun onToggleWidgetBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(widgetBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onWidgetOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(widgetBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleMusicBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(musicBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onMusicOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(musicBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleNotificationBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(notificationBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onNotificationOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(notificationBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleLockNotifStack(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(lockNotifStackEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleShortcutBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(shortcutBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onShortcutOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(shortcutBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleHomeDockBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeDockBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onHomeDockOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(homeDockBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleHomeWidgetBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeWidgetBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onHomeWidgetOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(homeWidgetBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onHomeWidgetUnblurPackagesChange(packages: Set<String>) {
        saveJob?.cancel()
        saveJob = null
        val normalized = packages.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()
        val updated = _uiState.value.config.copy(homeWidgetUnblurPackages = normalized)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleHomeSearchPill(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeSearchPillEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onHomeSearchPillOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(homeSearchPillOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleHomeWidgetLabels(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeWidgetLabelsEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleHomeIcon(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeIconEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleHomeDarkIcons(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeDarkIconsEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleHomeFolderBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeFolderBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onHomeFolderOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(homeFolderBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleHomeRecentsStack(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(homeRecentsStackEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onOpacityChangeFinished() {
        saveJob?.cancel()
        saveJob = null
        repository.saveConfig(_uiState.value.config)
    }

    private fun scheduleDebouncedSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(OPACITY_SAVE_DEBOUNCE_MS)
            saveJob = null
            repository.saveConfig(_uiState.value.config)
        }
    }

    override fun onCleared() {
        flushPendingSave()
        super.onCleared()
    }

    companion object {
        private const val AUTO_REPROBE_COOLDOWN_MS = 3_000L
        private const val AUTO_UPDATE_CHECK_COOLDOWN_MS = 60_000L
        private const val OPACITY_SAVE_DEBOUNCE_MS = 180L

        fun factory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MainViewModel(SettingsRepository(appContext)) as T
                }
            }
        }
    }
}
