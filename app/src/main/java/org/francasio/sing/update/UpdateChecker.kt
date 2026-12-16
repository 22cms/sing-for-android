package org.francasio.sing.update

import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import org.francasio.sing.util.HttpFetch
import org.json.JSONObject

data class UpdateInfo(
    val currentVersion: String,
    val availableVersion: String,
    val releaseNotes: String,
    val releaseUrl: String,
    val tagName: String
)

object UpdateChecker {
    private const val TAG = "SingUpdateChecker"
    private const val PRODUCTION_URL =
        "https://api.github.com/repos/22cms/sing-for-android/releases/latest"
    private const val DEBUG_URL = "http://localhost:18200/latest.json"
    private const val REPO_PATH_PREFIX = "/22cms/sing-for-android/"
    private const val PREFS_NAME = "update_checker"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_CACHED_RESPONSE = "cached_response"
    private const val KEY_DEFERRED_TAG = "deferred_tag"
    private const val KEY_DEFERRED_UNTIL = "deferred_until"
    private const val CACHE_DURATION_MS = 12L * 60L * 60L * 1000L
    private const val DEFER_DURATION_MS = 24L * 60L * 60L * 1000L

    fun check(context: Context, currentVersion: String, forceDebug: Boolean = false): UpdateInfo? {
        val debug = forceDebug || (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val cached = prefs.getString(KEY_CACHED_RESPONSE, null)
        val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0L)

        val json = if (debug) {
            fetch(DEBUG_URL) ?: return null
        } else if (cached != null && now - lastCheck < CACHE_DURATION_MS) {
            cached
        } else {
            fetch(PRODUCTION_URL)?.also { response ->
                prefs.edit()
                    .putString(KEY_CACHED_RESPONSE, response)
                    .putLong(KEY_LAST_CHECK, now)
                    .apply()
            } ?: cached ?: return null
        }

        val release = parseRelease(json, currentVersion) ?: return null
        val deferred = !debug && prefs.getString(KEY_DEFERRED_TAG, null) == release.tagName &&
            now < prefs.getLong(KEY_DEFERRED_UNTIL, 0L)
        return if (deferred) null else release
    }

    fun defer(context: Context, tagName: String, forceDebug: Boolean = false) {
        if (forceDebug || (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEFERRED_TAG, tagName)
            .putLong(KEY_DEFERRED_UNTIL, System.currentTimeMillis() + DEFER_DURATION_MS)
            .apply()
    }

    internal fun parseRelease(json: String, currentVersion: String): UpdateInfo? {
        return try {
            val root = JSONObject(json)
            if (root.optBoolean("draft") || root.optBoolean("prerelease")) return null
            val tag = root.optString("tag_name")
            val availableVersion = normalizeVersion(tag) ?: return null
            val normalizedCurrent = normalizeVersion(currentVersion) ?: return null
            if (compareVersions(availableVersion, normalizedCurrent) <= 0) return null
            val releaseUrl = root.optString("html_url").trim()
            if (!isAllowedReleaseUrl(releaseUrl)) return null
            UpdateInfo(
                currentVersion = normalizedCurrent,
                availableVersion = availableVersion,
                releaseNotes = root.optString("body").trim().ifBlank { "No release notes were provided." },
                releaseUrl = releaseUrl,
                tagName = tag
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Invalid release response: ${t.message}")
            null
        }
    }

    private fun isAllowedReleaseUrl(url: String): Boolean = try {
        val uri = java.net.URI(url)
        uri.isAbsolute &&
            uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("github.com", ignoreCase = true) &&
            uri.rawUserInfo == null &&
            (uri.port == -1 || uri.port == 443) &&
            uri.path?.startsWith(REPO_PATH_PREFIX, ignoreCase = true) == true
    } catch (_: Throwable) {
        false
    }

    internal fun normalizeVersion(value: String): String? =
        org.francasio.sing.util.VersionUtils.normalizeStable(value)

    internal fun compareVersions(left: String, right: String): Int =
        org.francasio.sing.util.VersionUtils.compareVersions(left, right)

    private fun fetch(endpoint: String): String? {
        return try {
            val response = HttpFetch.execute(
                HttpFetch.Request(
                    url = endpoint,
                    method = "GET",
                    connectTimeoutMs = 5_000,
                    readTimeoutMs = 8_000,
                    headers = mapOf(
                        "Accept" to "application/vnd.github+json",
                        "X-GitHub-Api-Version" to "2022-11-28",
                        "User-Agent" to "Sing-for-Android"
                    ),
                    drainErrorStream = false
                )
            )
            if (!response.isSuccessful) {
                Log.w(TAG, "Update endpoint returned HTTP ${response.status}")
                null
            } else {
                response.text(Charsets.UTF_8)
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Update check unavailable: ${t.message}")
            null
        }
    }
}
