package org.francasio.sing.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

class TtmlBuilderTest {

    private fun assertWellFormed(ttml: String) {
        DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(ByteArrayInputStream(ttml.toByteArray()))
    }

    @Test
    fun plainLrcBecomesLineTimedTtml() {
        val lrc = """
            [ar:The Weeknd]
            [00:27.28]I said, ooh & I'm blinded
            [00:30.06]No, I can't sleep
        """.trimIndent()

        val ttml = TtmlBuilder.fromLrc(lrc, 200_000L)
        assertNotNull(ttml)
        ttml!!
        assertWellFormed(ttml)
        assertTrue(ttml.contains("itunes:timing=\"Line\""))
        assertTrue(ttml.contains("<p begin=\"00:00:27.280\" end=\"00:00:30.060\""))
        assertTrue(ttml.contains("I said, ooh &amp; I'm blinded"))
        assertTrue(ttml.contains("</tt>"))
    }

    @Test
    fun enhancedLrcBecomesWordTimedSpans() {
        val lrc = "[00:10.00]<00:10.00>Hello <00:10.50>world\n[00:12.00]<00:12.00>Again"

        val ttml = TtmlBuilder.fromLrc(lrc, 20_000L)!!
        assertWellFormed(ttml)
        assertTrue(ttml.contains("itunes:timing=\"Word\""))
        assertTrue(ttml.contains("<span begin=\"00:00:10.000\" end=\"00:00:10.500\">Hello</span>"))
        assertTrue(ttml.contains("<span begin=\"00:00:10.500\""))
    }

