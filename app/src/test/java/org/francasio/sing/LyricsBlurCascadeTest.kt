package org.francasio.sing

import org.junit.Assert.assertEquals
import org.junit.Test

class LyricsBlurCascadeTest {
    @Test fun blurTracksActualLyricFontSize() {
        assertEquals(1f, LyricsBlurCascade.scaleForTextSize(56f), 0f)
        assertEquals(32f / 56f, LyricsBlurCascade.scaleForTextSize(32f), 0.0001f)
        assertEquals(96f / 56f, LyricsBlurCascade.scaleForTextSize(96f), 0.0001f)
        assertEquals(0.5f, LyricsBlurCascade.scaleForTextSize(24f), 0f)
        assertEquals(1f, LyricsBlurCascade.scaleForTextSize(Float.NaN), 0f)
    }

    @Test fun blurGrowsByDistanceFromTheSungLine() {
        val looks = LyricsBlurCascade.looks((0..7).toList(), setOf(3), 3)
        assertEquals(7.5f, looks.getValue(0).blur, 0.001f)
        assertEquals(5f, looks.getValue(1).blur, 0.001f)
        assertEquals(2.5f, looks.getValue(2).blur, 0.001f)
        assertEquals(0f, looks.getValue(3).blur, 0.001f)
        assertEquals(2.5f, looks.getValue(4).blur, 0.001f)
        assertEquals(5f, looks.getValue(5).blur, 0.001f)
        assertEquals(7.5f, looks.getValue(6).blur, 0.001f)
        assertEquals(10f, looks.getValue(7).blur, 0.001f)
    }

    @Test fun blurStopsAtTheReferenceMaximum() {
        assertEquals(13.6625f, LyricsBlurCascade.MAX_BLUR, 0.0001f)
        val looks = LyricsBlurCascade.looks((0..9).toList(), setOf(0), 0)
        assertEquals(13.6625f, looks.getValue(6).blur, 0.001f)
        assertEquals(13.6625f, looks.getValue(9).blur, 0.001f)
    }

    @Test fun sungAndTappedLinesStaySharp() {
        val looks = LyricsBlurCascade.looks((0..6).toList(), setOf(5), 2)
        assertEquals(0f, looks.getValue(5).blur, 0f)
        assertEquals(0f, looks.getValue(2).blur, 0f)
    }

    @Test fun creditsAndDotsDoNotAddDistance() {
        val looks = LyricsBlurCascade.looks(listOf(2, 4, 6, 8), setOf(2), 2)
        assertEquals(0f, looks.getValue(2).blur, 0f)
        assertEquals(2.5f, looks.getValue(4).blur, 0.001f)
        assertEquals(5f, looks.getValue(6).blur, 0.001f)
        assertEquals(7.5f, looks.getValue(8).blur, 0.001f)
    }

    @Test fun withoutAnActiveLineTheReferenceAnchorsTheBlur() {
        val looks = LyricsBlurCascade.looks((0..6).toList(), emptySet(), 4)
        assertEquals(0f, looks.getValue(4).blur, 0f)
        assertEquals(2.5f, looks.getValue(3).blur, 0.001f)
        assertEquals(2.5f, looks.getValue(5).blur, 0.001f)
        assertEquals(10f, looks.getValue(0).blur, 0.001f)
    }

    @Test fun withoutActiveOrReferenceLineAllLinesAreBlurred() {
        val looks = LyricsBlurCascade.looks((0..4).toList(), emptySet(), null)
        assertEquals(2.5f, looks.getValue(0).blur, 0.001f)
        assertEquals(5f, looks.getValue(1).blur, 0.001f)
        assertEquals(7.5f, looks.getValue(2).blur, 0.001f)
        assertEquals(10f, looks.getValue(3).blur, 0.001f)
        assertEquals(12.5f, looks.getValue(4).blur, 0.001f)
        assertEquals(0, looks.values.count { it.blur == 0f })
    }

    @Test fun noLyricRowsGiveNoLook() {
        assertEquals(emptyMap<Int, LyricsLineLook>(), LyricsBlurCascade.looks(emptyList(), setOf(0), 0))
    }
}
