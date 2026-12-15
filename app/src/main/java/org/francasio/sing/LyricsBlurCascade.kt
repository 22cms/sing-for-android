package org.francasio.sing

import kotlin.math.abs
import kotlin.math.min

/** One inactive line's look: how far it is blurred. */
internal data class LyricsLineLook(val blur: Float)

/**
 * Port of Spicy Lyrics' inactive-line look. Every line past the active one is blurred by its
 * distance from it. Distances count lyric rows, not adapter positions, so credits and the
 * instrumental dots never add a step.
 */
internal object LyricsBlurCascade {
    /** Blur a line gains per row of distance, doubled from the reference 1.25 px. */
    const val BLUR_MULTIPLIER = 2.5f

    /** The reference cap: 5 rows of distance plus a hair (13.6625 px at doubled strength). */
    const val MAX_BLUR = BLUR_MULTIPLIER * 5f + BLUR_MULTIPLIER * 0.465f

    /** The reference sizes its blur in CSS px next to a 56 px lyric line. */
    const val REFERENCE_TEXT_SIZE_PX = 56f

    fun scaleForTextSize(textSizePx: Float): Float =
        if (textSizePx.isFinite() && textSizePx > 0f) (textSizePx / REFERENCE_TEXT_SIZE_PX).coerceIn(0.5f, 4f) else 1f

    /**
     * The blur radius of every lyric row. The rows being sung and the tapped row stay sharp.
     * [reference] is null when no row is tapped or has been focused yet; then every row is
     * inactive and blurred, including the first lyric line.
     */
    fun looks(lyrics: List<Int>, focused: Set<Int>, reference: Int?): Map<Int, LyricsLineLook> {
        val rows = lyrics.distinct().sorted()
        if (rows.isEmpty()) return emptyMap()
        val sharp = rows.filter { it in focused || (reference != null && it == reference) }
        val anchorIndices = sharp.map { rows.indexOf(it) }
        val result = mutableMapOf<Int, LyricsLineLook>()
        rows.forEachIndexed { index, position ->
            if (index in anchorIndices) {
                result[position] = LyricsLineLook(0f)
                return@forEachIndexed
            }
            // Without an active reference, use a virtual anchor before the first line so
            // the opening lyric is still blurred until it actually becomes active.
            val distance = if (anchorIndices.isEmpty()) {
                index + 1
            } else {
                anchorIndices.minOf { abs(index - it) }
            }
            result[position] = LyricsLineLook(min(BLUR_MULTIPLIER * distance, MAX_BLUR))
        }
        return result
    }
}
