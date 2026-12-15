package org.francasio.sing.lyrics

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LyricsSourceStoreTest {
    @Before
    fun setUp() {
        LyricsSourceStore.resetForTests()
    }

    @After
    fun tearDown() {
        LyricsSourceStore.resetForTests()
    }

    @Test
    fun `put and clear update the track revision`() {
        val before = LyricsSourceStore.revision("track-a")
        LyricsSourceStore.put(
            trackKey = "track-a",
            source = LyricsSource.APPLE_MUSIC,
            ttml = "<tt>first</tt>"
        )
        val afterPut = LyricsSourceStore.revision("track-a")
        assertTrue(afterPut > before)
        assertNotNull(LyricsSourceStore.saved("track-a"))

        LyricsSourceStore.clearTrack("track-a")
        val afterClear = LyricsSourceStore.revision("track-a")
        assertTrue(afterClear > afterPut)
        assertNull(LyricsSourceStore.saved("track-a"))
    }

    @Test
    fun `track cache keeps the most recently used entries within its bound`() {
        for (index in 0 until 64) {
            LyricsSourceStore.put(
                trackKey = "track-$index",
                source = LyricsSource.APPLE_MUSIC,
                ttml = "<tt>$index</tt>"
            )
        }
        // Touch the oldest entry so the LRU order moves it to the back.
        assertNotNull(LyricsSourceStore.saved("track-0"))
        LyricsSourceStore.put(
            trackKey = "track-64",
            source = LyricsSource.APPLE_MUSIC,
            ttml = "<tt>64</tt>"
        )

        assertNotNull(LyricsSourceStore.saved("track-0"))
        assertNotNull(LyricsSourceStore.saved("track-64"))
        assertNull(LyricsSourceStore.saved("track-1"))
    }

    @Test
    fun `failure cache is bounded and cleared by put or clearTrack`() {
        for (index in 0 until 260) {
            LyricsSourceStore.markUnavailable(
                "failure-$index",
                LyricsSource.UNISON,
                LyricsSourceStore.Failure.NOT_FOUND
            )
        }
        assertTrue(LyricsSourceStore.failuresFor("failure-0").isEmpty())
        assertTrue(LyricsSourceStore.failuresFor("failure-3").isEmpty())
        assertEquals(
            LyricsSourceStore.Failure.NOT_FOUND,
            LyricsSourceStore.failuresFor("failure-4")[LyricsSource.UNISON]
        )

        LyricsSourceStore.put(
            trackKey = "failure-4",
            source = LyricsSource.APPLE_MUSIC,
            ttml = "<tt>ok</tt>"
        )
        assertTrue(LyricsSourceStore.failuresFor("failure-4").isEmpty())

        LyricsSourceStore.markUnavailable("temporary", LyricsSource.KUWO)
        assertTrue(LyricsSourceStore.failuresFor("temporary").containsKey(LyricsSource.KUWO))
        LyricsSourceStore.clearTrack("temporary")
        assertTrue(LyricsSourceStore.failuresFor("temporary").isEmpty())
    }
}
