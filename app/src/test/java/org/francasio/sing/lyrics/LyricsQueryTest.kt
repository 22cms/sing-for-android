package org.francasio.sing.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LyricsQueryTest {

    private class FakeItem(
        private val title: String? = null,
        private val artist: String? = null,
        private val subtitle: String? = null,
        private val album: String? = null,
        private val duration: Any? = null,
        private val id: Any? = null
    ) {
        fun getNowPlayingTitle(): String? = title
        fun getArtistName(): String? = artist
        fun getNowPlayingSubtitle(): String? = subtitle
        fun getCollectionName(): String? = album
        fun getPlaybackDuration(): Any? = duration
        fun getId(): Any? = id
    }

    @Test
    fun fromReadsAndTrimsHostFields() {
        val query = LyricsQuery.from(
            FakeItem(
                title = " Song ",
                artist = " Artist ",
                album = " Album ",
                duration = 215_400L,
                id = "123"
            )
        )
        assertNotNull(query)
        val parsed = query!!
        assertEquals("123", parsed.key)
        assertEquals("123", parsed.appleId)
        assertEquals("Song", parsed.title)
        assertEquals("Artist", parsed.artist)
        assertEquals("Album", parsed.album)
        assertEquals(215_400L, parsed.durationMs)
        assertEquals(215, parsed.durationSeconds)
    }

    @Test
    fun fromFallsBackToSubtitleAndClampsInvalidDuration() {
        val query = LyricsQuery.from(
            FakeItem(
                title = "Title",
                artist = "  ",
                subtitle = "Subtitle",
                duration = -5_000L
            )
        )
        assertNotNull(query)
        val parsed = query!!
        assertEquals("Title", parsed.title)
        assertEquals("Subtitle", parsed.artist)
        assertNull(parsed.album)
        assertNull(parsed.appleId)
        assertEquals(0L, parsed.durationMs)
        assertEquals(0, parsed.durationSeconds)
    }

    @Test
    fun numericAppleIdIsAccepted() {
        val query = LyricsQuery.from(
            FakeItem(title = "Title", artist = "Artist", id = 42L)
        )
        assertNotNull(query)
        val parsed = query!!
        assertEquals("42", parsed.appleId)
        assertEquals("42", parsed.key)
    }

    @Test
    fun fallbackKeyIsNotAmbiguousAcrossSeparators() {
        val first = LyricsQuery.from(FakeItem(title = "c", artist = "a|b"))
        val second = LyricsQuery.from(FakeItem(title = "b|c", artist = "a"))
        assertNotNull(first)
        assertNotNull(second)
        val parsedFirst = first!!
        val parsedSecond = second!!
        assertEquals("a|b", parsedFirst.artist)
        assertEquals("a", parsedSecond.artist)
        assertNotEquals(parsedFirst.key, parsedSecond.key)
    }

    @Test
    fun missingOrBlankTitleGivesNull() {
        assertNull(LyricsQuery.from(null))
        assertNull(LyricsQuery.from(FakeItem(title = "   ")))
    }

    @Test
    fun durationSecondsIsClampedForHugeDurations() {
        val query = LyricsQuery("key", "Title", "Artist", null, Long.MAX_VALUE, null)
        assertEquals(Int.MAX_VALUE, query.durationSeconds)
    }
}
