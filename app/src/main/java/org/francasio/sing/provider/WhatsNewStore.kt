package org.francasio.sing.provider

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import org.francasio.sing.ui.WhatsNewRelease

/**
 * Cross-process reader/writer for the "What's new" release marker.
 *
 * The Sing app reads and writes the preference directly; Apple Music reaches this
 * state through [SingSettingsProvider] because the two apps do not share a data dir.
 */
internal object WhatsNewStore {
    const val ACTION_WHATS_NEW_DISMISSED = "org.francasio.sing.WHATS_NEW_DISMISSED"
    const val ACTION_QUERY_WHATS_NEW = "org.francasio.sing.QUERY_WHATS_NEW"
    const val ACTION_WHATS_NEW_SEEN = "org.francasio.sing.WHATS_NEW_SEEN"
    private const val TARGET_PACKAGE = "com.apple.android.music"

    data class LaunchState(
        val isUpdated: Boolean,
        val shouldShow: Boolean
    )

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(WhatsNewRelease.PREFS_NAME, Context.MODE_PRIVATE)

    fun isSeen(context: Context): Boolean =
        prefs(context).getString(WhatsNewRelease.KEY_LAST_SEEN_RELEASE, null) ==
            WhatsNewRelease.RELEASE_MARKER

    /** Mirrors the Sing app's launch check and advances the marker for fresh/minor installs. */
    fun evaluateLaunch(context: Context, force: Boolean): LaunchState {
        val packageInfo = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (_: Throwable) {
            null
        }
        val firstInstallTime = packageInfo?.firstInstallTime ?: 0L
        val lastUpdateTime = packageInfo?.lastUpdateTime ?: 0L
        val prefs = prefs(context)
        val lastSeenRelease = prefs.getString(WhatsNewRelease.KEY_LAST_SEEN_RELEASE, null)
        val isUpdated = WhatsNewRelease.isAppUpdated(
            lastSeenRelease,
            firstInstallTime,
            lastUpdateTime
        )
        val shouldShowNormally = WhatsNewRelease.shouldShow(
            lastSeenRelease,
            firstInstallTime,
            lastUpdateTime,
            isMinorUpdate = IS_MINOR_UPDATE
        )
        if (WhatsNewRelease.shouldMarkSeenOnLaunch(shouldShowNormally, isUpdated, lastSeenRelease)) {
            prefs.edit()
                .putString(WhatsNewRelease.KEY_LAST_SEEN_RELEASE, WhatsNewRelease.RELEASE_MARKER)
                .apply()
        }
        val shouldShow = WhatsNewRelease.shouldShow(
            lastSeenRelease,
            firstInstallTime,
            lastUpdateTime,
            isMinorUpdate = IS_MINOR_UPDATE,
            force = force
        )
        return LaunchState(isUpdated = isUpdated, shouldShow = shouldShow)
    }

    fun markSeen(context: Context) {
        val prefs = prefs(context)
        if (prefs.getString(WhatsNewRelease.KEY_LAST_SEEN_RELEASE, null) !=
            WhatsNewRelease.RELEASE_MARKER
        ) {
            prefs.edit()
                .putString(WhatsNewRelease.KEY_LAST_SEEN_RELEASE, WhatsNewRelease.RELEASE_MARKER)
                .apply()
        }
        try {
            context.sendBroadcast(
                Intent(ACTION_WHATS_NEW_DISMISSED).setPackage(TARGET_PACKAGE)
            )
        } catch (_: Throwable) {
        }
    }

    fun registerSeenListener(
        context: Context,
        onSeen: () -> Unit
    ): SharedPreferences.OnSharedPreferenceChangeListener {
        val prefs = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            if (key == WhatsNewRelease.KEY_LAST_SEEN_RELEASE &&
                sharedPreferences.getString(key, null) == WhatsNewRelease.RELEASE_MARKER
            ) {
                onSeen()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun unregisterSeenListener(
        context: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        prefs(context).unregisterOnSharedPreferenceChangeListener(listener)
    }
}