    @Test
    fun enhancedLrcKeepsSourceSpacingBetweenCjkWords() {
        val lrc = "[00:01.00]<00:01.00>こん<00:01.50>にち<00:02.00>は\n" +
            "[00:03.00]<00:03.00>Hello <00:03.50>world"

        val ttml = TtmlBuilder.fromLrc(lrc, 10_000L)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains(">こん</span><span begin=\"00:00:01.500\""))
        assertTrue(ttml.contains(">にち</span><span begin=\"00:00:02.000\""))
        assertTrue(ttml.contains(">Hello</span> <span begin=\"00:00:03.500\""))
    }

    @Test
    fun repeatedLeadingTimestampsCreateOneLinePerStamp() {
        val lrc = "[00:01.00][00:02.00]Same line\n[00:03.00]Next"

        val ttml = TtmlBuilder.fromLrc(lrc, 10_000L)!!

        assertWellFormed(ttml)
        assertTrue(
            ttml.contains(
                "<p begin=\"00:00:01.000\" end=\"00:00:02.000\" itunes:key=\"L1\" " +
                    "ttm:agent=\"v1\">Same line</p>"
            )
        )
        assertTrue(
            ttml.contains(
                "<p begin=\"00:00:02.000\" end=\"00:00:03.000\" itunes:key=\"L2\" " +
                    "ttm:agent=\"v1\">Same line</p>"
            )
        )
        assertTrue(
            ttml.contains(
                "<p begin=\"00:00:03.000\" end=\"00:00:10.000\" itunes:key=\"L3\" " +
                    "ttm:agent=\"v1\">Next</p>"
            )
        )
    }

    @Test
    fun lrcRedClosingStampEndsTheLastWord() {
        // lrc.red writes one space after every word and a last stamp with no word after it.
        val lrc = "[00:02.63]<00:02.63>If <00:02.93>you <00:03.67>me <00:05.05>\n[00:08.36]Next line"

        val ttml = TtmlBuilder.fromLrc(lrc, 30_000L)!!
        assertWellFormed(ttml)
        // One space between the words, not two.
        assertTrue(ttml.contains(">If</span> <span"))
        assertTrue(ttml.contains(">you</span> <span"))
        assertFalse(ttml.contains(">If </span>"))
        // The last word ends at the closing stamp, not at the start of the next line.
        assertTrue(ttml.contains("begin=\"00:00:03.670\" end=\"00:00:05.050\">me</span>"))
    }

    @Test
    fun shortLastWordIsStretchedToHalfASecond() {
        // Machine-made timing: "door" lasts 28 ms instead of its real length.
        val source = "<tt><body><div>" +
            "<p begin=\"00:00:23.908\" end=\"00:00:23.936\">" +
            "<span begin=\"00:00:23.908\" end=\"00:00:23.936\">door</span></p>" +
            "<p begin=\"00:00:25.000\" end=\"00:00:25.500\">" +
            "<span begin=\"00:00:25.000\" end=\"00:00:25.500\">next</span></p>" +
            "</div></body></tt>"

        val fixed = TtmlBuilder.repairShortEnds(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("begin=\"00:00:23.908\" end=\"00:00:24.408\">door</span>"))
        assertTrue(fixed.contains("begin=\"00:00:25.000\" end=\"00:00:25.500\">next</span>"))
        // The line grows with its last word, or the player clips the word at the old line end.
        assertTrue(fixed.contains("<p begin=\"00:00:23.908\" end=\"00:00:24.408\">"))
    }

    @Test
    fun shortLastWordIsCappedByTheNextLine() {
        val source = "<tt><body><div>" +
            "<p begin=\"00:00:27.456\" end=\"00:00:27.476\">" +
            "<span begin=\"00:00:27.456\" end=\"00:00:27.476\">wall</span></p>" +
            "<p begin=\"00:00:27.695\" end=\"00:00:28.100\">" +
            "<span begin=\"00:00:27.695\" end=\"00:00:28.100\">I</span></p>" +
            "</div></body></tt>"

        val fixed = TtmlBuilder.repairShortEnds(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("begin=\"00:00:27.456\" end=\"00:00:27.695\">wall</span>"))
        assertTrue(fixed.contains("<p begin=\"00:00:27.456\" end=\"00:00:27.695\">"))
    }

    @Test
    fun lrcRedLineAndSectionGrowWithTheRepairedWord() {
        // lrc.red ends a paragraph where its last word ends, so the word alone is not enough.
        val source = "<tt><body><div begin=\"00:00:05.146\" end=\"00:00:06.696\">" +
            "<p begin=\"00:00:05.146\" end=\"00:00:06.696\">" +
            "<span begin=\"00:00:06.655\" end=\"00:00:06.696\">mouth</span></p>" +
            "</div><div begin=\"00:00:09.351\" end=\"00:00:13.635\">" +
            "<p begin=\"00:00:09.351\" end=\"00:00:13.635\">" +
            "<span begin=\"00:00:09.351\" end=\"00:00:13.635\">next</span></p>" +
            "</div></body></tt>"

        val fixed = TtmlBuilder.repairShortEnds(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("<p begin=\"00:00:05.146\" end=\"00:00:07.155\">"))
        assertTrue(fixed.contains("begin=\"00:00:06.655\" end=\"00:00:07.155\">mouth</span>"))
        assertTrue(fixed.contains("<div begin=\"00:00:05.146\" end=\"00:00:07.155\">"))
        // The second line is normal, and keeps its own times.
        assertTrue(fixed.contains("<p begin=\"00:00:09.351\" end=\"00:00:13.635\">"))
    }

    @Test
    fun lastShortWordOfTheFileGrowsPastItsLine() {
        // No next line caps the end, so the broken line end must not cap it either.
        val source = "<tt><body><div>" +
            "<p begin=\"00:02:48.096\" end=\"00:02:48.116\">" +
            "<span begin=\"00:02:48.096\" end=\"00:02:48.116\">out</span></p>" +
            "</div></body></tt>"

        val fixed = TtmlBuilder.repairShortEnds(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("begin=\"00:02:48.096\" end=\"00:02:48.596\">out</span>"))
        assertTrue(fixed.contains("<p begin=\"00:02:48.096\" end=\"00:02:48.596\">"))
    }

    @Test
    fun normalLastWordKeepsItsLongerLength() {
        val source = "<tt><body><div>" +
            "<p begin=\"00:00:20.835\" end=\"00:00:22.110\">" +
            "<span begin=\"00:00:20.835\" end=\"00:00:21.734\">been</span> " +
            "<span begin=\"00:00:21.734\" end=\"00:00:22.110\">everywhere</span></p>" +
            "</div></body></tt>"

        assertEquals(source, TtmlBuilder.repairShortEnds(source))
    }

    @Test
    fun lrcRedNamespaceBecomesAppleNamespace() {
        val source = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:lrc=\"http://lrc.red/lyric-ttml-internal\" " +
            "lrc:byModel=\"true\" lrc:timing=\"Word\"><body><div>" +
            "<p begin=\"0:20.835\" lrc:key=\"L1\"><span begin=\"0:20.835\" end=\"0:21.073\">I've</span></p>" +
            "</div></body></tt>"

        val fixed = TtmlBuilder.adoptAppleNamespace(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\""))
        assertTrue(fixed.contains("itunes:timing=\"Word\""))
        assertTrue(fixed.contains("itunes:key=\"L1\""))
        assertFalse(fixed.contains("lrc:"))
    }

    @Test
    fun jsonWordsBecomeWordTimedSpans() {
        val lines = listOf(
            TtmlBuilder.TimedLine(
                text = "I've been tryna call",
                startMs = 27_672L,
                endMs = 29_100L,
                words = listOf(
                    TtmlBuilder.TimedWord("I've ", 27_672L, 27_900L),
                    TtmlBuilder.TimedWord("been ", 27_900L, 28_300L),
                    TtmlBuilder.TimedWord("tryna ", 28_300L, 28_700L),
                    TtmlBuilder.TimedWord("call", 28_700L, 29_100L)
                )
            )
        )

        val ttml = TtmlBuilder.fromTimedLines(lines)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("itunes:timing=\"Word\""))
        assertTrue(ttml.contains("<p begin=\"00:00:27.672\" end=\"00:00:29.100\" itunes:key=\"L1\""))
        // One space between the spans, and no space inside them.
        assertTrue(ttml.contains(">I've</span> <span begin=\"00:00:27.900\""))
        assertFalse(ttml.contains(">I've </span>"))
        assertTrue(ttml.contains("end=\"00:00:29.100\">call</span>"))
    }

    @Test
    fun jsonLinesWithoutWordsUseLineTiming() {
        val lines = listOf(
            TtmlBuilder.TimedLine("First & last", 5_000L, 8_000L),
            TtmlBuilder.TimedLine("", 8_000L, 9_000L)
        )

        val ttml = TtmlBuilder.fromTimedLines(lines)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("itunes:timing=\"Line\""))
        assertTrue(ttml.contains(">First &amp; last</p>"))
        assertEquals(1, Regex("<p ").findAll(ttml).count())
    }

    @Test
    fun jsonWithoutUsableLinesGivesNull() {
        assertNull(TtmlBuilder.fromTimedLines(emptyList()))
        assertNull(TtmlBuilder.fromTimedLines(listOf(TtmlBuilder.TimedLine("x", 5_000L, 5_000L))))
    }

    @Test
    fun spicyAnswerKeepsSpacesAndGluesSplitWords() {
        // A saved answer for Paramore - Monster. Spicy Lyrics marks the first piece of a
        // split word ("cons" of "conscience") with IsPartOfWord, not the later pieces.
        val body = org.json.JSONObject(
            """{"Body":{"Type":"Syllable","source":"spicy_lyrics","Content":[""" +
                """{"Type":"Vocal","Lead":{"StartTime":12.169,"EndTime":14.5,"Syllables":[""" +
                """{"Text":"You","IsPartOfWord":false,"StartTime":12.169,"EndTime":12.57},""" +
                """{"Text":"were","IsPartOfWord":false,"StartTime":12.57,"EndTime":12.905},""" +
                """{"Text":"my","IsPartOfWord":false,"StartTime":12.905,"EndTime":13.303},""" +
                """{"Text":"cons","IsPartOfWord":true,"StartTime":13.303,"EndTime":13.7},""" +
                """{"Text":"cience","IsPartOfWord":false,"StartTime":13.7,"EndTime":14.5}]}}]}}"""
        )

        val ttml = LyricsFetcher.spicyTtml(body)!!

        assertWellFormed(ttml)
        // "my" + "conscience", with no space in the split word.
        assertTrue(ttml.contains(">my</span> <span begin=\"00:00:13.303\""))
        assertTrue(ttml.contains(">cons</span><span begin=\"00:00:13.700\""))
    }

    @Test
    fun spicyAnswerKeepsSpacesAndGluesHyphenPieces() {
        val body = org.json.JSONObject(
            """{"Body":{"Type":"Syllable","source":"spicy_lyrics","Content":[""" +
                """{"Type":"Vocal","Lead":{"StartTime":1.0,"EndTime":2.5,"Syllables":[""" +
                """{"Text":"Mum-","IsPartOfWord":true,"StartTime":1.0,"EndTime":1.2},""" +
                """{"Text":"mum-","IsPartOfWord":true,"StartTime":1.2,"EndTime":1.4},""" +
                """{"Text":"mah","IsPartOfWord":false,"StartTime":1.4,"EndTime":2.5}]}},""" +
                """{"Type":"Vocal","Lead":{"StartTime":3.0,"EndTime":4.0,"Syllables":[""" +
                """{"Text":"If","IsPartOfWord":false,"StartTime":3.0,"EndTime":3.4},""" +
                """{"Text":"you","IsPartOfWord":false,"StartTime":3.4,"EndTime":4.0}]}}]}}"""
        )

        val ttml = LyricsFetcher.spicyTtml(body)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("itunes:timing=\"Word\""))
        // A hyphen joins the pieces, a new word gets a space.
        assertTrue(ttml.contains(">mum-</span><span begin=\"00:00:01.400\""))
        assertTrue(ttml.contains(">If</span> <span begin=\"00:00:03.400\""))
        assertTrue(ttml.contains("<p begin=\"00:00:01.000\" end=\"00:00:02.500\""))
    }

    @Test
    fun spicyBackgroundVocalsStayInTheirLine() {
        // A saved answer for Paramore - crushcrushcrush: the backing words "Two, three" sit in
        // the Background array of the line, not in Content as a line of their own.
        val body = org.json.JSONObject(
            """{"Body":{"Type":"Syllable","source":"spicy_lyrics","Content":[""" +
                """{"Type":"Vocal","Lead":{"StartTime":40.006,"EndTime":45.291,"Syllables":[""" +
                """{"Text":"Crush,","IsPartOfWord":false,"StartTime":40.006,"EndTime":40.809},""" +
                """{"Text":"crush","IsPartOfWord":false,"StartTime":44.743,"EndTime":45.291}]},""" +
                """"Background":[{"StartTime":45.015,"EndTime":45.729,"Syllables":[""" +
                """{"Text":"Two,","IsPartOfWord":false,"StartTime":45.015,"EndTime":45.205},""" +
                """{"Text":"three","IsPartOfWord":false,"StartTime":45.205,"EndTime":45.729}]}]}]}}"""
        )

        val ttml = LyricsFetcher.spicyTtml(body)!!

        assertWellFormed(ttml)
        // Apple draws backing vocals in a span of the lead line, marked with x-bg.
        assertTrue(ttml.contains("<span ttm:role=\"x-bg\" begin=\"00:00:45.015\""))
        assertTrue(ttml.contains(">(Two,</span> <span begin=\"00:00:45.205\""))
        assertTrue(ttml.contains(">three)</span>"))
        // The line holds the backing vocal, which ends after the lead words.
        assertTrue(ttml.contains("<p begin=\"00:00:40.006\" end=\"00:00:45.729\""))
    }

    @Test
    fun spicyLonelyBackgroundVocalsBecomeBracketedOtherAgentLines() {
        // Spicy allows a line of backing vocals with no lead line, as in an intro.
        val body = org.json.JSONObject(
            """{"Body":{"Type":"Syllable","source":"spicy_lyrics","Content":[{"Type":"Vocal",""" +
                """"OppositeAligned":false,"Lead":{"Syllables":[],"StartTime":0.39,""" +
                """"EndTime":5.131},"Background":[{"StartTime":0.39,"EndTime":2.564,""" +
                """"Syllables":[{"Text":"Sei","IsPartOfWord":false,"StartTime":0.39,""" +
                """"EndTime":0.683},{"Text":"musica","IsPartOfWord":false,"StartTime":0.683,""" +
                """"EndTime":2.564}]},{"StartTime":2.889,"EndTime":5.131,""" +
                """"Syllables":[{"Text":"Suona","IsPartOfWord":false,"StartTime":2.889,""" +
                """"EndTime":4.0},{"Text":"ora","IsPartOfWord":false,"StartTime":4.0,""" +
                """"EndTime":5.131}]}]}]}}"""
        )

        val ttml = LyricsFetcher.spicyTtml(body)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("<ttm:agent type=\"other\" xml:id=\"v2000\"/>"))
        assertFalse(ttml.contains("x-bg"))
        assertTrue(
            ttml.contains(
                "<p begin=\"00:00:00.390\" end=\"00:00:02.564\" itunes:key=\"L1\" " +
                    "ttm:agent=\"v2000\">"
            )
        )
        assertTrue(ttml.contains(">(Sei</span>"))
        assertTrue(ttml.contains(">musica)</span>"))
        assertTrue(
            ttml.contains(
                "<p begin=\"00:00:02.889\" end=\"00:00:05.131\" itunes:key=\"L2\" " +
                    "ttm:agent=\"v2000\">"
            )
        )
        assertTrue(ttml.contains(">(Suona</span>"))
        assertTrue(ttml.contains(">ora)</span>"))
    }

    @Test
    fun spicyBackgroundAfterTheLeadStartsANewLine() {
        val body = org.json.JSONObject(
            """{"Body":{"Type":"Syllable","source":"spicy_lyrics","Content":[{"Type":"Vocal",""" +
                """"Lead":{"StartTime":1.0,"EndTime":5.0,"Syllables":[""" +
                """{"Text":"Hold","IsPartOfWord":false,"StartTime":1.0,"EndTime":2.0},""" +
                """{"Text":"on","IsPartOfWord":false,"StartTime":2.0,"EndTime":3.0}]},""" +
                """"Background":[{"StartTime":2.5,"EndTime":3.5,"Syllables":[""" +
                """{"Text":"long","IsPartOfWord":false,"StartTime":2.5,"EndTime":3.5}]},""" +
                """{"StartTime":3.5,"EndTime":5.0,"Syllables":[""" +
                """{"Text":"after","IsPartOfWord":false,"StartTime":3.5,"EndTime":5.0}]}]}]}}"""
        )

        val ttml = LyricsFetcher.spicyTtml(body)!!

        assertWellFormed(ttml)
        // The overlapping backing vocal stays in the lead line, which ends with it.
        assertTrue(ttml.contains("<span ttm:role=\"x-bg\" begin=\"00:00:02.500\""))
        assertTrue(ttml.contains(">(long)</span>"))
        assertTrue(ttml.contains("<p begin=\"00:00:01.000\" end=\"00:00:03.500\""))
        // The backing vocal after the lead is a standalone bracketed line.
        assertTrue(
            ttml.contains(
                "<p begin=\"00:00:03.500\" end=\"00:00:05.000\" itunes:key=\"L2\" " +
                    "ttm:agent=\"v2000\">"
            )
        )
        assertTrue(ttml.contains(">(after)</span>"))
    }

    @Test
    fun spicyDuplicateAlignedLinesAreShownOnce() {
        val line = """{"Type":"Vocal","OppositeAligned":%s,"Lead":{"StartTime":1.0,""" +
            """"EndTime":2.0,"Syllables":[{"Text":"Sei","IsPartOfWord":false,""" +
            """"StartTime":1.0,"EndTime":2.0}]}}"""
        val body = org.json.JSONObject(
            """{"Body":{"Type":"Syllable","source":"spicy_lyrics","Content":[""" +
                line.format("true") + "," + line.format("false") + "]}}"
        )

        val ttml = LyricsFetcher.spicyTtml(body)!!

        assertWellFormed(ttml)
        assertEquals(1, Regex("<p ").findAll(ttml).count())
        assertTrue(ttml.contains(">Sei</span>"))
    }

    @Test
    fun standaloneBackgroundKeepsExistingParentheses() {
        val line = TtmlBuilder.TimedLine(
            text = "(ah)",
            startMs = 1_000L,
            endMs = 2_000L,
            standaloneBackground = true
        )

        val ttml = TtmlBuilder.fromTimedLines(listOf(line))!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("<ttm:agent type=\"other\" xml:id=\"v2000\"/>"))
        assertTrue(ttml.contains("ttm:agent=\"v2000\">(ah)</p>"))
        assertFalse(ttml.contains("((ah))"))
    }

    @Test
    fun wordPiecesWithoutSpaceStayGlued() {
        // Spicy Lyrics splits a word in pieces: the second piece has no space of its own.
        val lines = listOf(
            TtmlBuilder.TimedLine(
                text = "Running",
                startMs = 1_000L,
                endMs = 2_000L,
                words = listOf(
                    TtmlBuilder.TimedWord("Run", 1_000L, 1_500L),
                    TtmlBuilder.TimedWord("ning", 1_500L, 2_000L, spaceBefore = false)
                )
            )
        )

        val ttml = TtmlBuilder.fromTimedLines(lines)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains(">Run</span><span begin=\"00:00:01.500\""))
        assertFalse(ttml.contains(">Run</span> <span"))
    }

    @Test
    fun neteaseWordTimingBecomesSpans() {
        val yrc = "[1000,1500](1000,400,0)Hello (1400,600,0)world \n" +
            "[3000,1000](3000,1000,0)again"

        val ttml = TtmlBuilder.fromYrc(yrc, 0L)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("itunes:timing=\"Word\""))
        assertTrue(ttml.contains("<p begin=\"00:00:01.000\" end=\"00:00:02.500\""))
        assertTrue(ttml.contains("begin=\"00:00:01.000\" end=\"00:00:01.400\">Hello</span>"))
        assertTrue(ttml.contains("begin=\"00:00:01.400\" end=\"00:00:02.000\">world</span>"))
    }

    @Test
    fun neteaseCjkWordTimingKeepsWordsGlued() {
        val yrc = "[1000,1500](1000,500,0)こん(1500,500,0)にち(2000,500,0)は"

        val ttml = TtmlBuilder.fromYrc(yrc, 0L)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains(">こん</span><span begin=\"00:00:01.500\""))
        assertTrue(ttml.contains(">にち</span><span begin=\"00:00:02.000\""))
    }

    @Test
    fun neteaseCreditsAreDropped() {
        val yrc = "[0,1000](0,1000,0) 制作人 : The Weeknd\n" +
            "[0,1000](0,1000,0)Producer: Max Martin\n" +
            "[1000,1000](1000,1000,0)Real line"

        val ttml = TtmlBuilder.fromYrc(yrc, 0L)!!

        assertFalse(ttml.contains("制作人"))
        assertFalse(ttml.contains("Max Martin"))
        assertTrue(ttml.contains("Real line"))

        val lrc = "[00:00.000] 作词 : Max Martin\n[00:01.000]Real line"
        val fromLrc = TtmlBuilder.fromLrc(TtmlBuilder.withoutCredits(lrc), 0L)!!
        assertFalse(fromLrc.contains("作词"))
        assertTrue(fromLrc.contains("Real line"))
    }

    @Test
    fun neteaseWithoutWordTimingGivesNull() {
        assertNull(TtmlBuilder.fromYrc("", 0L))
        assertNull(TtmlBuilder.fromYrc("[00:01.00]plain lrc", 0L))
    }

    @Test
    fun lastLineEndsAtTrackDuration() {
        val ttml = TtmlBuilder.fromLrc("[00:58.00]Last line", 60_000L)!!
        assertTrue(ttml.contains("end=\"00:01:00.000\""))
    }

    @Test
    fun leadingBomDoesNotHideTheFirstLrcLine() {
        val ttml = TtmlBuilder.fromLrc("\uFEFF[00:01.00]First line", 5_000L)!!

        assertTrue(ttml.contains(">First line</p>"))
    }

    @Test
    fun songwritersFitBeforeAMixedCaseMetadataClose() {
        val source = "<tt><head><metadata><iTunesMetadata></iTunesMetadata></METADATA></head></tt>"

        val out = TtmlBuilder.setSongwriters(source, listOf("Writer"))

        val songwritersAt = out.indexOf("<songwriters>")
        val metadataCloseAt = out.indexOf("</METADATA>")
        assertTrue(songwritersAt >= 0)
        assertTrue(metadataCloseAt > songwritersAt)
    }

    @Test
    fun untimedOrEmptyInputGivesNull() {
        assertNull(TtmlBuilder.fromLrc("", 0L))
        assertNull(TtmlBuilder.fromLrc("no timestamps here", 0L))
    }

    @Test
    fun shortFractionIsScaledToMilliseconds() {
        val ttml = TtmlBuilder.fromLrc("[00:05.5]Half a second", 0L)!!
        assertEquals(true, ttml.contains("begin=\"00:00:05.500\""))
    }

    @Test
    fun normalizeTimesRewritesBareSecondsToClockValues() {
        val source = "<tt><body dur=\"2:21.806\"><div begin=\"11.476\" end=\"22.937\">" +
            "<p begin=\"11.476\" end=\"14.299\">Hello</p></div></body></tt>"

        val fixed = TtmlBuilder.normalizeTimes(source)

        assertTrue(fixed.contains("dur=\"00:02:21.806\""))
        assertTrue(fixed.contains("begin=\"00:00:11.476\""))
        assertTrue(fixed.contains("end=\"00:00:22.937\""))
        assertTrue(fixed.contains("end=\"00:00:14.299\""))
        assertTrue(fixed.contains(">Hello<"))
        assertWellFormed(fixed)
    }

    @Test
    fun numericCharacterReferencesBecomePlainText() {
        val source = "<tt><p begin=\"00:01.000\"><span>Don&#x27;t</span> shy &amp; <span>&#60;3</span></p></tt>"
        val fixed = TtmlBuilder.normalizeTimes(source)
        assertTrue(fixed.contains("Don't"))
        assertTrue(fixed.contains("&amp;"))
        assertTrue(fixed.contains("&lt;3"))
        assertWellFormed(fixed)
    }

    @Test
    fun normalizeTimesDecodesSupplementaryNumericReferencesAndKeepsNamedEntities() {
        val source = "<tt><p begin=\"00:01.000\">Don&#x27;t &amp;#39; &#x1F600; &#38;</p></tt>"

        val fixed = TtmlBuilder.normalizeTimes(source)

        assertTrue(fixed.contains("Don't &amp;#39; 😀 &amp;"))
        assertWellFormed(fixed)
    }

    @Test
    fun normalizeTimesKeepsClockValuesAndUnknownText() {
        val source = "<tt><p begin=\"00:11.476\" end=\"10.5s\">a</p><p begin=\"unknown\">b</p></tt>"
        val fixed = TtmlBuilder.normalizeTimes(source)
        assertTrue(fixed.contains("begin=\"00:00:11.476\""))
        assertTrue(fixed.contains("end=\"00:00:10.500\""))
        assertTrue(fixed.contains("begin=\"unknown\""))
    }

    @Test
    fun enhancedLrcSpaceOnlyStampStillSeparatesWords() {
        val lrc = "[00:01.00]<00:01.00>Hello<00:01.50> <00:02.00>world"

        val ttml = TtmlBuilder.fromLrc(lrc, 10_000L)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains(">Hello</span> <span begin=\"00:00:02.000\""))
    }

    @Test
    fun enhancedLrcTextBeforeTheFirstStampIsKept() {
        val lrc = "[00:01.00]Hello <00:01.50>world"

        val ttml = TtmlBuilder.fromLrc(lrc, 10_000L)!!

        assertWellFormed(ttml)
        assertTrue(
            ttml.contains(
                "begin=\"00:00:01.000\" end=\"00:00:01.500\">Hello</span> " +
                    "<span begin=\"00:00:01.500\""
            )
        )
    }

    @Test
    fun neteaseWhitespaceOnlyGapSeparatesWords() {
        val yrc = "[1000,1500](1000,400,0)Hello(1400,200,0) (1600,400,0)world"

        val ttml = TtmlBuilder.fromYrc(yrc, 0L)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains(">Hello</span> <span begin=\"00:00:01.600\""))
    }

    @Test
    fun multipleLrcTimestampsWithWhitespaceCreateEachLine() {
        val lrc = "[00:01.00] [00:02.00] Same line"

        val ttml = TtmlBuilder.fromLrc(lrc, 10_000L)!!

        assertWellFormed(ttml)
        assertTrue(ttml.contains("<p begin=\"00:00:01.000\" end=\"00:00:02.000\""))
        assertTrue(ttml.contains("<p begin=\"00:00:02.000\" end=\"00:00:10.000\""))
    }

    @Test
    fun normalizeTimesHandlesSingleQuotesCaseAndAttributesWithGreaterThan() {
        val source = "<tt><p BEGIN='5.5' End='7.25' data-begin='3.0' note='a > b'>" +
            "<!-- begin='9.0' --><span dur='1.5s'>x</span></p></tt>"

        val fixed = TtmlBuilder.normalizeTimes(source)

        assertTrue(fixed.contains("BEGIN='00:00:05.500'"))
        assertTrue(fixed.contains("End='00:00:07.250'"))
        assertTrue(fixed.contains("data-begin='3.0'"))
        assertTrue(fixed.contains("note='a > b'"))
        assertTrue(fixed.contains("<!-- begin='9.0' -->"))
        assertTrue(fixed.contains("<span dur='00:00:01.500'>x</span>"))
        assertWellFormed(fixed)
    }

    @Test
    fun normalizationDoesNotDecodeReferencesInsideAttributesOrComments() {
        val source = "<tt><p begin=\"1.0\" title='it&#39;s'>" +
            "<!-- &#39; -->Don&#x27;t</p></tt>"

        val fixed = TtmlBuilder.normalizeTimes(source)

        assertTrue(fixed.contains("begin=\"00:00:01.000\""))
        assertTrue(fixed.contains("title='it&#39;s'"))
        assertTrue(fixed.contains("<!-- &#39; -->"))
        assertTrue(fixed.contains(">Don't<"))
        assertWellFormed(fixed)
    }

    @Test
    fun mixedCaseTagsAndClosingTagsAreHandled() {
        val source = "<TT><BODY><DIV><P>" +
            "<SPAN>a</SPAN><SPAN>b</SPAN></P></DIV></BODY></TT>"

        assertTrue(TtmlBuilder.hasWordTiming(source))
        assertTrue(TtmlBuilder.looksLikeTtml(source))
        assertFalse(
            TtmlBuilder.hasWordTiming(
                "<TT><BODY><DIV><P><SPAN>a</SPAN></P></DIV></BODY></TT>"
            )
        )
    }

    @Test
    fun repairShortEndsHandlesMixedCaseTagsAndClosingTags() {
        val source = "<TT><BODY><DIV>" +
            "<P BEGIN=\"00:00:01.000\" END=\"00:00:01.020\">" +
            "<SPAN BEGIN=\"00:00:01.000\" END=\"00:00:01.020\">door</SPAN></P>" +
            "</DIV></BODY></TT>"

        val fixed = TtmlBuilder.repairShortEnds(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("END=\"00:00:01.500\">door</SPAN>"))
        assertTrue(fixed.contains("<P BEGIN=\"00:00:01.000\" END=\"00:00:01.500\">"))
    }

    @Test
    fun normalizeAgentsHandlesQuotesAndLeavesTextAlone() {
        val source = "<tt><p><span xml:id='voice1'>voice1</span>" +
            "<span ttm:agent=\"voice2\"/></p></tt>"

        val fixed = TtmlBuilder.normalizeAgents(source)

        assertTrue(fixed.contains("<span xml:id='v1'>voice1</span>"))
        assertTrue(fixed.contains("<span ttm:agent=\"v2\"/>"))
    }

    @Test
    fun adoptAppleNamespaceOnlyRewritesTagsAndKeepsTextAndComments() {
        val source = "<tt xmlns=\"http://www.w3.org/ns/ttml\" " +
            "xmlns:lrc=\"http://lrc.red/lyric-ttml-internal\" lrc:timing='Word'>" +
            "<body><div><p begin=\"0:01\" lrc:key=\"L1\"><span>lrc: in text</span></p>" +
            "<!-- lrc: comment --></div></body></tt>"

        val fixed = TtmlBuilder.adoptAppleNamespace(source)

        assertWellFormed(fixed)
        assertTrue(fixed.contains("xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\""))
        assertTrue(fixed.contains("itunes:timing='Word'"))
        assertTrue(fixed.contains("itunes:key=\"L1\""))
        assertTrue(fixed.contains("lrc: in text"))
        assertTrue(fixed.contains("<!-- lrc: comment -->"))
    }

    @Test
    fun timedLineWithOnlyBackgroundVocalsIsKept() {
        val lines = listOf(
            TtmlBuilder.TimedLine(
                text = "",
                startMs = 1_000L,
                endMs = 2_000L,
                background = listOf(TtmlBuilder.TimedLine("(ah)", 1_000L, 2_000L))
            )
        )

        val ttml = TtmlBuilder.fromTimedLines(lines)!!

        assertWellFormed(ttml)
        assertTrue(
            ttml.contains(
                "<span ttm:role=\"x-bg\" begin=\"00:00:01.000\" end=\"00:00:02.000\">(ah)</span>"
            )
        )
    }
}
