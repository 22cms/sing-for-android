package org.francasio.sing.lyrics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsFetcherTest {

    /**
     * Kuwo writes each word as `<offset,length>` against its line, scaled by the `[kuwo:k]`
     * divisors: a word starts |a+b| / 2(k / 10) ms into the line and lasts |a−b| / 2(k % 10) ms.
     * `[kuwo:022]` is octal 18, so the divisors are 1 and 8.
     */
    @Test
    fun kuwoWordTimingBecomesSpans() {
        val lrcx = "[ml:1.0]\n" +
            "[kuwo:022]\n" +
            "[ti:Test]\n" +
            "[00:01.000]<0,0> <0,0> \n" +
            "[00:01.000]<5440,-5440>Hello <2600,-1240>world\n" +
            "[00:02.225]<0,0>翻译\n" +
            "[00:04.000]<5280,-5280>Again  <2340,-1020>here"

        val ttml = LyricsFetcher.kuwoTtml(lrcx, 60_000L)
        assertNotNull(ttml)
        val text = ttml.orEmpty()
        // First word: offset 0, length 10880 / (2 * 8) = 680 ms.
        assertTrue(text, text.contains("<span begin=\"00:00:01.000\" end=\"00:00:01.680\">Hello</span>"))
        // Second word: offset 1360 / 2 = 680 ms into the line, length 3840 / 16 = 240 ms.
        assertTrue(text, text.contains("<span begin=\"00:00:01.680\" end=\"00:00:01.920\">world</span>"))
        // Kuwo writes the space after "Hello", so the two words stay apart on screen.
        assertTrue(text, text.contains("</span> <span"))
        assertTrue(text, text.contains("00:00:04.000"))
        assertTrue(text, text.contains("Again"))
        // A line whose words are all <0,0> is a translation, not a sung line.
        assertFalse(text, text.contains("翻译"))
    }

    @Test
    fun kuwoOutOfOrderLinesUseSortedNeighboursForEndTimes() {
        val lrcx = "[kuwo:022]\n" +
            "[00:04.000]<5280,-5280>Third\n" +
            "[00:01.000]<5280,-5280>First\n" +
            "[00:02.000]<5280,-5280>Second"

        val text = LyricsFetcher.kuwoTtml(lrcx, 60_000L).orEmpty()

        assertTrue(text, text.contains("<p begin=\"00:00:01.000\" end=\"00:00:02.000\""))
        assertTrue(text, text.contains("<p begin=\"00:00:02.000\" end=\"00:00:04.000\""))
        assertTrue(text, text.contains("<p begin=\"00:00:04.000\" end=\"00:01:00.000\""))
        assertTrue(text, text.contains("end=\"00:00:01.660\">First</span>"))
        assertTrue(text, text.contains("end=\"00:00:02.660\">Second</span>"))
        assertTrue(text, text.contains("end=\"00:00:04.660\">Third</span>"))
    }

    @Test
    fun kuwoWithoutFactorHasNoWordTiming() {
        assertTrue(LyricsFetcher.kuwoTtml("[00:01.000]<0,0>plain", 0L) == null)
        assertTrue(LyricsFetcher.kuwoTtml("[kuwo:000]\n[00:01.000]<10,10>x", 0L) == null)
    }

    @Test
    fun titlesMatchAcrossPunctuationAndSuffixes() {
        assertTrue(LyricsFetcher.sameTitle("Crushcrushcrush", "crushcrushcrush"))
        assertTrue(LyricsFetcher.sameTitle("Crushcrushcrush (Album Version)", "crushcrushcrush"))
        assertTrue(LyricsFetcher.sameTitle("Don't Stop Me Now", "Dont Stop Me Now"))
        assertFalse(LyricsFetcher.sameTitle("Underwater", "Under"))
    }

    @Test
    fun artistsMatchOnAnyName() {
        assertTrue(LyricsFetcher.sameArtist(listOf("Paramore"), "Paramore"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Hayley Williams; Paramore"), "Paramore"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Porch Light"), "porch light"))
        assertFalse(LyricsFetcher.sameArtist(listOf("Nature Birds"), "Porch Light"))
    }
}
