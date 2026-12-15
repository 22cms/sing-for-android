package org.francasio.sing.lyrics

import androidx.annotation.StringRes
import org.francasio.sing.R

/**
 * A place the player can take timed lyrics from.
 *
 * The declaration order is the order of the card, from the source most likely to give good
 * word timing to the one least likely. Apple Music, which is already on the device, comes
 * first.
 */
enum class LyricsSource(
    val key: String,
    val label: String,
    @StringRes val description: Int
) {
    APPLE_MUSIC("apple", "Apple Music", R.string.lyrics_source_desc_apple),
    SPICY_LYRICS("spicy", "Spicy Lyrics", R.string.lyrics_source_desc_spicy),
    UNISON("unison", "Unison", R.string.lyrics_source_desc_unison),
    LRC_RED("lrcred", "lrc.red", R.string.lyrics_source_desc_lrcred),
    LYRICS_PLUS("lyricsplus", "LyricsPlus", R.string.lyrics_source_desc_lyricsplus),
    LRC_MUX("lrcmux", "LRCMux", R.string.lyrics_source_desc_lrcmux),
    NETEASE("netease", "NetEase", R.string.lyrics_source_desc_netease),
    KUWO("kuwo", "Kuwo", R.string.lyrics_source_desc_kuwo),
    LRCLIB("lrclib", "LRCLIB", R.string.lyrics_source_desc_lrclib),
    AMLL_TTML("amll", "AMLL TTML DB", R.string.lyrics_source_desc_amll),
    BETTER_LYRICS("betterlyrics", "BetterLyrics", R.string.lyrics_source_desc_betterlyrics);

    /** True for every source that is fetched over the network instead of Apple's own API. */
    val isRemote: Boolean get() = this != APPLE_MUSIC

    companion object {
        /** The source with this key, or null when no source has it (e.g. a removed one). */
        fun known(key: String?): LyricsSource? = entries.firstOrNull { it.key == key }

        fun fromKey(key: String?): LyricsSource = known(key) ?: APPLE_MUSIC
    }
}
