package org.francasio.sing.lyrics

import org.francasio.sing.util.ReflectionUtils

/**
 * Everything a provider needs to find one track, read from the host `PlaybackItem`
 * without binding to its (possibly obfuscated) class.
 */
data class LyricsQuery(
    /** Stable cache key: the Apple track id when there is one. */
    val key: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Long,
    val appleId: String?
) {
    val durationSeconds: Int get() = (durationMs / 1000L).toInt()

    companion object {
        fun from(item: Any?): LyricsQuery? {
            if (item == null) return null

            fun text(vararg names: String): String? {
                for (name in names) {
                    val value = try {
                        ReflectionUtils.callMethod(item, name)
                    } catch (_: Throwable) {
                        null
                    }
                    if (value is String && value.isNotBlank()) return value
                }
                return null
            }

            val title = text("getNowPlayingTitle", "getTitle") ?: return null
            val artist = text("getArtistName", "getNowPlayingSubtitle") ?: ""
            val album = text("getCollectionName")
            val durationMs = try {
                (ReflectionUtils.callMethod(item, "getPlaybackDuration") as? Number)?.toLong() ?: 0L
            } catch (_: Throwable) {
                0L
            }
            val id = try {
                (ReflectionUtils.callMethod(item, "getId") as? String)?.takeIf { it.isNotBlank() }
            } catch (_: Throwable) {
                null
            }
            return LyricsQuery(
                key = id ?: "${artist.lowercase()}|${title.lowercase()}",
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                appleId = id
            )
        }
    }
}
