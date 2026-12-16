package org.francasio.sing.lyrics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    fun lrcMuxKeepsCjkCharactersTogetherButKeepsProviderSpaces() {
        val body = JSONObject(
            """
            {
              "meta": {"source": {"name": "KuGou"}},
              "lines": [
                {
                  "text": "流れてく",
                  "start": 56256,
                  "end": 58647,
                  "words": [
                    {"text": "流", "start": 56256, "end": 56435},
                    {"text": "れ", "start": 56435, "end": 56636},
                    {"text": "て", "start": 56636, "end": 56829},
                    {"text": "く", "start": 56829, "end": 58647}
                  ]
                },
                {
                  "text": "すべて 変える",
                  "start": 108203,
                  "end": 111301,
                  "words": [
                    {"text": "す", "start": 108203, "end": 108393},
                    {"text": "べ", "start": 108393, "end": 108625},
                    {"text": "て", "start": 108625, "end": 108801},
                    {"text": " ", "start": 108801, "end": 108811},
                    {"text": "変", "start": 108811, "end": 108980},
                    {"text": "え", "start": 108980, "end": 109303},
                    {"text": "る", "start": 109303, "end": 111301}
                  ]
                },
                {
                  "text": "We're no strangers",
                  "start": 19311,
                  "end": 22362,
                  "words": [
                    {"text": "We're ", "start": 19311, "end": 19539},
                    {"text": "no ", "start": 19539, "end": 19715},
                    {"text": "strangers", "start": 19715, "end": 22362}
                  ]
                }
              ]
            }
            """.trimIndent()
        )

        val answer = LyricsFetcher.lrcMuxAnswer(body)
        assertNotNull(answer)
        val ttml = answer!!.ttml
        assertEquals("KuGou", answer.detail)
        // Single-character CJK words stay glued together with no inserted spaces.
        assertTrue(
            ttml.contains(
                ">流</span><span begin=\"00:00:56.435\" end=\"00:00:56.636\">れ</span>"
            )
        )
        assertTrue(
            ttml.contains(
                ">て</span><span begin=\"00:00:56.829\" end=\"00:00:58.647\">く</span>"
            )
        )
        // A whitespace-only word still separates the two CJK phrases.
        assertTrue(
            ttml.contains(
                ">て</span> <span begin=\"00:01:48.811\" end=\"00:01:48.980\">変</span>"
            )
        )
        // Trailing spaces on Latin words become one space between spans, not two.
        assertTrue(
            ttml.contains(
                ">We're</span> <span begin=\"00:00:19.539\" end=\"00:00:19.715\">no</span>"
            )
        )
        assertFalse(ttml.contains("</span>  <span"))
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

    @Test
    fun artistSeparatorsIgnoreCase() {
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A AND Artist B"), "Artist B"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A FEAT. Artist B"), "Artist B"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A FT. Artist B"), "Artist B"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A FEATURING Artist B"), "Artist B"))
    }

    @Test
    fun artistSeparatorsHandleWhitespaceAndSymbols() {
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A\tFEAT.\tArtist B"), "artist b"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A & Artist B"), "Artist B"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A, Artist B"), "artist b"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A / Artist B"), "Artist B"))
        assertTrue(LyricsFetcher.sameArtist(listOf("Artist A × Artist B"), "Artist B"))
    }

    @Test
    fun titleSuffixStrippingKeepsParenthesizedTitlesAndStripsVersions() {
        assertTrue(LyricsFetcher.sameTitle("(Ghost)", "(Ghost)"))
        assertTrue(LyricsFetcher.sameTitle("(Ghost)", "Ghost"))
        assertFalse(LyricsFetcher.sameTitle("(Ghost)", "Other"))
        assertTrue(LyricsFetcher.sameTitle("Crushcrushcrush (Album Version) [Remastered]", "Crushcrushcrush"))
        assertTrue(LyricsFetcher.sameTitle("Crushcrushcrush - Live", "Crushcrushcrush"))
    }

    @Test
    fun titleSuffixesStripInAnyStackedOrder() {
        assertTrue(LyricsFetcher.sameTitle("Crushcrushcrush (Remastered) - Live", "Crushcrushcrush"))
        assertTrue(LyricsFetcher.sameTitle("Crushcrushcrush - Live (Remastered)", "Crushcrushcrush"))
        assertTrue(LyricsFetcher.sameTitle("(Ghost) - Live", "(Ghost)"))
        assertFalse(LyricsFetcher.sameTitle("", "Crushcrushcrush"))
        assertFalse(LyricsFetcher.sameTitle("Underwater", "Under"))
    }

    @Test
    fun lrcRedRejectsHitsBeyondDurationDelta() {
        val query = LyricsQuery("key", "Song", "Artist", null, 200_000L, null)
        val far = lrcRedHit("Song", 230.0, "FAR")
        val close = lrcRedHit("Song", 202.0, "CLOSE")
        val edge = lrcRedHit("Song", 205.0, "EDGE")

        assertEquals("CLOSE", LyricsFetcher.pickLrcRedIsrc(lrcRedBody(far, close), query))
        assertEquals("EDGE", LyricsFetcher.pickLrcRedIsrc(lrcRedBody(far, edge), query))
        assertNull(LyricsFetcher.pickLrcRedIsrc(lrcRedBody(far), query))
        // Without a known duration, the old closest-match behavior is unchanged.
        assertEquals("FAR", LyricsFetcher.pickLrcRedIsrc(lrcRedBody(far), query.copy(durationMs = 0L)))
    }

    @Test
    fun lrcRedRejectsHitsWithMissingOrInvalidDurationWhenKnown() {
        val query = LyricsQuery("key", "Song", "Artist", null, 200_000L, null)
        val missing = JSONObject()
            .put("title", "Song")
            .put("artist", "Artist")
            .put("isrc", "MISSING")
        val zero = lrcRedHit("Song", 0.0, "ZERO")
        val negative = lrcRedHit("Song", -5.0, "NEGATIVE")

        assertNull(LyricsFetcher.pickLrcRedIsrc(lrcRedBody(missing, zero, negative), query))
        assertEquals("MISSING", LyricsFetcher.pickLrcRedIsrc(lrcRedBody(missing, zero), query.copy(durationMs = 0L)))
    }

    @Test
    fun lrcLibPicksClosestSyncedHitWithinDurationWindow() {
        val query = LyricsQuery("key", "Song", "Artist", null, 200_000L, null)
        val results = JSONArray()
            .put(lrcLibHit("far", 230.0))
            .put(JSONObject().put("syncedLyrics", "[00:01.00]blank").put("duration", 201.0))
            .put(lrcLibHit("close", 202.0))
            .put(lrcLibHit("edge", 205.0))
            .put(lrcLibHit("zero", 0.0))
            .put(JSONObject().put("syncedLyrics", "[00:01.00]missing-duration"))
        // Blank lyrics are skipped even when their duration is closest.
        results.getJSONObject(1).put("syncedLyrics", " ")
        assertEquals(
            "[00:01.00]close",
            LyricsFetcher.pickLrcLibLyrics(JSONObject().put("results", results), query)
        )
        val edgeAndFar = JSONObject().put(
            "results",
            JSONArray().put(lrcLibHit("far", 230.0)).put(lrcLibHit("edge", 205.0))
        )
        assertEquals(
            "[00:01.00]edge",
            LyricsFetcher.pickLrcLibLyrics(edgeAndFar, query)
        )
        val invalidDurations = JSONObject().put(
            "results",
            JSONArray()
                .put(lrcLibHit("zero", 0.0))
                .put(JSONObject().put("syncedLyrics", "[00:01.00]missing-duration"))
        )
        assertNull(LyricsFetcher.pickLrcLibLyrics(invalidDurations, query))
        val farOnly = JSONObject().put("results", JSONArray().put(lrcLibHit("far", 230.0)))
        assertEquals(
            "[00:01.00]far",
            LyricsFetcher.pickLrcLibLyrics(farOnly, query.copy(durationMs = 0L))
        )
    }

    @Test
    fun lyricsPlusAnswerSourceAndAppleDetectionTrimAndNormalize() {
        val communityInsideApplePipeline = JSONObject().put(
            "processingTime",
            JSONObject()
                .put("selectedSongMetadata", JSONObject().put("source", " lrc.red "))
                .put("winnerSource", "apple")
        )
        assertEquals("lrc.red", LyricsFetcher.lyricsPlusAnswerSource(communityInsideApplePipeline))
        assertFalse(LyricsFetcher.isAppleCatalogAnswer(communityInsideApplePipeline))

        val appleSelected = JSONObject().put(
            "processingTime",
            JSONObject().put("selectedSongMetadata", JSONObject().put("source", "apple_music"))
        )
        assertTrue(LyricsFetcher.isAppleCatalogAnswer(appleSelected))

        val appleWinner = JSONObject().put(
            "processingTime",
            JSONObject().put("winnerSource", " Apple Music ")
        )
        assertTrue(LyricsFetcher.isAppleCatalogAnswer(appleWinner))

        val communityWinner = JSONObject().put(
            "processingTime",
            JSONObject()
                .put("selectedSongMetadata", JSONObject().put("source", "qq"))
                .put("winnerSource", "apple")
        )
        assertFalse(LyricsFetcher.isAppleCatalogAnswer(communityWinner))
    }

    @Test
    fun lyricsPlusRetriesOnlyTransientStatuses() {
        assertTrue(LyricsFetcher.isRetryableLyricsPlusStatus(null))
        assertTrue(LyricsFetcher.isRetryableLyricsPlusStatus(408))
        assertTrue(LyricsFetcher.isRetryableLyricsPlusStatus(425))
        assertTrue(LyricsFetcher.isRetryableLyricsPlusStatus(429))
        assertTrue(LyricsFetcher.isRetryableLyricsPlusStatus(503))
        assertFalse(LyricsFetcher.isRetryableLyricsPlusStatus(200))
        assertFalse(LyricsFetcher.isRetryableLyricsPlusStatus(404))
    }

    @Test
    fun spicyCandidateIdsUseSpotifyFallbackAndMatchArtists() {
        val query = LyricsQuery("key", "Song", "Artist A feat. Artist B", null, 200_000L, null)
        fun result(
            id: String,
            artist: String,
            duration: Double?,
            tier: String = "exact",
            variants: JSONArray? = null
        ): JSONObject = JSONObject()
            .put("tier", tier)
            .put("id", id)
            .put("artists", JSONArray().put(artist))
            .apply {
                duration?.let { put("duration", it) }
                variants?.let { put("variants", it) }
            }

        val body = JSONObject().put(
            "Body",
            JSONObject().put(
                "results",
                JSONArray()
                    .put(
                        result("", "Artist B", 202.0).put(
                            "ids",
                            JSONObject().put("spotify", "spotify-1")
                        ).put(
                            "variants",
                            JSONArray().put(JSONObject().put("id", "variant-1"))
                        )
                    )
                    .put(result("far", "Artist A", 230.0))
                    .put(result("wrong-artist", "Artist C", 200.0))
                    .put(result("wrong-tier", "Artist A", 200.0, tier = "near"))
                    .put(result("missing-duration", "Artist A", null))
            )
        )
        assertEquals(
            listOf("spotify-1", "variant-1"),
            LyricsFetcher.spicyCandidateIdsFrom(body, query)
        )

        val shortName = LyricsQuery("key", "Song", "Artist A", null, 200_000L, null)
        val falsePositive = JSONObject().put(
            "Body",
            JSONObject().put(
                "results",
                JSONArray().put(result("adele", "Artist Adele", 200.0))
            )
        )
        assertEquals(emptyList<String>(), LyricsFetcher.spicyCandidateIdsFrom(falsePositive, shortName))
    }

    @Test
    fun spicyAppleSourceIsRecognizedCaseInsensitively() {
        assertTrue(
            LyricsFetcher.isSpicyAppleSource(
                JSONObject().put("Body", JSONObject().put("source", " APPLE_MUSIC "))
            )
        )
        assertFalse(
            LyricsFetcher.isSpicyAppleSource(
                JSONObject().put("Body", JSONObject().put("source", "spicy_lyrics"))
            )
        )
        assertFalse(LyricsFetcher.isSpicyAppleSource(JSONObject()))
    }

    @Test
    fun queryValuesEncodeSpacesAsPercent20AndUtf8() {
        assertEquals(
            "Paramore%20%E2%80%94%20Song%2B1",
            LyricsFetcher.encodeQueryValue("Paramore — Song+1")
        )
    }

    @Test
    fun getTextDecodesUtf8WithoutForcingJsonAccept() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        try {
            val request = StringBuilder()
            val worker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val input = socket.getInputStream()
                        val line = StringBuilder()
                        while (true) {
                            val byte = input.read()
                            if (byte == -1) break
                            request.append(byte.toChar())
                            if (byte == '\n'.code) {
                                if (line.isEmpty() || line.toString() == "\r") break
                                line.setLength(0)
                            } else {
                                line.append(byte.toChar())
                            }
                        }
                        val body = "héllo %20".toByteArray(Charsets.UTF_8)
                        val head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        val out = socket.getOutputStream()
                        out.write(head.toByteArray(Charsets.US_ASCII))
                        out.write(body)
                        out.flush()
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            val text = LyricsFetcher.getText(
                "http://127.0.0.1:${server.localPort}/text",
                timeoutMs = 2_000
            )
            worker.join(2_000)
            assertEquals("héllo %20", text)
            assertFalse(request.toString().lowercase().contains("accept: application/json"))
        } finally {
            try {
                server.close()
            } catch (_: Throwable) {
            }
        }
    }

    @Test
    fun getBytesHonorsReadTimeout() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val release = CountDownLatch(1)
        try {
            val worker = Thread {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 2_000
                        val input = socket.getInputStream()
                        val ending = byteArrayOf(
                            '\r'.code.toByte(),
                            '\n'.code.toByte(),
                            '\r'.code.toByte(),
                            '\n'.code.toByte()
                        )
                        var matched = 0
                        while (matched < ending.size) {
                            val byte = input.read()
                            if (byte == -1) break
                            matched = if (byte.toByte() == ending[matched]) {
                                matched + 1
                            } else if (byte == '\r'.code) {
                                1
                            } else {
                                0
                            }
                        }
                        // Keep the connection open far longer than the requested timeout.
                        release.await(8, TimeUnit.SECONDS)
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                start()
            }
            val started = System.nanoTime()
            val bytes = LyricsFetcher.getBytes(
                "http://127.0.0.1:${server.localPort}/slow",
                timeoutMs = 200
            )
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertNull(bytes)
            assertTrue("elapsed=$elapsedMs", elapsedMs < 3_000L)
        } finally {
            release.countDown()
            try {
                server.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun lrcLibHit(name: String, duration: Double): JSONObject = JSONObject()
        .put("syncedLyrics", "[00:01.00]$name")
        .put("duration", duration)

    private fun lrcRedBody(vararg hits: JSONObject): JSONObject {
        val array = JSONArray()
        hits.forEach { array.put(it) }
        return JSONObject().put("hits", array)
    }

    private fun lrcRedHit(title: String, duration: Double, isrc: String): JSONObject =
        JSONObject()
            .put("title", title)
            .put("artist", "Artist")
            .put("duration", duration)
            .put("isrc", isrc)
}
