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
    val durationSeconds: Int
        get() = (durationMs.coerceAtLeast(0L) / 1000L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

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
                    if (value is String) {
                        val trimmed = value.trim()
                        if (trimmed.isNotEmpty()) return trimmed
                    }
                }
                return null
            }

            val title = text("getNowPlayingTitle", "getTitle") ?: return null
            val artist = text("getArtistName", "getNowPlayingSubtitle") ?: ""
            val album = text("getCollectionName")
            val durationMs = try {
                val value = ReflectionUtils.callMethod(item, "getPlaybackDuration") as? Number
                value?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }?.toLong() ?: 0L
            } catch (_: Throwable) {
                0L
            }
            val id = try {
                when (val value = ReflectionUtils.callMethod(item, "getId")) {
                    is String -> value.trim().takeIf { it.isNotEmpty() }
                    is Number -> value.toString()
                    else -> null
                }
            } catch (_: Throwable) {
                null
            }
            return LyricsQuery(
                key = id ?: fallbackKey(artist, title),
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
                appleId = id
            )
        }

        /** Length-prefixed so names containing the separator cannot collide. */
        private fun fallbackKey(artist: String, title: String): String {
            val normalizedArtist = artist.lowercase()
            val normalizedTitle = title.lowercase()
            return "${normalizedArtist.length}:$normalizedArtist|" +
                "${normalizedTitle.length}:$normalizedTitle"
        }
    }
}
