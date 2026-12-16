package org.francasio.sing.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsTranslatorTest {
    private val ttml = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" itunes:timing=\"Word\" xml:lang=\"und\">" +
        "<head><metadata><ttm:agent type=\"person\" xml:id=\"v1\"/></metadata></head><body><div>" +
        "<p begin=\"00:00:01.000\" end=\"00:00:03.000\" itunes:key=\"L1\" ttm:agent=\"v1\">" +
        "<span begin=\"00:00:01.000\" end=\"00:00:02.000\">Hello</span>" +
        "<span begin=\"00:00:02.000\" end=\"00:00:03.000\"> world</span></p>" +
        "<p begin=\"00:00:04.000\" end=\"00:00:06.000\" itunes:key=\"L2\" ttm:agent=\"v1\">" +
        "Second &amp; last</p>" +
        "</div></body></tt>"

    /** A Japanese line with romanization, and a translation of an earlier run in the document. */
    private val romanized = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" itunes:timing=\"Word\" xml:lang=\"ja\">" +
        "<head><metadata><iTunesMetadata xmlns=\"http://music.apple.com/lyric-ttml-internal\">" +
        "<translations><translation type=\"subtitle\" xml:lang=\"en\">" +
        "<text for=\"L1\">Old translation</text></translation></translations>" +
        "<transliterations><transliteration xml:lang=\"ja-Latn\">" +
        "<text for=\"L1\">sora</text></transliteration></transliterations>" +
        "</iTunesMetadata></metadata></head><body><div>" +
        "<p begin=\"00:00:01.000\" end=\"00:00:03.000\" itunes:key=\"L1\">" +
        "<span begin=\"00:00:01.000\" end=\"00:00:02.000\">そ</span>" +
        "<span begin=\"00:00:02.000\" end=\"00:00:03.000\">ら</span>" +
        "<span ttm:role=\"x-roman\" xml:lang=\"ja-Latn\">sora</span></p></div></body></tt>"

    /** A line with backing vocals, written as the fetcher writes them. */
    private val withBacking = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\" itunes:timing=\"Word\" xml:lang=\"en\">" +
        "<head><metadata></metadata></head><body><div>" +
        "<p begin=\"00:00:40.006\" end=\"00:00:45.729\" itunes:key=\"L1\">" +
        "<span begin=\"00:00:40.006\" end=\"00:00:40.809\">Crush,</span> " +
        "<span begin=\"00:00:44.743\" end=\"00:00:45.291\">crush</span>" +
        "<span ttm:role=\"x-bg\" begin=\"00:00:45.015\" end=\"00:00:45.729\">" +
        "<span begin=\"00:00:45.015\" end=\"00:00:45.205\">(Two,</span> " +
        "<span begin=\"00:00:45.205\" end=\"00:00:45.729\">three)</span></span></p>" +
        "<p begin=\"00:00:46.000\" end=\"00:00:48.000\" itunes:key=\"L2\">" +
        "<span begin=\"00:00:46.000\" end=\"00:00:48.000\">A (secret) crush</span></p>" +
        "</div></body></tt>"

    @Test
    fun lineTextsKeepTheWordsAndDecodeReferences() {
        assertEquals(listOf("Hello world", "Second & last"), LyricsTranslator.lineTexts(ttml))
    }

    @Test
    fun embedWritesOneTextPerLineInTheSidecar() {
        val out = LyricsTranslator.embedTranslations(
            ttml,
            listOf(
                LyricsTranslator.TranslationLine("Ciao mondo"),
                LyricsTranslator.TranslationLine("Seconda e ultima")
            ),
            "it"
        )

        requireNotNull(out)
        assertTrue(out.contains("<iTunesMetadata xmlns=\"http://music.apple.com/lyric-ttml-internal\">"))
        assertTrue(out.contains("<translation type=\"subtitle\" xml:lang=\"it\" automaticallyCreated=\"true\">"))
        assertTrue(out.contains("<text for=\"L1\">Ciao mondo</text>"))
        assertTrue(out.contains("<text for=\"L2\">Seconda e ultima</text>"))
        // The sidecar sits inside the head metadata, where Apple keeps it.
        assertTrue(out.indexOf("</metadata>") > out.indexOf("<translations"))
    }

    @Test
    fun aSecondTranslationReplacesTheFirstSidecar() {
        val once = requireNotNull(
            LyricsTranslator.embedTranslations(
                ttml,
                listOf(
                    LyricsTranslator.TranslationLine("Ciao mondo"),
                    LyricsTranslator.TranslationLine("Seconda e ultima")
                ),
                "it"
            )
        )
        val twice = requireNotNull(
            LyricsTranslator.embedTranslations(
                LyricsTranslator.stripTranslations(once),
                listOf(
                    LyricsTranslator.TranslationLine("Hello world"),
                    LyricsTranslator.TranslationLine("Second and last")
                ),
                "en"
            )
        )

        assertEquals(1, Regex("<iTunesMetadata\\b").findAll(twice).count())
        assertEquals(1, Regex("<translations\\b").findAll(twice).count())
        assertTrue(twice.contains("<text for=\"L1\">Hello world</text>"))
        assertFalse(twice.contains("Ciao mondo"))
    }

    @Test
    fun aTranslationKeepsTheRomanizationOfTheDocument() {
        val source = LyricsTranslator.stripTranslations(romanized)
        assertFalse(source.contains("Old translation"))
        assertTrue(source.contains("<transliterations><transliteration xml:lang=\"ja-Latn\">"))
        // An inline romanization is not a translation: it stays on the line.
        assertTrue(source.contains("<span ttm:role=\"x-roman\" xml:lang=\"ja-Latn\">sora</span>"))

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                source,
                listOf(LyricsTranslator.TranslationLine("Il cielo")),
                "it"
            )
        )

        assertEquals(1, Regex("<iTunesMetadata\\b").findAll(out).count())
        assertTrue(out.contains("<translations "))
        assertTrue(out.contains("<text for=\"L1\">Il cielo</text>"))
        assertTrue(out.contains("<transliterations><transliteration xml:lang=\"ja-Latn\">"))
        assertTrue(out.contains("<span ttm:role=\"x-roman\" xml:lang=\"ja-Latn\">sora</span>"))
    }

    @Test
    fun aBlankKeyIsReplacedWithTheGeneratedKey() {
        val blankKey = ttml.replace("itunes:key=\"L1\"", "itunes:key=\"\"")
        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                blankKey,
                listOf(
                    LyricsTranslator.TranslationLine("Ciao mondo"),
                    LyricsTranslator.TranslationLine("Seconda e ultima")
                ),
                "it"
            )
        )

        assertFalse(out.contains("itunes:key=\"\""))
        assertTrue(out.contains("itunes:key=\"L1\""))
        assertTrue(out.contains("<text for=\"L1\">Ciao mondo</text>"))
    }

    @Test
    fun anEmptyInlineTranslationIsNotCounted() {
        val empty = ttml.replace(
            "Hello</span>",
            "Hello</span><span ttm:role=\"x-translation\" xml:lang=\"it\"></span>"
        )

        assertFalse(LyricsTranslator.hasTranslation(empty, "it"))
    }

    @Test
    fun anInlineTranslationSpanIsDroppedWithTheSidecar() {
        val inline = ttml.replace(
            "Hello</span>",
            "Ciao</span><span ttm:role=\"x-translation\" xml:lang=\"it\">Ciao</span>"
        )

        assertFalse(LyricsTranslator.stripTranslations(inline).contains("x-translation"))
        assertTrue(LyricsTranslator.hasTranslation(inline, "it"))
    }

    @Test
    fun inlineTranslationLanguageIsRecognisedInAnyAttributeOrder() {
        val reversed = ttml.replace(
            "Hello</span>",
            "Ciao</span><span xml:lang=\"it\" ttm:role=\"x-translation\">Ciao</span>"
        )

        assertTrue(LyricsTranslator.hasTranslation(reversed, "it"))
    }

    @Test
    fun inlineTranslationWithoutLanguageDoesNotMatchASpecificLanguage() {
        val inline = ttml.replace(
            "Hello</span>",
            "Hello</span><span ttm:role=\"x-translation\">Ciao</span>"
        )
        val blankLanguage = ttml.replace(
            "Hello</span>",
            "Hello</span><span ttm:role=\"x-translation\" xml:lang=\"\">Ciao</span>"
        )

        assertFalse(LyricsTranslator.hasTranslation(inline, "it"))
        assertFalse(LyricsTranslator.hasTranslation(blankLanguage, "it"))
    }

    @Test
    fun lineTextsDecodeReferencesInASinglePass() {
        val source = "<tt><body><div>" +
            "<p>&amp;#39; &#x1F600; &#xD800;</p>" +
            "</div></body></tt>"

        assertEquals(listOf("&#39; 😀 &#xD800;"), LyricsTranslator.lineTexts(source))
    }

    @Test
    fun generatedKeysDoNotCollideWithExistingKeys() {
        val colliding = "<tt xmlns=\"http://www.w3.org/ns/ttml\" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\" itunes:timing=\"Line\">" +
            "<head><metadata></metadata></head><body><div>" +
            "<p begin=\"00:00:01.000\" end=\"00:00:02.000\">One</p>" +
            "<p begin=\"00:00:02.000\" end=\"00:00:03.000\" itunes:key=\"L1\">Two</p>" +
            "</div></body></tt>"

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                colliding,
                listOf(
                    LyricsTranslator.TranslationLine("Uno"),
                    LyricsTranslator.TranslationLine("Due")
                ),
                "it"
            )
        )

        assertTrue(
            out.contains(
                "<p begin=\"00:00:01.000\" end=\"00:00:02.000\" itunes:key=\"L2\">One</p>"
            )
        )
        assertTrue(
            out.contains(
                "<p begin=\"00:00:02.000\" end=\"00:00:03.000\" itunes:key=\"L1\">Two</p>"
            )
        )
        assertTrue(out.contains("<text for=\"L2\">Uno</text>"))
        assertTrue(out.contains("<text for=\"L1\">Due</text>"))
    }

    @Test
    fun backingVocalsStayOutOfTheLeadWords() {
        assertEquals(listOf("Crush, crush", "A (secret) crush"), LyricsTranslator.lineTexts(withBacking))
    }

    @Test
    fun backingVocalsGetTheirOwnSpanInTheSidecar() {
        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                withBacking,
                listOf(
                    LyricsTranslator.TranslationLine("Schiaccia, schiaccia", listOf("Due, tre")),
                    // A bracketed phrase of the lead line is not a backing vocal.
                    LyricsTranslator.TranslationLine("Una cotta (segreta)")
                ),
                "it"
            )
        )

        assertTrue(
            out.contains(
                "<text for=\"L1\">Schiaccia, schiaccia " +
                    "<span ttm:role=\"x-bg\">(Due, tre)</span></text>"
            )
        )
        assertTrue(out.contains("<text for=\"L2\">Una cotta (segreta)</text>"))
    }

    @Test
    fun backingVocalsKeepTheirPlaceBeforeTheLead() {
        val first = withBacking.replace(
            "<span begin=\"00:00:44.743\" end=\"00:00:45.291\">crush</span>" +
                "<span ttm:role=\"x-bg\"",
            "<span ttm:role=\"x-bg\""
        ).replace(
            "three)</span></span></p>",
            "three)</span></span>" +
                "<span begin=\"00:00:44.743\" end=\"00:00:45.291\">crush</span></p>"
        )

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                first,
                listOf(
                    LyricsTranslator.TranslationLine("Schiaccia", listOf("Due, tre"), backingFirst = true),
                    LyricsTranslator.TranslationLine("Una cotta")
                ),
                "it"
            )
        )

        assertTrue(
            out.contains(
                "<text for=\"L1\"><span ttm:role=\"x-bg\">(Due, tre)</span> Schiaccia</text>"
            )
        )
    }

    @Test
    fun aLineWithoutKeyGetsOneInDocumentOrder() {
        val withoutKey = "<tt><head><metadata></metadata></head><body><div>" +
            "<p begin=\"00:00:01.000\" end=\"00:00:02.000\">Only line</p>" +
            "</div></body></tt>"

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                withoutKey,
                listOf(LyricsTranslator.TranslationLine("Unica riga")),
                "it"
            )
        )

        assertTrue(out.contains("<p begin=\"00:00:01.000\" end=\"00:00:02.000\" itunes:key=\"L1\">"))
        assertTrue(out.contains("<text for=\"L1\">Unica riga</text>"))
    }

    @Test
    fun aMissingTranslationGivesNoDocument() {
        assertNull(
            LyricsTranslator.embedTranslations(
                ttml,
                listOf(LyricsTranslator.TranslationLine("Ciao mondo")),
                "it"
            )
        )
    }

    @Test
    fun thePromptNamesTheSongAndKeepsOneGender() {
        val prompt = LyricsTranslator.translationPrompt(
            listOf(
                LyricsTranslator.TranslationLine("Estoy cansada"),
                LyricsTranslator.TranslationLine("Estoy sola", listOf("Y perdida"))
            ),
            "en",
            "Malamente",
            "ROSALÍA",
            "es"
        )

        assertTrue(prompt.contains("Song metadata: Title=\"Malamente\", Artist=\"ROSALÍA\""))
        assertTrue(prompt.contains("Source language: es"))
        assertTrue(prompt.contains("Singer gender"))
        assertTrue(prompt.contains("never default to masculine"))
        assertTrue(prompt.contains("\"singer_gender\":\"female\""))
        assertTrue(prompt.contains("\"text\":\"Estoy cansada\""))
        assertTrue(prompt.contains("\"text\":\"Estoy sola\""))
        assertTrue(prompt.contains("\"backing\":[\"Y perdida\"]"))
    }

    @Test
    fun thePromptUsesTheArtistIdentityForTheSingersGender() {
        val prompt = LyricsTranslator.translationPrompt(
            listOf(LyricsTranslator.TranslationLine("Will you love me when I'm dead?")),
            "it",
            "Will You Love Me When I'm Dead",
            "Amira Elfeky"
        )

        assertTrue(prompt.contains("Artist=\"Amira Elfeky\""))
        assertTrue(prompt.contains("The singer is this artist"))
        assertTrue(prompt.contains("a woman's name like Amira is a female singer"))
        assertTrue(prompt.contains("never default to masculine"))
    }

    @Test
    fun thePromptKeepsTheBackingVocalsApart() {
        val prompt = LyricsTranslator.translationPrompt(
            listOf(LyricsTranslator.TranslationLine("Crush, crush", listOf("Two, three, four"))),
            "it"
        )

        assertTrue(prompt.contains("Never move a backing vocal into \"text\""))
        assertTrue(prompt.contains("Use an empty array for a line with no backing vocals."))
    }

    @Test
    fun aFencedReplyIsAccepted() {
        assertEquals(
            listOf(LyricsTranslator.TranslationLine("a"), LyricsTranslator.TranslationLine("b")),
            LyricsTranslator.geminiLines("```json\n{\"lines\":[\"a\",\"b\"]}\n```", 2)
        )
    }

    @Test
    fun aReplyWithTheSingerGenderIsRead() {
        assertEquals(
            listOf(LyricsTranslator.TranslationLine("Quando sarò morta")),
            LyricsTranslator.geminiLines(
                "{\"singer_gender\":\"female\",\"lines\":[{\"text\":\"Quando sarò morta\"}]}",
                1
            )
        )
    }

    @Test
    fun aReplyWithBackingVocalsIsRead() {
        assertEquals(
            listOf(
                LyricsTranslator.TranslationLine("Schiaccia", listOf("Due, tre")),
                LyricsTranslator.TranslationLine("Notte")
            ),
            LyricsTranslator.geminiLines(
                "{\"lines\":[{\"text\":\"Schiaccia\",\"backing\":[\"Due, tre\"]}," +
                    "{\"text\":\"Notte\",\"backing\":[]}]}",
                2
            )
        )
    }

    @Test
    fun aReplyWithBracketedBackingVocalsLosesTheBrackets() {
        assertEquals(
            listOf(LyricsTranslator.TranslationLine("Schiaccia", listOf("Due, tre"))),
            LyricsTranslator.geminiLines(
                "{\"lines\":[{\"text\":\"Schiaccia\",\"backing\":[\"(Due, tre)\"]}]}",
                1
            )
        )
    }

    @Test
    fun aReplyWithTheWrongCountIsRejected() {
        assertNull(LyricsTranslator.geminiLines("{\"lines\":[\"a\"]}", 2))
    }

    @Test
    fun geminiRequestUsesLowThinkingAndLeavesRoomForTheWholeSong() {
        val payload = LyricsTranslator.geminiRequestPayload("prompt")
        val config = payload.getJSONObject("generationConfig")

        assertEquals("application/json", config.getString("responseMimeType"))
        assertEquals(16_384, config.getInt("maxOutputTokens"))
        assertEquals("low", config.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        val schema = config.getJSONObject("responseJsonSchema")
        assertTrue(schema.getJSONObject("properties").has("lines"))
        assertFalse(config.has("temperature"))
    }

    @Test
    fun geminiReplySkipsThoughtPartsAndKeepsTheJson() {
        val body = "{\"candidates\":[{\"content\":{\"parts\":[" +
            "{\"thought\":true,\"text\":\"hidden reasoning\"}," +
            "{\"text\":\"{\\\"lines\\\":[\\\"Ciao\\\"]}\"}]}}]}"

        assertEquals(
            "{\"lines\":[\"Ciao\"]}",
            LyricsTranslator.geminiReply(body)
        )
    }

    @Test
    fun geminiReplyRejectsABlockedPrompt() {
        assertNull(
            LyricsTranslator.geminiReply(
                "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}"
            )
        )
    }

    @Test
    fun geminiReplyRejectsAnEmptyCandidate() {
        assertNull(
            LyricsTranslator.geminiReply(
                "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\",\"content\":{\"parts\":[{\"text\":\"\"}]}}]}"
            )
        )
    }

    @Test
    fun anEmptyGeminiTranslationIsRejected() {
        assertNull(
            LyricsTranslator.geminiTranslation(
                "{\"lines\":[{\"text\":\"\",\"backing\":[]}]}",
                listOf(LyricsTranslator.TranslationLine("Hello"))
            )
        )
    }

    @Test
    fun aGeminiTranslationMustKeepBackingVocals() {
        assertNull(
            LyricsTranslator.geminiTranslation(
                "{\"lines\":[{\"text\":\"Ciao\",\"backing\":[]}]}",
                listOf(
                    LyricsTranslator.TranslationLine(
                        "Hello",
                        listOf("Hello again")
                    )
                )
            )
        )
        assertEquals(
            listOf(
                LyricsTranslator.TranslationLine(
                    "Ciao",
                    listOf("Ciao ancora"),
                    backingFirst = true
                )
            ),
            LyricsTranslator.geminiTranslation(
                "{\"lines\":[{\"text\":\"Ciao\",\"backing\":[\"Ciao ancora\"]}]}",
                listOf(
                    LyricsTranslator.TranslationLine(
                        "Hello",
                        listOf("Hello again"),
                        backingFirst = true
                    )
                )
            )
        )
    }

    @Test
    fun timedLyricsAreDetectedFromTheParagraphs() {
        assertTrue(LyricsTranslator.hasSync(ttml))

        val plain = "<tt itunes:timing=\"None\"><body><div><p>One line</p></div></body></tt>"
        assertFalse(LyricsTranslator.hasSync(plain))
    }

    @Test
    fun theDocumentLanguageIsRead() {
        assertEquals(
            "it-IT",
            LyricsTranslator.lyricsLanguage("<tt xmlns=\"x\" xml:lang=\"it-IT\"><body/></tt>")
        )
        assertNull(LyricsTranslator.lyricsLanguage("<tt><body/></tt>"))
    }

    @Test
    fun aTranslationInTheSystemLanguageIsDetected() {
        val translated = requireNotNull(
            LyricsTranslator.embedTranslations(
                ttml,
                listOf(
                    LyricsTranslator.TranslationLine("Ciao mondo"),
                    LyricsTranslator.TranslationLine("Seconda e ultima")
                ),
                "it"
            )
        )

        assertTrue(LyricsTranslator.hasTranslation(translated, "it"))
        assertTrue(LyricsTranslator.hasTranslation(translated, "it-IT"))
        assertFalse(LyricsTranslator.hasTranslation(translated, "en"))
        assertFalse(LyricsTranslator.hasTranslation(ttml, "it"))
    }

    @Test
    fun xmlTagsInsideCommentsAndProcessingInstructionsAreIgnored() {
        val source = "<tt xml:lang='it-IT'>" +
            "<!-- <tt xml:lang=\"en\"><p>fake</p></tt> -->" +
            "<?xml-stylesheet href=\"x\"?>" +
            "<head><metadata/></head><body><div>" +
            "<p begin='00:00:01.000' end='00:00:02.000'>Real &amp; line</p>" +
            "</div></body></tt>"

        assertEquals("it-IT", LyricsTranslator.lyricsLanguage(source))
        assertEquals(listOf("Real & line"), LyricsTranslator.lineTexts(source))
        assertTrue(LyricsTranslator.hasSync(source))
    }

    @Test
    fun uppercaseParagraphsAndSingleQuotedKeysAreTranslated() {
        val source = "<tt><head><metadata/></head><body><div>" +
            "<P begin='00:00:01.000' itunes:key=''>One &amp; two</P>" +
            "<p begin='00:00:02.000' end='00:00:03.000'>Two</p>" +
            "</div></body></tt>"

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                source,
                listOf(
                    LyricsTranslator.TranslationLine("Uno"),
                    LyricsTranslator.TranslationLine("Due")
                ),
                "it"
            )
        )

        assertTrue(out.contains("<P begin='00:00:01.000' itunes:key=\"L1\">One &amp; two</P>"))
        assertTrue(out.contains("<p begin='00:00:02.000' end='00:00:03.000' itunes:key=\"L2\">Two</p>"))
        assertTrue(out.contains("<text for=\"L1\">Uno</text>"))
        assertTrue(out.contains("<text for=\"L2\">Due</text>"))
    }

    @Test
    fun sidecarInsertionSkipsCommentsAndExpandsSelfClosingMetadata() {
        val source = "<tt><head><metadata>" +
            "<!-- <iTunesMetadata>fake</iTunesMetadata> -->" +
            "<iTunesMetadata/></metadata></head><body><div>" +
            "<p begin='00:00:01.000' end='00:00:02.000'>One</p>" +
            "</div></body></tt>"

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                source,
                listOf(LyricsTranslator.TranslationLine("Uno & due")),
                "it"
            )
        )

        assertTrue(out.contains("<!-- <iTunesMetadata>fake</iTunesMetadata> -->"))
        assertEquals(1, Regex("<translations\\b").findAll(out).count())
        assertTrue(out.contains("<text for=\"L1\">Uno &amp; due</text>"))
    }

    @Test
    fun stripTranslationsRemovesNestedAndSelfClosingRoleSpans() {
        val source = "<tt><body><div><p>" +
            "Hi <span ttm:role='x-translation' xml:lang='it'>Ciao " +
            "<span ttm:role='x-bg'>bg</span></span>" +
            "<span ttm:role=\"x-translation\"/>" +
            " end<!-- <span ttm:role=\"x-translation\">comment</span> --></p></div></body></tt>"

        val stripped = LyricsTranslator.stripTranslations(source)

        assertFalse(stripped.contains("Ciao"))
        assertFalse(stripped.contains("x-translation/"))
        assertTrue(stripped.contains("Hi  end"))
        assertTrue(stripped.contains("<!-- <span ttm:role=\"x-translation\">comment</span> -->"))
    }

    @Test
    fun commentedTranslationsDoNotCount() {
        val source = "<tt><body><div><p>" +
            "<!-- <span ttm:role=\"x-translation\" xml:lang=\"it\">Ciao</span> -->" +
            "<!-- <translations><translation xml:lang='it'><text>Ciao</text></translation></translations> -->" +
            "Hello</p></div></body></tt>"

        assertFalse(LyricsTranslator.hasTranslation(source, "it"))
    }

    @Test
    fun sidecarTranslationIsFoundWithSingleQuotesAndAttributeOrder() {
        val source = "<tt><head><metadata><iTunesMetadata>" +
            "<translations><translation automaticallyCreated=\"true\" xml:lang='it-IT'>" +
            "<text for='L1'>Ciao</text></translation></translations>" +
            "</iTunesMetadata></metadata></head><body><div><p>Hello</p></div></body></tt>"

        assertTrue(LyricsTranslator.hasTranslation(source, "it"))
        assertFalse(LyricsTranslator.hasTranslation(source, "en"))
    }

    @Test
    fun inlineTranslationCanContainNestedSpans() {
        val source = "<tt><body><div><p>Hello" +
            "<span ttm:role=\"x-translation\" xml:lang='it'>Ciao <span>mondo</span></span>" +
            "</p></div></body></tt>"

        assertTrue(LyricsTranslator.hasTranslation(source, "it"))
        assertFalse(LyricsTranslator.hasTranslation(source, "en"))
    }

    @Test
    fun anExistingEscapedKeyIsDecodedAndReEscapedInTheSidecar() {
        val source = "<tt><head><metadata/></head><body><div>" +
            "<p begin='00:00:01.000' end='00:00:02.000' itunes:key='L&amp;1'>One</p>" +
            "</div></body></tt>"

        val out = requireNotNull(
            LyricsTranslator.embedTranslations(
                source,
                listOf(LyricsTranslator.TranslationLine("Uno")),
                "it"
            )
        )

        assertTrue(out.contains("itunes:key='L&amp;1'"))
        assertTrue(out.contains("<text for=\"L&amp;1\">Uno</text>"))
    }

    @Test
    fun syncDetectionIgnoresCommentsAndAcceptsSingleQuotedBegin() {
        val untimed = "<tt><body><div>" +
            "<!-- <p begin='00:00:01.000'>x</p> --><p>one</p>" +
            "</div></body></tt>"
        assertFalse(LyricsTranslator.hasSync(untimed))

        val timed = "<tt><body><div><p begin='00:00:01.000'>one</p></div></body></tt>"
        assertTrue(LyricsTranslator.hasSync(timed))

        val none = "<tt lrc:timing='None'><body><div><p begin='00:00:01.000'>x</p></div></body></tt>"
        assertFalse(LyricsTranslator.hasSync(none))
    }
}
