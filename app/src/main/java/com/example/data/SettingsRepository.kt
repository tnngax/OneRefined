package com.example.data

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class SettingsRepository(private val appContext: Context) {

    private data class StoredConfig(
        val config: BlurConfig,
        val revision: Long,
        val source: StoreSource,
    )

    private enum class StoreSource(val priority: Int) {
        FILES_JSON(priority = 4),
        NO_BACKUP_JSON(priority = 3),
        LOCAL_PREFS(priority = 2),
        WORLD_PREFS(priority = 1),
    }

    private val primaryConfigFile: AtomicFile by lazy {
        AtomicFile(File(appContext.filesDir, CONFIG_FILE_NAME))
    }

    private val backupConfigFile: AtomicFile by lazy {
        AtomicFile(File(appContext.noBackupFilesDir, CONFIG_FILE_NAME))
    }

    private fun openLocalPrefs(): SharedPreferences {
        return appContext.getSharedPreferences(LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
    }

    @Suppress("DEPRECATION")
    private fun openWorldReadablePrefsOrNull(): SharedPreferences? {
        return try {
            appContext.getSharedPreferences(PrefsContract.PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: Throwable) {
            null
        }
    }

    private fun openLegacyPrivatePrefsOrNull(): SharedPreferences? {
        return runCatching {
            appContext.getSharedPreferences(PrefsContract.PREFS_NAME, Context.MODE_PRIVATE)
        }.getOrNull()
    }

    private fun readAtomicJson(file: AtomicFile, source: StoreSource): StoredConfig? {
        val base = file.baseFile
        val bak = File("${base.path}.bak")
        if (!base.exists() && !bak.exists()) return null

        return runCatching {
            val rawBytes = file.readFully()
            if (rawBytes.isEmpty()) return@runCatching null
            val raw = String(rawBytes, StandardCharsets.UTF_8).trim()
            if (raw.isEmpty()) return@runCatching null
            val json = JSONObject(raw)
            if (json.length() == 0) return@runCatching null

            val revision = json.safeLong(KEY_CONFIG_REVISION, 0L).coerceAtLeast(0L)
            val config = BlurConfig(
                clockBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_CLOCK_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_ENABLED,
                ),
                clockBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_CLOCK_OPACITY,
                    PrefsContract.DEFAULT_CLOCK_OPACITY,
                ),
                widgetBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_WIDGET_ENABLED,
                ),
                widgetBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_WIDGET_OPACITY,
                ),
                musicBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_MUSIC_ENABLED,
                    PrefsContract.DEFAULT_MUSIC_ENABLED,
                ),
                musicBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_MUSIC_OPACITY,
                    PrefsContract.DEFAULT_MUSIC_OPACITY,
                ),
                notificationBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_NOTIFICATION_ENABLED,
                    PrefsContract.DEFAULT_NOTIFICATION_ENABLED,
                ),
                notificationBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_NOTIFICATION_OPACITY,
                    PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
                ),
                shortcutBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_SHORTCUT_ENABLED,
                    PrefsContract.DEFAULT_SHORTCUT_ENABLED,
                ),
                shortcutBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_SHORTCUT_OPACITY,
                    PrefsContract.DEFAULT_SHORTCUT_OPACITY,
                ),
                clockDateOnTop = json.safeBoolean(
                    PrefsContract.KEY_CLOCK_DATE_ON_TOP,
                    PrefsContract.DEFAULT_CLOCK_DATE_ON_TOP,
                ),
                homeWidgetBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_HOME_WIDGET_ENABLED,
                ),
                homeWidgetBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_HOME_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_HOME_WIDGET_OPACITY,
                ),
                homeDockBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_DOCK_ENABLED,
                    PrefsContract.DEFAULT_HOME_DOCK_ENABLED,
                ),
                homeDockBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_HOME_DOCK_OPACITY,
                    PrefsContract.DEFAULT_HOME_DOCK_OPACITY,
                ),
                homeSearchPillEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_ENABLED,
                ),
                homeSearchPillOpacity = json.safeFloat(
                    PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
                ),
                homeWidgetUnblurPackages = PrefsContract.parsePackageSet(
                    json.safeString(
                        PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
                        PrefsContract.DEFAULT_HOME_WIDGET_UNBLUR_PACKAGES,
                    ),
                ),
                homeWidgetLabelsEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED,
                    PrefsContract.DEFAULT_HOME_WIDGET_LABELS_ENABLED,
                ),
                homeDarkIconsEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
                    PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED,
                ),
                homeIconEnabled = if (json.has(PrefsContract.KEY_HOME_ICON_ENABLED)) {
                    json.safeBoolean(
                        PrefsContract.KEY_HOME_ICON_ENABLED,
                        PrefsContract.DEFAULT_HOME_ICON_ENABLED,
                    )
                } else {
                    json.safeBoolean(
                        PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
                        PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED,
                    )
                },
                lockNotifStackEnabled = json.safeBoolean(
                    PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED,
                    PrefsContract.DEFAULT_LOCK_NOTIF_STACK_ENABLED,
                ),
                homeFolderBlurEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED,
                    PrefsContract.DEFAULT_HOME_FOLDER_BLUR_ENABLED,
                ),
                homeFolderBlurOpacity = json.safeFloat(
                    PrefsContract.KEY_HOME_FOLDER_OPACITY,
                    PrefsContract.DEFAULT_HOME_FOLDER_OPACITY,
                ),
                homeRecentsStackEnabled = json.safeBoolean(
                    PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED,
                    PrefsContract.DEFAULT_HOME_RECENTS_STACK_ENABLED,
                ),
                clockPosEnabled = json.safeBoolean(
                    PrefsContract.KEY_CLOCK_POS_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_POS_ENABLED,
                ),
                clockPosXRatio = sanitizePosRatio(
                    json.safeRawFloat(
                        PrefsContract.KEY_CLOCK_POS_X_RATIO,
                        PrefsContract.DEFAULT_CLOCK_POS_X_RATIO,
                    ),
                    allowUnset = false,
                    default = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO,
                ),
                clockPosYRatio = sanitizePosRatio(
                    json.safeRawFloat(
                        PrefsContract.KEY_CLOCK_POS_Y_RATIO,
                        PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO,
                    ),
                    allowUnset = true,
                    default = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO,
                ),
                clockPosScale = sanitizeClockScale(
                    json.safeRawFloat(
                        PrefsContract.KEY_CLOCK_POS_SCALE,
                        PrefsContract.DEFAULT_CLOCK_POS_SCALE,
                    ),
                ),
                depthWallpaperEnabled = json.safeBoolean(
                    PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED,
                    PrefsContract.DEFAULT_DEPTH_WALLPAPER_ENABLED,
                ),
            )
            StoredConfig(config = config, revision = revision, source = source)
        }.onFailure { error ->
            Log.w(LOG_TAG, "Failed reading ${source.name} (${base.path}): ${error.message}")
        }.getOrNull()
    }

    private fun serializeConfig(config: BlurConfig, revision: Long): ByteArray {
        val json = JSONObject()
            .put(KEY_CONFIG_REVISION, revision)
            .put(PrefsContract.KEY_CLOCK_ENABLED, config.clockBlurEnabled)
            .put(PrefsContract.KEY_CLOCK_OPACITY, sanitizeOpacity(config.clockBlurOpacity, PrefsContract.DEFAULT_CLOCK_OPACITY).toDouble())
            .put(PrefsContract.KEY_WIDGET_ENABLED, config.widgetBlurEnabled)
            .put(PrefsContract.KEY_WIDGET_OPACITY, sanitizeOpacity(config.widgetBlurOpacity, PrefsContract.DEFAULT_WIDGET_OPACITY).toDouble())
            .put(PrefsContract.KEY_MUSIC_ENABLED, config.musicBlurEnabled)
            .put(PrefsContract.KEY_MUSIC_OPACITY, sanitizeOpacity(config.musicBlurOpacity, PrefsContract.DEFAULT_MUSIC_OPACITY).toDouble())
            .put(PrefsContract.KEY_NOTIFICATION_ENABLED, config.notificationBlurEnabled)
            .put(
                PrefsContract.KEY_NOTIFICATION_OPACITY,
                sanitizeOpacity(config.notificationBlurOpacity, PrefsContract.DEFAULT_NOTIFICATION_OPACITY).toDouble(),
            )
            .put(PrefsContract.KEY_SHORTCUT_ENABLED, config.shortcutBlurEnabled)
            .put(PrefsContract.KEY_SHORTCUT_OPACITY, sanitizeOpacity(config.shortcutBlurOpacity, PrefsContract.DEFAULT_SHORTCUT_OPACITY).toDouble())
            .put(PrefsContract.KEY_CLOCK_DATE_ON_TOP, config.clockDateOnTop)
            .put(PrefsContract.KEY_HOME_WIDGET_ENABLED, config.homeWidgetBlurEnabled)
            .put(
                PrefsContract.KEY_HOME_WIDGET_OPACITY,
                sanitizeOpacity(config.homeWidgetBlurOpacity, PrefsContract.DEFAULT_HOME_WIDGET_OPACITY).toDouble(),
            )
            .put(PrefsContract.KEY_HOME_DOCK_ENABLED, config.homeDockBlurEnabled)
            .put(
                PrefsContract.KEY_HOME_DOCK_OPACITY,
                sanitizeOpacity(config.homeDockBlurOpacity, PrefsContract.DEFAULT_HOME_DOCK_OPACITY).toDouble(),
            )
            .put(PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED, config.homeSearchPillEnabled)
            .put(
                PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
                sanitizeOpacity(
                    config.homeSearchPillOpacity,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
                ).toDouble(),
            )
            .put(
                PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
                PrefsContract.encodePackageSet(config.homeWidgetUnblurPackages),
            )
            .put(PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED, config.homeWidgetLabelsEnabled)
            .put(PrefsContract.KEY_HOME_ICON_ENABLED, config.homeIconEnabled)
            .put(PrefsContract.KEY_HOME_DARK_ICONS_ENABLED, config.homeDarkIconsEnabled)
            .put(PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED, config.lockNotifStackEnabled)
            .put(PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED, config.homeFolderBlurEnabled)
            .put(
                PrefsContract.KEY_HOME_FOLDER_OPACITY,
                sanitizeOpacity(config.homeFolderBlurOpacity, PrefsContract.DEFAULT_HOME_FOLDER_OPACITY).toDouble(),
            )
            .put(PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED, config.homeRecentsStackEnabled)
            .put(PrefsContract.KEY_CLOCK_POS_ENABLED, config.clockPosEnabled)
            .put(
                PrefsContract.KEY_CLOCK_POS_X_RATIO,
                sanitizePosRatio(config.clockPosXRatio, allowUnset = false, default = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO).toDouble(),
            )
            .put(
                PrefsContract.KEY_CLOCK_POS_Y_RATIO,
                sanitizePosRatio(config.clockPosYRatio, allowUnset = true, default = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO).toDouble(),
            )
            .put(
                PrefsContract.KEY_CLOCK_POS_SCALE,
                sanitizeClockScale(config.clockPosScale).toDouble(),
            )
            .put(PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED, config.depthWallpaperEnabled)
            .toString()
        return json.toByteArray(StandardCharsets.UTF_8)
    }

    private fun writeAtomicJson(file: AtomicFile, bytes: ByteArray, label: String): Boolean {
        val base = file.baseFile
        runCatching { base.parentFile?.mkdirs() }

        val stream = runCatching { file.startWrite() }.getOrElse { error ->
            Log.w(LOG_TAG, "Failed startWrite on $label (${base.path}): ${error.message}")
            return writeDirectFallback(base, bytes, label)
        }
        val atomicOk = try {
            stream.write(bytes)
            stream.flush()
            runCatching { stream.fd.sync() }
            file.finishWrite(stream)
            base.exists() && base.length() > 0L
        } catch (error: Throwable) {
            runCatching { file.failWrite(stream) }
            Log.w(LOG_TAG, "Failed writing $label (${base.path}): ${error.message}")
            false
        }
        if (atomicOk) return true
        return writeDirectFallback(base, bytes, label)
    }

    private fun writeDirectFallback(base: File, bytes: ByteArray, label: String): Boolean {
        return runCatching {
            base.parentFile?.mkdirs()
            val tmp = File(base.parentFile, "${base.name}.tmp")
            tmp.outputStream().use { out ->
                out.write(bytes)
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(base)) {
                base.writeBytes(bytes)
                runCatching { tmp.delete() }
            }
            base.exists() && base.length() > 0L
        }.onFailure { error ->
            Log.w(LOG_TAG, "Direct fallback write failed on $label (${base.path}): ${error.message}")
        }.getOrDefault(false)
    }

    private fun readStoredConfigFromPrefs(
        prefs: SharedPreferences?,
        source: StoreSource,
    ): StoredConfig? {
        if (prefs == null) return null
        return runCatching {
            val entries = prefs.all
            if (entries.isEmpty()) return@runCatching null
            if (!hasAnyKnownSettingKey(entries)) return@runCatching null

            val revision = entries.safeLong(KEY_CONFIG_REVISION, 0L).coerceAtLeast(0L)
            val config = BlurConfig(
                clockBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_CLOCK_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_ENABLED,
                ),
                clockBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_CLOCK_OPACITY,
                    PrefsContract.DEFAULT_CLOCK_OPACITY,
                ),
                widgetBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_WIDGET_ENABLED,
                ),
                widgetBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_WIDGET_OPACITY,
                ),
                musicBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_MUSIC_ENABLED,
                    PrefsContract.DEFAULT_MUSIC_ENABLED,
                ),
                musicBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_MUSIC_OPACITY,
                    PrefsContract.DEFAULT_MUSIC_OPACITY,
                ),
                notificationBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_NOTIFICATION_ENABLED,
                    PrefsContract.DEFAULT_NOTIFICATION_ENABLED,
                ),
                notificationBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_NOTIFICATION_OPACITY,
                    PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
                ),
                shortcutBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_SHORTCUT_ENABLED,
                    PrefsContract.DEFAULT_SHORTCUT_ENABLED,
                ),
                shortcutBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_SHORTCUT_OPACITY,
                    PrefsContract.DEFAULT_SHORTCUT_OPACITY,
                ),
                clockDateOnTop = entries.safeBoolean(
                    PrefsContract.KEY_CLOCK_DATE_ON_TOP,
                    PrefsContract.DEFAULT_CLOCK_DATE_ON_TOP,
                ),
                homeWidgetBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_WIDGET_ENABLED,
                    PrefsContract.DEFAULT_HOME_WIDGET_ENABLED,
                ),
                homeWidgetBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_HOME_WIDGET_OPACITY,
                    PrefsContract.DEFAULT_HOME_WIDGET_OPACITY,
                ),
                homeDockBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_DOCK_ENABLED,
                    PrefsContract.DEFAULT_HOME_DOCK_ENABLED,
                ),
                homeDockBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_HOME_DOCK_OPACITY,
                    PrefsContract.DEFAULT_HOME_DOCK_OPACITY,
                ),
                homeSearchPillEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_ENABLED,
                ),
                homeSearchPillOpacity = entries.safeFloat(
                    PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
                    PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
                ),
                homeWidgetUnblurPackages = PrefsContract.parsePackageSet(
                    entries.safeString(
                        PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
                        PrefsContract.DEFAULT_HOME_WIDGET_UNBLUR_PACKAGES,
                    ),
                ),
                homeWidgetLabelsEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED,
                    PrefsContract.DEFAULT_HOME_WIDGET_LABELS_ENABLED,
                ),
                homeDarkIconsEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
                    PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED,
                ),
                homeIconEnabled = if (entries.containsKey(PrefsContract.KEY_HOME_ICON_ENABLED)) {
                    entries.safeBoolean(
                        PrefsContract.KEY_HOME_ICON_ENABLED,
                        PrefsContract.DEFAULT_HOME_ICON_ENABLED,
                    )
                } else {
                    entries.safeBoolean(
                        PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
                        PrefsContract.DEFAULT_HOME_DARK_ICONS_ENABLED,
                    )
                },
                lockNotifStackEnabled = entries.safeBoolean(
                    PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED,
                    PrefsContract.DEFAULT_LOCK_NOTIF_STACK_ENABLED,
                ),
                homeFolderBlurEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED,
                    PrefsContract.DEFAULT_HOME_FOLDER_BLUR_ENABLED,
                ),
                homeFolderBlurOpacity = entries.safeFloat(
                    PrefsContract.KEY_HOME_FOLDER_OPACITY,
                    PrefsContract.DEFAULT_HOME_FOLDER_OPACITY,
                ),
                homeRecentsStackEnabled = entries.safeBoolean(
                    PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED,
                    PrefsContract.DEFAULT_HOME_RECENTS_STACK_ENABLED,
                ),
                clockPosEnabled = entries.safeBoolean(
                    PrefsContract.KEY_CLOCK_POS_ENABLED,
                    PrefsContract.DEFAULT_CLOCK_POS_ENABLED,
                ),
                clockPosXRatio = sanitizePosRatio(
                    entries.safeRawFloat(
                        PrefsContract.KEY_CLOCK_POS_X_RATIO,
                        PrefsContract.DEFAULT_CLOCK_POS_X_RATIO,
                    ),
                    allowUnset = false,
                    default = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO,
                ),
                clockPosYRatio = sanitizePosRatio(
                    entries.safeRawFloat(
                        PrefsContract.KEY_CLOCK_POS_Y_RATIO,
                        PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO,
                    ),
                    allowUnset = true,
                    default = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO,
                ),
                clockPosScale = sanitizeClockScale(
                    entries.safeRawFloat(
                        PrefsContract.KEY_CLOCK_POS_SCALE,
                        PrefsContract.DEFAULT_CLOCK_POS_SCALE,
                    ),
                ),
                depthWallpaperEnabled = entries.safeBoolean(
                    PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED,
                    PrefsContract.DEFAULT_DEPTH_WALLPAPER_ENABLED,
                ),
            )
            StoredConfig(config = config, revision = revision, source = source)
        }.onFailure { error ->
            Log.w(LOG_TAG, "Failed reading ${source.name}: ${error.message}")
        }.getOrNull()
    }

    @SuppressLint("ApplySharedPref")
    private fun writeConfigToPrefs(
        prefs: SharedPreferences,
        config: BlurConfig,
        revision: Long,
        label: String,
    ): Boolean {
        return runCatching {
            val committed = prefs.edit()
                .putLong(KEY_CONFIG_REVISION, revision)
                .putBoolean(PrefsContract.KEY_CLOCK_ENABLED, config.clockBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_CLOCK_OPACITY,
                    sanitizeOpacity(config.clockBlurOpacity, PrefsContract.DEFAULT_CLOCK_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_WIDGET_ENABLED, config.widgetBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_WIDGET_OPACITY,
                    sanitizeOpacity(config.widgetBlurOpacity, PrefsContract.DEFAULT_WIDGET_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_MUSIC_ENABLED, config.musicBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_MUSIC_OPACITY,
                    sanitizeOpacity(config.musicBlurOpacity, PrefsContract.DEFAULT_MUSIC_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_NOTIFICATION_ENABLED, config.notificationBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_NOTIFICATION_OPACITY,
                    sanitizeOpacity(
                        config.notificationBlurOpacity,
                        PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
                    ),
                )
                .putBoolean(PrefsContract.KEY_SHORTCUT_ENABLED, config.shortcutBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_SHORTCUT_OPACITY,
                    sanitizeOpacity(config.shortcutBlurOpacity, PrefsContract.DEFAULT_SHORTCUT_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_CLOCK_DATE_ON_TOP, config.clockDateOnTop)
                .putBoolean(PrefsContract.KEY_HOME_WIDGET_ENABLED, config.homeWidgetBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_HOME_WIDGET_OPACITY,
                    sanitizeOpacity(config.homeWidgetBlurOpacity, PrefsContract.DEFAULT_HOME_WIDGET_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_HOME_DOCK_ENABLED, config.homeDockBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_HOME_DOCK_OPACITY,
                    sanitizeOpacity(config.homeDockBlurOpacity, PrefsContract.DEFAULT_HOME_DOCK_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED, config.homeSearchPillEnabled)
                .putFloat(
                    PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
                    sanitizeOpacity(
                        config.homeSearchPillOpacity,
                        PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
                    ),
                )
                .putString(
                    PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
                    PrefsContract.encodePackageSet(config.homeWidgetUnblurPackages),
                )
                .putBoolean(PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED, config.homeWidgetLabelsEnabled)
                .putBoolean(PrefsContract.KEY_HOME_ICON_ENABLED, config.homeIconEnabled)
                .putBoolean(PrefsContract.KEY_HOME_DARK_ICONS_ENABLED, config.homeDarkIconsEnabled)
                .putBoolean(PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED, config.lockNotifStackEnabled)
                .putBoolean(PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED, config.homeFolderBlurEnabled)
                .putFloat(
                    PrefsContract.KEY_HOME_FOLDER_OPACITY,
                    sanitizeOpacity(config.homeFolderBlurOpacity, PrefsContract.DEFAULT_HOME_FOLDER_OPACITY),
                )
                .putBoolean(PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED, config.homeRecentsStackEnabled)
                .putBoolean(PrefsContract.KEY_CLOCK_POS_ENABLED, config.clockPosEnabled)
                .putFloat(
                    PrefsContract.KEY_CLOCK_POS_X_RATIO,
                    sanitizePosRatio(config.clockPosXRatio, allowUnset = false, default = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO),
                )
                .putFloat(
                    PrefsContract.KEY_CLOCK_POS_Y_RATIO,
                    sanitizePosRatio(config.clockPosYRatio, allowUnset = true, default = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO),
                )
                .putFloat(
                    PrefsContract.KEY_CLOCK_POS_SCALE,
                    sanitizeClockScale(config.clockPosScale),
                )
                .putBoolean(PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED, config.depthWallpaperEnabled)
                .commit()
            if (!committed) {
                Log.w(LOG_TAG, "SharedPreferences commit() returned false for $label")
            }
            committed
        }.onFailure { error ->
            Log.w(LOG_TAG, "SharedPreferences commit() failed for $label: ${error.message}")
        }.getOrDefault(false)
    }

    private fun readAllStores(): List<StoredConfig> {
        val candidates = ArrayList<StoredConfig>(4)
        readAtomicJson(primaryConfigFile, StoreSource.FILES_JSON)?.let(candidates::add)
        readAtomicJson(backupConfigFile, StoreSource.NO_BACKUP_JSON)?.let(candidates::add)

        val localPrefs = runCatching { openLocalPrefs() }.getOrNull()
        readStoredConfigFromPrefs(localPrefs, StoreSource.LOCAL_PREFS)?.let(candidates::add)

        val worldPrefs = openWorldReadablePrefsOrNull()
        val worldCandidate = readStoredConfigFromPrefs(worldPrefs, StoreSource.WORLD_PREFS)
        if (worldCandidate != null) {
            candidates.add(worldCandidate)
        } else {
            val legacyPrivate = openLegacyPrivatePrefsOrNull()
            readStoredConfigFromPrefs(legacyPrivate, StoreSource.WORLD_PREFS)?.let(candidates::add)
        }
        return candidates
    }

    private fun selectLatest(candidates: List<StoredConfig>): StoredConfig? {
        return candidates.maxWithOrNull(
            compareBy<StoredConfig> { it.revision }
                .thenBy { it.source.priority },
        )
    }

    /**
     * Synchronous self-hook check only. Do NOT infer activation from MODE_WORLD_READABLE because
     * LSPosed forks may allow New XSharedPreferences even when the module is disabled.
     */
    fun isModuleActive(): Boolean = ModuleActivationBridge.isSelfHooked()

    /**
     * Rootless activation check: verifies either a self-hook in this process or a live response
     * from our persistent receiver installed inside com.android.systemui.
     */
    suspend fun probeModuleActiveWithoutRoot(): Boolean {
        if (ModuleActivationBridge.isSelfHooked()) return true
        return pingSystemUiHook()
    }

    private suspend fun pingSystemUiHook(): Boolean = withTimeoutOrNull(PING_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            val settled = AtomicBoolean(false)
            val resultReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (settled.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(resultCode == Activity.RESULT_OK)
                    }
                }
            }
            val intent = Intent(PrefsContract.ACTION_STATUS_PING).apply {
                setPackage(PrefsContract.SYSTEMUI_PACKAGE)
            }
            try {
                appContext.sendOrderedBroadcast(
                    intent,
                    null,
                    resultReceiver,
                    Handler(Looper.getMainLooper()),
                    Activity.RESULT_CANCELED,
                    null,
                    null,
                )
            } catch (_: Throwable) {
                if (settled.compareAndSet(false, true) && cont.isActive) {
                    cont.resume(false)
                }
            }
        }
    } ?: false

    suspend fun detectEnvironment(): EnvironmentInfo = EnvironmentDetector.detect(appContext)

    suspend fun restartSystemUi(): Boolean = EnvironmentDetector.restartSystemUi()

    suspend fun applyTargetRestarts(
        restartSystemUi: Boolean,
        forceStopHome: Boolean,
    ): Boolean = EnvironmentDetector.applyTargetRestarts(
        restartSystemUi = restartSystemUi,
        forceStopHome = forceStopHome,
    )

    fun loadConfig(healStaleStores: Boolean = true): BlurConfig = synchronized(CONFIG_LOCK) {
        val candidates = readAllStores()
        val winner = selectLatest(candidates)
        if (winner == null) {
            // Only fall back to in-memory copy if a write in this process failed to persist anywhere.
            val fallback = if (lastWriteFailedToPersist) lastInMemoryConfig else null
            return@synchronized fallback ?: BlurConfig()
        }

        val effectiveRevision = if (winner.revision > 0L) winner.revision else 1L
        if (healStaleStores) {
            val staleOrMissing = candidates.size < 4 || candidates.any { it.revision < effectiveRevision }
            if (staleOrMissing) {
                val payload = serializeConfig(winner.config, effectiveRevision)
                val primaryState = candidates.firstOrNull { it.source == StoreSource.FILES_JSON }
                if (primaryState == null || primaryState.revision < effectiveRevision) {
                    writeAtomicJson(primaryConfigFile, payload, StoreSource.FILES_JSON.name)
                }
                val backupState = candidates.firstOrNull { it.source == StoreSource.NO_BACKUP_JSON }
                if (backupState == null || backupState.revision < effectiveRevision) {
                    writeAtomicJson(backupConfigFile, payload, StoreSource.NO_BACKUP_JSON.name)
                }
                val localState = candidates.firstOrNull { it.source == StoreSource.LOCAL_PREFS }
                if (localState == null || localState.revision < effectiveRevision) {
                    runCatching { openLocalPrefs() }.getOrNull()?.let { prefs ->
                        writeConfigToPrefs(prefs, winner.config, effectiveRevision, StoreSource.LOCAL_PREFS.name)
                    }
                }
                val worldState = candidates.firstOrNull { it.source == StoreSource.WORLD_PREFS }
                if (worldState == null || worldState.revision < effectiveRevision) {
                    openWorldReadablePrefsOrNull()?.let { prefs ->
                        writeConfigToPrefs(prefs, winner.config, effectiveRevision, StoreSource.WORLD_PREFS.name)
                    }
                }
            }
        }

        if (effectiveRevision > lastKnownRevision) {
            lastKnownRevision = effectiveRevision
        }
        lastInMemoryConfig = winner.config
        lastWriteFailedToPersist = false
        winner.config
    }

    fun saveConfig(config: BlurConfig) = synchronized(CONFIG_LOCK) {
        val sanitized = config.sanitized()
        val maxDiskRevision = readAllStores().maxOfOrNull { it.revision } ?: 0L
        val nextRevision = maxOf(maxDiskRevision, lastKnownRevision) + 1L
        val payload = serializeConfig(sanitized, nextRevision)

        // 1. Authoritative durable storage (bypasses SharedPreferences hooks/caches completely).
        val filesOk = writeAtomicJson(primaryConfigFile, payload, StoreSource.FILES_JSON.name)

        // 2. Redundant file in noBackupFilesDir (isolated from backup/restore and Xposed hooks).
        val backupOk = writeAtomicJson(backupConfigFile, payload, StoreSource.NO_BACKUP_JSON.name)

        // 3. Mirror to MODE_PRIVATE prefs.
        val localOk = runCatching { openLocalPrefs() }.getOrNull()?.let { localPrefs ->
            writeConfigToPrefs(localPrefs, sanitized, nextRevision, StoreSource.LOCAL_PREFS.name)
        } ?: false

        // 4. Mirror to MODE_WORLD_READABLE prefs for XSharedPreferences when available.
        val worldOk = openWorldReadablePrefsOrNull()?.let { worldPrefs ->
            writeConfigToPrefs(worldPrefs, sanitized, nextRevision, StoreSource.WORLD_PREFS.name)
        } ?: false

        val anyOk = filesOk || backupOk || localOk || worldOk
        lastKnownRevision = nextRevision
        lastInMemoryConfig = sanitized
        lastWriteFailedToPersist = !anyOk

        if (!anyOk) {
            Log.e(LOG_TAG, "All settings stores failed for rev=$nextRevision")
        } else if (!filesOk || !backupOk || !localOk) {
            Log.w(
                LOG_TAG,
                "Partial settings save rev=$nextRevision (files=$filesOk, noBackup=$backupOk, local=$localOk, world=$worldOk)",
            )
        }

        // 5. Notify hooked processes to reload config. No sensitive data is sent in extras.
        listOf(
            PrefsContract.SYSTEMUI_PACKAGE,
            PrefsContract.CLOCKPACK_PACKAGE,
            PrefsContract.HOME_PACKAGE,
        ).forEach { targetPkg ->
            val intent = Intent(PrefsContract.ACTION_PREFS_UPDATED).apply {
                setPackage(targetPkg)
            }
            runCatching { appContext.sendBroadcast(intent) }
        }
    }

    fun launchClockPositionEditor() {
        val intent = Intent(PrefsContract.ACTION_OPEN_CLOCK_POS_EDITOR).apply {
            setPackage(PrefsContract.SYSTEMUI_PACKAGE)
        }
        runCatching { appContext.sendBroadcast(intent) }
    }

    private fun BlurConfig.sanitized(): BlurConfig = BlurConfig(
        clockBlurEnabled = clockBlurEnabled,
        clockBlurOpacity = sanitizeOpacity(clockBlurOpacity, PrefsContract.DEFAULT_CLOCK_OPACITY),
        widgetBlurEnabled = widgetBlurEnabled,
        widgetBlurOpacity = sanitizeOpacity(widgetBlurOpacity, PrefsContract.DEFAULT_WIDGET_OPACITY),
        musicBlurEnabled = musicBlurEnabled,
        musicBlurOpacity = sanitizeOpacity(musicBlurOpacity, PrefsContract.DEFAULT_MUSIC_OPACITY),
        notificationBlurEnabled = notificationBlurEnabled,
        notificationBlurOpacity = sanitizeOpacity(
            notificationBlurOpacity,
            PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
        ),
        shortcutBlurEnabled = shortcutBlurEnabled,
        shortcutBlurOpacity = sanitizeOpacity(shortcutBlurOpacity, PrefsContract.DEFAULT_SHORTCUT_OPACITY),
        clockDateOnTop = clockDateOnTop,
        homeWidgetBlurEnabled = homeWidgetBlurEnabled,
        homeWidgetBlurOpacity = sanitizeOpacity(homeWidgetBlurOpacity, PrefsContract.DEFAULT_HOME_WIDGET_OPACITY),
        homeDockBlurEnabled = homeDockBlurEnabled,
        homeDockBlurOpacity = sanitizeOpacity(homeDockBlurOpacity, PrefsContract.DEFAULT_HOME_DOCK_OPACITY),
        homeSearchPillEnabled = homeSearchPillEnabled,
        homeSearchPillOpacity = sanitizeOpacity(
            homeSearchPillOpacity,
            PrefsContract.DEFAULT_HOME_SEARCH_PILL_OPACITY,
        ),
        homeWidgetUnblurPackages = homeWidgetUnblurPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSortedSet(),
        homeWidgetLabelsEnabled = homeWidgetLabelsEnabled,
        homeIconEnabled = homeIconEnabled,
        homeDarkIconsEnabled = homeDarkIconsEnabled,
        lockNotifStackEnabled = lockNotifStackEnabled,
        homeFolderBlurEnabled = homeFolderBlurEnabled,
        homeFolderBlurOpacity = sanitizeOpacity(homeFolderBlurOpacity, PrefsContract.DEFAULT_HOME_FOLDER_OPACITY),
        homeRecentsStackEnabled = homeRecentsStackEnabled,
        clockPosEnabled = clockPosEnabled,
        clockPosXRatio = sanitizePosRatio(clockPosXRatio, allowUnset = false, default = PrefsContract.DEFAULT_CLOCK_POS_X_RATIO),
        clockPosYRatio = sanitizePosRatio(clockPosYRatio, allowUnset = true, default = PrefsContract.DEFAULT_CLOCK_POS_Y_RATIO),
        clockPosScale = sanitizeClockScale(clockPosScale),
        depthWallpaperEnabled = depthWallpaperEnabled,
    )

    private fun sanitizeClockScale(raw: Float): Float {
        if (!raw.isFinite()) return PrefsContract.DEFAULT_CLOCK_POS_SCALE
        return raw.coerceIn(PrefsContract.MIN_CLOCK_POS_SCALE, PrefsContract.MAX_CLOCK_POS_SCALE)
    }

    private fun sanitizeOpacity(value: Float, default: Float): Float {
        return if (value.isFinite()) value.coerceIn(0f, 1f) else default
    }

    private fun sanitizePosRatio(value: Float, allowUnset: Boolean, default: Float): Float {
        if (!value.isFinite()) return default
        if (allowUnset && value < 0f) return -1f
        return value.coerceIn(0f, 1f)
    }

    private fun hasAnyKnownSettingKey(entries: Map<String, *>): Boolean {
        return KNOWN_KEYS.any { entries.containsKey(it) }
    }

    private fun JSONObject.safeBoolean(key: String, default: Boolean): Boolean {
        if (!has(key) || isNull(key)) return default
        return when (val value = opt(key)) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> default
            }
            else -> default
        }
    }

    private fun JSONObject.safeFloat(key: String, default: Float): Float {
        return sanitizeOpacity(safeRawFloat(key, default), default)
    }

    private fun JSONObject.safeRawFloat(key: String, default: Float): Float {
        if (!has(key) || isNull(key)) return default
        return when (val value = opt(key)) {
            is Number -> value.toFloat()
            is String -> value.trim().toFloatOrNull() ?: default
            else -> default
        }
    }

    private fun JSONObject.safeLong(key: String, default: Long): Long {
        if (!has(key) || isNull(key)) return default
        return when (val value = opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull() ?: default
            else -> default
        }
    }

    private fun JSONObject.safeString(key: String, default: String): String {
        if (!has(key) || isNull(key)) return default
        return when (val value = opt(key)) {
            is String -> value
            else -> default
        }
    }

    private fun Map<String, *>.safeBoolean(key: String, default: Boolean): Boolean {
        return when (val value = this[key]) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> default
            }
            else -> default
        }
    }

    private fun Map<String, *>.safeFloat(key: String, default: Float): Float {
        return sanitizeOpacity(safeRawFloat(key, default), default)
    }

    private fun Map<String, *>.safeRawFloat(key: String, default: Float): Float {
        return when (val value = this[key]) {
            is Number -> value.toFloat()
            is String -> value.trim().toFloatOrNull() ?: default
            else -> default
        }
    }

    private fun Map<String, *>.safeLong(key: String, default: Long): Long {
        return when (val value = this[key]) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull() ?: default
            else -> default
        }
    }

    private fun Map<String, *>.safeString(key: String, default: String): String {
        return when (val value = this[key]) {
            is String -> value
            else -> default
        }
    }

    companion object {
        private const val LOG_TAG = "LockBlur"
        private const val CONFIG_FILE_NAME = "lockextension_config.json"
        private const val LOCAL_PREFS_NAME = "lockextension_local_config"
        private const val KEY_CONFIG_REVISION = "config_revision"
        private const val PING_TIMEOUT_MS = 1_500L

        private val KNOWN_KEYS = setOf(
            KEY_CONFIG_REVISION,
            PrefsContract.KEY_CLOCK_ENABLED,
            PrefsContract.KEY_CLOCK_OPACITY,
            PrefsContract.KEY_WIDGET_ENABLED,
            PrefsContract.KEY_WIDGET_OPACITY,
            PrefsContract.KEY_MUSIC_ENABLED,
            PrefsContract.KEY_MUSIC_OPACITY,
            PrefsContract.KEY_NOTIFICATION_ENABLED,
            PrefsContract.KEY_NOTIFICATION_OPACITY,
            PrefsContract.KEY_SHORTCUT_ENABLED,
            PrefsContract.KEY_SHORTCUT_OPACITY,
            PrefsContract.KEY_CLOCK_DATE_ON_TOP,
            PrefsContract.KEY_HOME_WIDGET_ENABLED,
            PrefsContract.KEY_HOME_WIDGET_OPACITY,
            PrefsContract.KEY_HOME_DOCK_ENABLED,
            PrefsContract.KEY_HOME_DOCK_OPACITY,
            PrefsContract.KEY_HOME_SEARCH_PILL_ENABLED,
            PrefsContract.KEY_HOME_SEARCH_PILL_OPACITY,
            PrefsContract.KEY_HOME_WIDGET_UNBLUR_PACKAGES,
            PrefsContract.KEY_HOME_WIDGET_LABELS_ENABLED,
            PrefsContract.KEY_HOME_ICON_ENABLED,
            PrefsContract.KEY_HOME_DARK_ICONS_ENABLED,
            PrefsContract.KEY_LOCK_NOTIF_STACK_ENABLED,
            PrefsContract.KEY_HOME_FOLDER_BLUR_ENABLED,
            PrefsContract.KEY_HOME_FOLDER_OPACITY,
            PrefsContract.KEY_HOME_RECENTS_STACK_ENABLED,
            PrefsContract.KEY_CLOCK_POS_ENABLED,
            PrefsContract.KEY_CLOCK_POS_X_RATIO,
            PrefsContract.KEY_CLOCK_POS_Y_RATIO,
            PrefsContract.KEY_CLOCK_POS_SCALE,
            PrefsContract.KEY_DEPTH_WALLPAPER_ENABLED,
        )

        private val CONFIG_LOCK = Any()

        @Volatile
        private var lastKnownRevision: Long = 0L

        @Volatile
        private var lastInMemoryConfig: BlurConfig? = null

        @Volatile
        private var lastWriteFailedToPersist: Boolean = false
    }
}
