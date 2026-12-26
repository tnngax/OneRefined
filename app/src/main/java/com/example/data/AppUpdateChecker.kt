package com.example.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

sealed interface UpdateCheckResult {
    data class UpdateAvailable(
        val latestVersion: String,
        val releaseUrl: String,
    ) : UpdateCheckResult

    data class UpToDate(
        val latestVersion: String?,
    ) : UpdateCheckResult

    data object NoConnection : UpdateCheckResult
}

internal object AppUpdateChecker {
    const val REPO_OWNER = "tnngax"
    const val REPO_NAME = "OneRefined"
    const val REPO_URL = "https://github.com/$REPO_OWNER/$REPO_NAME"
    const val RELEASES_PAGE_URL = "$REPO_URL/releases/latest"
    const val LATEST_RELEASE_API_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases/latest"

    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 8_000

    private val _latestResult = MutableStateFlow<UpdateCheckResult?>(null)
    val latestResult: StateFlow<UpdateCheckResult?> = _latestResult.asStateFlow()

    val hasUpdateAvailable: Boolean
        get() = _latestResult.value is UpdateCheckResult.UpdateAvailable

    internal fun setLatestResultForTests(result: UpdateCheckResult?) {
        _latestResult.value = result
    }

    fun isNetworkAvailable(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun checkForUpdates(
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val url = URL(LATEST_RELEASE_API_URL)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                setRequestProperty("User-Agent", "$REPO_NAME/$currentVersion")
            }

            val result = when (connection.responseCode) {
                HttpURLConnection.HTTP_OK -> {
                    val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    parseLatestReleaseJson(body, currentVersion)
                }
                HttpURLConnection.HTTP_NOT_FOUND -> UpdateCheckResult.UpToDate(latestVersion = null)
                else -> UpdateCheckResult.NoConnection
            }
            if (result !is UpdateCheckResult.NoConnection || _latestResult.value == null) {
                _latestResult.value = result
            }
            result
        } catch (_: IOException) {
            if (_latestResult.value == null) {
                _latestResult.value = UpdateCheckResult.NoConnection
            }
            UpdateCheckResult.NoConnection
        } catch (_: Exception) {
            if (_latestResult.value == null) {
                _latestResult.value = UpdateCheckResult.NoConnection
            }
            UpdateCheckResult.NoConnection
        } finally {
            connection?.disconnect()
        }
    }

    internal fun parseLatestReleaseJson(
        jsonBody: String,
        currentVersion: String,
    ): UpdateCheckResult {
        val json = runCatching { JSONObject(jsonBody) }.getOrNull() ?: return UpdateCheckResult.NoConnection
        val rawTag = json.optString("tag_name").trim()
        val rawName = json.optString("name").trim()
        val latestVersion = rawTag.ifEmpty { rawName }
        if (latestVersion.isEmpty()) return UpdateCheckResult.UpToDate(latestVersion = null)

        val comparison = compareVersions(latestVersion, currentVersion)
            ?: return UpdateCheckResult.UpToDate(latestVersion = null)

        return if (comparison > 0) {
            val rawUrl = json.optString("html_url").trim()
            val safeUrl = if (rawUrl.startsWith("https://github.com/")) {
                rawUrl
            } else {
                RELEASES_PAGE_URL
            }
            UpdateCheckResult.UpdateAvailable(
                latestVersion = latestVersion,
                releaseUrl = safeUrl,
            )
        } else {
            UpdateCheckResult.UpToDate(latestVersion = latestVersion)
        }
    }

    internal fun parseVersionParts(raw: String?): List<Int>? {
        if (raw.isNullOrBlank()) return null
        var cleaned = raw.trim()
        if (cleaned.startsWith('v') || cleaned.startsWith('V')) {
            cleaned = cleaned.substring(1).trim()
        }
        val suffixIndex = cleaned.indexOfAny(charArrayOf('-', '+'))
        if (suffixIndex >= 0) {
            cleaned = cleaned.substring(0, suffixIndex).trim()
        }
        if (cleaned.isEmpty()) return null

        val tokens = cleaned.split('.')
        val parts = ArrayList<Int>(tokens.size)
        for (token in tokens) {
            if (token.isEmpty()) return null
            val number = token.toIntOrNull() ?: return null
            if (number < 0) return null
            parts.add(number)
        }
        return parts
    }

    /**
     * Compares version tags like "v1", "v2", "v2.5", "v2.10", "v3.0" numerically.
     * Missing trailing segments are treated as 0 (so "v3" == "v3.0").
     * Returns null if either version cannot be parsed.
     */
    internal fun compareVersions(left: String?, right: String?): Int? {
        val leftParts = parseVersionParts(left) ?: return null
        val rightParts = parseVersionParts(right) ?: return null
        val maxLen = maxOf(leftParts.size, rightParts.size)
        for (i in 0 until maxLen) {
            val l = leftParts.getOrElse(i) { 0 }
            val r = rightParts.getOrElse(i) { 0 }
            if (l != r) return l.compareTo(r)
        }
        return 0
    }
}
