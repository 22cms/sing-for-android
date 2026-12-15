package org.francasio.sing.ui

import android.app.Activity
import org.francasio.sing.lyrics.LyricsSource
import org.francasio.sing.lyrics.LyricsSourceStore
import org.francasio.sing.ui.theme.AppleMusicSingTheme

/**
 * Opens the "Lyrics source" card above the player.
 *
 * The card is a Compose bottom sheet drawn inside the host window (see [HostComposeHost]), so
 * it follows the theme of the Sing for Android update card.
 */
class LyricsSourceCard(
    moduleApkPath: () -> String?,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private val host = HostComposeHost(moduleApkPath, logInfo, logError)

    fun show(
        activity: Activity,
        selected: LyricsSource,
        failures: Map<LyricsSource, LyricsSourceStore.Failure>,
        /** The lyrics on screen carry a translation, so the button undoes it. */
        translated: Boolean,
        /** The user turned lyrics translation on in Settings. */
        canTranslate: Boolean,
        onTranslate: ((Boolean) -> Unit) -> Unit,
        onSelect: (LyricsSource, (LyricsSourceStore.Failure?) -> Unit) -> Unit,
        onRefresh: ((Boolean) -> Unit) -> Unit
    ) {
        host.show(activity) {
            AppleMusicSingTheme(darkTheme = true, dynamicColor = false) {
                LyricsSourceSheet(
                    selected = selected,
                    failures = failures,
                    translated = translated,
                    canTranslate = canTranslate,
                    onTranslate = onTranslate,
                    onSelect = onSelect,
                    onRefresh = onRefresh,
                    onDismiss = { host.dismiss() }
                )
            }
        }
    }
}
