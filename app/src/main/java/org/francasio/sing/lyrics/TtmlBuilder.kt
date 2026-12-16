package org.francasio.sing.lyrics

import java.util.Locale

/**
 * Writes Apple-shaped TTML for providers that only return LRC (LRCLIB, lrc.red, Unison `lrc`). Apple's own parser reads the result, so the document keeps the Apple namespaces and
 * the same `head/metadata/agent` + `p/span` structure.
 *
 * - Plain LRC becomes `itunes:timing="Line"` with bare `<p begin end>` paragraphs.
 * - Enhanced LRC (`[00:12.00]<00:12.00>word <00:12.30>word`) becomes
 *   `itunes:timing="Word"` with one `<span>` per word.
 *
 * Every time is written as `hh:mm:ss.mmm`. Some providers send bare seconds (`begin="11.476"`)
 * in their TTML, which is not a valid TTML clock value; [normalizeTimes] rewrites those.
 * [normalizeTimes] also turns numeric character references (`&#x27;`) back into plain text,
 * because Apple's parser shows them as they are.
 *
 * [repairShortEnds] mends machine-made word timing where the last word of a line ends at once.
 */
object TtmlBuilder {
    /**
     * One word with its own timing, as some providers send it in JSON. [spaceBefore] is false
     * for a piece that continues the word before it (Spicy Lyrics splits words in pieces).
     */
    data class TimedWord(
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val spaceBefore: Boolean = true
    )

    /** One lyric line with its own timing and, when the provider has it, word timing. */
    data class TimedLine(
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val words: List<TimedWord> = emptyList(),
        /**
         * Backing vocals sung with this line. Apple draws them inside the same `p`, smaller,
         * in a `span ttm:role="x-bg"`.
         */
        val background: List<TimedLine> = emptyList(),
        /**
         * A backing vocal with no main line of its own. Apple has only one background line per
         * paragraph and no way to show a standalone one, so it becomes a main line of the
         * "other" agent, wrapped in brackets.
         */
        val standaloneBackground: Boolean = false
    )

    /** The main singer. */
    private const val MAIN_AGENT = "v1"

    /** Standalone background lines, kept apart from the main singer. */
    private const val OTHER_AGENT = "v1000"

    /** A last word shorter than this counts as broken timing, not as a short word. */
    private const val SHORT_WORD_MS = 100L

    /** Length given to a broken last word, unless the next line comes sooner. */
    private const val REPAIRED_WORD_MS = 500L

    private val lineTag = Regex("""^\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]\s*(.*)$""")
    private val wordTag = Regex("""<(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?>""")
    private val clockValue = Regex("""^(\d{1,3}):(\d{1,2})(?::(\d{1,2}))?(?:[.,](\d{1,3}))?$""")
    private val countValue = Regex("""^(\d+(?:[.,]\d+)?)(ms|s|m|h)?$""")
    private val voiceValue = Regex("""^voice(\d+)$""", RegexOption.IGNORE_CASE)
    private val ttOpen = Regex("""<tt\b""", RegexOption.IGNORE_CASE)
    private val ttClose = Regex("""</tt\s*>""", RegexOption.IGNORE_CASE)
    private val paragraphClose = Regex("""</p\s*>""", RegexOption.IGNORE_CASE)
    private val spanOpen = Regex("""<span\b""", RegexOption.IGNORE_CASE)

    private val paragraphBlock = Regex("""<p\b[^>]*>[\s\S]*?</p\s*>""", RegexOption.IGNORE_CASE)
    private val divBlock = Regex("""<div\b[^>]*>[\s\S]*?</div\s*>""", RegexOption.IGNORE_CASE)
    private val divTag = Regex("""<div\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val openingParagraph = Regex("""<p\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val beginAttribute = Regex("""\bbegin\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val endAttribute = Regex("""(\bend\s*=\s*")([^"]*)(")""", RegexOption.IGNORE_CASE)
    private val spanOpeningTag = Regex("""<span\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val itunesMetadataOpen = Regex("""<iTunesMetadata\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val songwritersBlock = Regex("""<songwriters\b[^>]*>[\s\S]*?</songwriters>""", RegexOption.IGNORE_CASE)
    private val songwritersEmpty = Regex("""<songwriters\b[^>]*/>""", RegexOption.IGNORE_CASE)
    private val emptyItunesMetadata = Regex(
        """<iTunesMetadata\b[^>]*>\s*</iTunesMetadata>""",
        RegexOption.IGNORE_CASE
    )
    private val ttOpenTag = Regex("""<tt\b[^>]*>""", RegexOption.IGNORE_CASE)

    private const val ITUNES_NAMESPACE = "http://music.apple.com/lyric-ttml-internal"
    /** One line of NetEase word timing: `[startMs,durationMs](...)word ...`. */
    private val yrcLine = Regex("""^\[(\d+),(\d+)](.*)$""")

    /** One word stamp of NetEase word timing: `(startMs,durationMs,0)`. */
    private val yrcWord = Regex("""\((\d+),(\d+),\d+\)""")

    /**
     * NetEase puts credits at the top of a file, timed like lyrics: "作词 : …", "Producer: …".
     * Apple would show them as sung lines, so they are dropped.
     */
    private val creditLine = Regex(
        """(?i)^\s*(作词|作曲|编曲|制作人|出品|监制|混音|吉他|贝斯|弦乐|录音|词|曲|producer|composer|lyricist|arranger|written by|mixed by|mastered by|engineer|guitar|bass|drums|piano|keyboard|strings|vocals)\s*[:：]"""
    )

    private data class Chunk(val timeMs: Long, val text: String, val spaceBefore: Boolean)

    private class Line(
        val startMs: Long,
        val text: String,
        val chunks: List<Chunk>,
        /**
         * Time of a closing word stamp, `<00:05.05>` with no word after it. lrc.red and some
         * other writers end each line with one, and it marks the end of the last word.
         */
        val endHintMs: Long? = null
    )

    fun fromLrc(lrc: String?, fallbackDurationMs: Long): String? {
        if (lrc.isNullOrBlank()) return null

        val lines = lrc.lineSequence()
            .flatMap { parseLine(it).asSequence() }
            .filter { it.text.isNotBlank() }
            .sortedBy { it.startMs }
            .toList()
        if (lines.isEmpty()) return null

        val wordTimed = lines.any { it.chunks.isNotEmpty() }
        val builder = StringBuilder(4096)
        builder.append("<tt xmlns=\"http://www.w3.org/ns/ttml\"")
            .append(" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\"")
            .append(" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"")
            .append(" itunes:timing=\"").append(if (wordTimed) "Word" else "Line").append('"')
            .append(" xml:lang=\"und\">")
            .append("<head><metadata><ttm:agent type=\"person\" xml:id=\"v1\"/></metadata></head>")
            .append("<body><div>")

        lines.forEachIndexed { index, line ->
            val endMs = lineEnd(lines, index, fallbackDurationMs)
            val key = "L${index + 1}"
            builder.append("<p begin=\"").append(clock(line.startMs)).append('"')
                .append(" end=\"").append(clock(endMs)).append('"')
                .append(" itunes:key=\"").append(key).append('"')
                .append(" ttm:agent=\"v1\">")
            if (line.chunks.isEmpty()) {
                builder.append(escape(line.text))
            } else {
                line.chunks.forEachIndexed { chunkIndex, chunk ->
                    val chunkEnd = line.chunks.getOrNull(chunkIndex + 1)?.timeMs
                        ?: line.endHintMs
                        ?: endMs
                    if (chunk.spaceBefore) builder.append(' ')
                    builder.append("<span begin=\"").append(clock(chunk.timeMs))
                        .append("\" end=\"").append(clock(maxOf(chunkEnd, chunk.timeMs + 10L)))
                        .append("\">").append(escape(chunk.text)).append("</span>")
                }
            }
            builder.append("</p>")
        }

        builder.append("</div></body></tt>")
        return builder.toString()
    }

    /**
     * Writes TTML from lines a provider sent as JSON (LRCMux does). The shape is the same as
     * [fromLrc]: line timing when only lines are timed, word timing when the words are timed.
     * Words keep the order and the spaces the provider gives them.
     */
    fun fromTimedLines(lines: List<TimedLine>, songwriters: List<String> = emptyList()): String? {
        val kept = lines.filter {
            (it.text.isNotBlank() || it.background.isNotEmpty()) && it.endMs > it.startMs
        }
        if (kept.isEmpty()) return null
        val writers = songwriters.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val wordTimed = kept.any { line ->
            line.words.isNotEmpty() || line.background.any { it.words.isNotEmpty() }
        }
        val hasStandaloneBackground = kept.any { it.standaloneBackground }

        val builder = StringBuilder(4096)
        builder.append("<tt xmlns=\"http://www.w3.org/ns/ttml\"")
            .append(" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\"")
            .append(" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"")
            .append(" itunes:timing=\"").append(if (wordTimed) "Word" else "Line").append('"')
            .append(" xml:lang=\"und\">")
            .append("<head><metadata><ttm:agent type=\"person\" xml:id=\"")
            .append(MAIN_AGENT).append("\"/>")
        if (hasStandaloneBackground) {
            builder.append("<ttm:agent type=\"other\" xml:id=\"")
                .append(OTHER_AGENT).append("\"/>")
        }
        builder.append("</metadata></head>")
            .append("<body><div>")

        kept.forEachIndexed { index, line ->
            // A background vocal can end after its lead line, so the line holds both.
            val endMs = line.background.maxOfOrNull { it.endMs }
                ?.let { maxOf(it, line.endMs) } ?: line.endMs
            val agent = if (line.standaloneBackground) OTHER_AGENT else MAIN_AGENT
            builder.append("<p begin=\"").append(clock(line.startMs)).append('"')
                .append(" end=\"").append(clock(endMs)).append('"')
                .append(" itunes:key=\"L").append(index + 1).append('"')
                .append(" ttm:agent=\"").append(agent).append("\">")
            // Apple's guide: a background vocal that starts before the lead goes first.
            line.background.filter { it.startMs < line.startMs }
                .forEach { appendBackground(builder, it) }
            if (line.words.isEmpty()) {
                val text = line.text.trim()
                builder.append(escape(if (line.standaloneBackground) bracketed(text) else text))
            } else {
                appendWords(builder, line.words, bracketed = line.standaloneBackground)
            }
            line.background.filter { it.startMs >= line.startMs }
                .forEach { appendBackground(builder, it) }
            builder.append("</p>")
        }

        builder.append("</div></body></tt>")
        return setSongwriters(builder.toString(), writers)
    }

    /**
     * Sets Apple's writer metadata in a TTML document. Apple's parser reads the names from
     * `head/metadata/iTunesMetadata/songwriters` and shows them in its "Written by:" line.
     * An older songwriters block is replaced, so a wrong saved one is removed.
     */
    fun setSongwriters(ttml: String, songwriters: List<String>): String {
        val writers = songwriters.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ttml.isBlank()) return ttml
        var document = ttml
        if (songwritersBlock.containsMatchIn(document)) {
            document = songwritersBlock.replace(document, "")
        }
        if (songwritersEmpty.containsMatchIn(document)) {
            document = songwritersEmpty.replace(document, "")
        }
        if (emptyItunesMetadata.containsMatchIn(document)) {
            document = emptyItunesMetadata.replace(document, "")
        }
        if (writers.isEmpty()) return document

        val block = StringBuilder(256)
        block.append("<songwriters>")
        writers.forEach { writer ->
            block.append("<songwriter>").append(escape(writer)).append("</songwriter>")
        }
        block.append("</songwriters>")

        val metadataOpen = itunesMetadataOpen.find(document)
        if (metadataOpen != null) {
            val tag = metadataOpen.value
            if (tag.endsWith("/>")) {
                val expanded = tag.removeSuffix("/>") + ">" + block + "</iTunesMetadata>"
                return document.replaceRange(metadataOpen.range, expanded)
            }
            val close = document.indexOf("</itunesmetadata>", metadataOpen.range.last + 1, ignoreCase = true)
            if (close >= 0) {
                return document.substring(0, close) + block + document.substring(close)
            }
            val end = metadataOpen.range.last + 1
            return document.substring(0, end) + block + document.substring(end)
        }

        val wrapper = "<iTunesMetadata xmlns=\"" + ITUNES_NAMESPACE + "\">" +
            block + "</iTunesMetadata>"
        val metadataEnd = document.indexOf("</metadata>", ignoreCase = true)
        if (metadataEnd >= 0) {
            return document.substring(0, metadataEnd) + wrapper + document.substring(metadataEnd)
        }
        val headEnd = document.indexOf("</head>", ignoreCase = true)
        if (headEnd >= 0) {
            return document.substring(0, headEnd) + "<metadata>" + wrapper + "</metadata>" +
                document.substring(headEnd)
        }
        val root = ttOpenTag.find(document) ?: return document
        val end = root.range.last + 1
        return document.substring(0, end) + "<head><metadata>" + wrapper + "</metadata></head>" +
            document.substring(end)
    }

    /** Writes one group of background vocals inside its lead line, as Apple does. */
    private fun appendBackground(builder: StringBuilder, line: TimedLine) {
        builder.append("<span ttm:role=\"x-bg\" begin=\"").append(clock(line.startMs))
            .append("\" end=\"").append(clock(line.endMs)).append("\">")
        if (line.words.isEmpty()) {
            builder.append(escape(bracketed(line.text.trim())))
        } else {
            appendWords(builder, line.words, bracketed = true)
        }
        builder.append("</span>")
    }

    /**
     * Writes words with their spaces. A background group, or a standalone background line,
     * is wrapped in brackets, which is how Apple's own files mark it in the text.
     */
    private fun appendWords(builder: StringBuilder, words: List<TimedWord>, bracketed: Boolean) {
        var firstWord = true
        words.forEachIndexed { index, word ->
            if (!firstWord && word.spaceBefore) builder.append(' ')
            var text = word.text.trim()
            if (bracketed) {
                if (index == 0 && !text.startsWith("(")) text = "($text"
                if (index == words.lastIndex && !text.endsWith(")")) text = "$text)"
            }
            builder.append("<span begin=\"").append(clock(word.startMs))
                .append("\" end=\"").append(clock(maxOf(word.endMs, word.startMs + 10L)))
                .append("\">").append(escape(text)).append("</span>")
            firstWord = false
        }
    }

    private fun bracketed(text: String): String = when {
        text.isEmpty() -> text
        text.startsWith("(") && text.endsWith(")") -> text
        text.startsWith("(") -> "$text)"
        text.endsWith(")") -> "($text"
        else -> "($text)"
    }

    /**
     * Writes TTML from NetEase word timing (`yrc`), which gives every word a start and a
     * length. A file without word timing gives null; the caller then uses the plain LRC.
     */
    fun fromYrc(yrc: String?, fallbackDurationMs: Long): String? {
        if (yrc.isNullOrBlank()) return null
        val lines = ArrayList<TimedLine>()
        for (raw in yrc.lineSequence()) {
            val match = yrcLine.find(raw.trim()) ?: continue
            val start = match.groupValues[1].toLongOrNull() ?: continue
            val duration = match.groupValues[2].toLongOrNull() ?: 0L
            val body = match.groupValues[3]

            val stamps = yrcWord.findAll(body).toList()
            val words = ArrayList<TimedWord>()
            var previousTrailingSpace = false
            stamps.forEachIndexed { index, stamp ->
                val textStart = stamp.range.last + 1
                val textEnd = stamps.getOrNull(index + 1)?.range?.first ?: body.length
                if (textStart >= textEnd) return@forEachIndexed
                val wordText = body.substring(textStart, textEnd)
                if (wordText.isBlank()) {
                    // A whitespace-only gap between stamps is still a word boundary.
                    if (wordText.isNotEmpty()) previousTrailingSpace = true
                    return@forEachIndexed
                }
                val wordStart = stamp.groupValues[1].toLongOrNull() ?: return@forEachIndexed
                val wordLength = stamp.groupValues[2].toLongOrNull() ?: 0L
                // Preserve the provider's spacing: English words carry spaces, while CJK
                // words often sit back to back and must not gain a space between spans.
                val spaceBefore = words.isNotEmpty() &&
                    (previousTrailingSpace || wordText.firstOrNull()?.isWhitespace() == true)
                words.add(TimedWord(wordText, wordStart, wordStart + maxOf(wordLength, 10L), spaceBefore))
                previousTrailingSpace = wordText.lastOrNull()?.isWhitespace() == true
            }

            val text = if (words.isEmpty()) body.trim()
            else words.joinToString("") { it.text }.trim()
            if (text.isBlank() || isCreditLine(text)) continue
            val end = if (duration > 0L) start + duration
            else if (fallbackDurationMs > start) fallbackDurationMs
            else start + 4000L
            lines.add(TimedLine(text, start, end, words))
        }
        if (lines.isEmpty()) return null
        return fromTimedLines(lines.sortedBy { it.startMs })
    }

    /** Drops the credit lines NetEase writes at the top of a plain LRC file. */
    fun withoutCredits(lrc: String): String = lrc.lineSequence()
        .filterNot { isCreditLine(it.substringAfterLast(']')) }
        .joinToString("\n")

    private fun isCreditLine(text: String): Boolean = creditLine.containsMatchIn(text)

    /**
     * Rewrites every `begin`, `end` and `dur` value to `hh:mm:ss.mmm`, and decodes numeric
     * character references in the text.
     *
     * Apple's parser reads clock values; a raw number of seconds is not a valid TTML time.
     * Values that cannot be read are left alone.
     */
    fun normalizeTimes(ttml: String): String {
        if (ttml.isEmpty()) return ttml
        val times = XmlScan.rewriteAttributes(ttml) { xml, attribute ->
            val isTime = attribute.name.equals("begin", ignoreCase = true) ||
                attribute.name.equals("end", ignoreCase = true) ||
                attribute.name.equals("dur", ignoreCase = true)
            val fixed = if (isTime) clockValueOf(attribute.value) else null
            if (fixed == null) {
                null
            } else {
                xml.substring(attribute.start, attribute.valueStart) + fixed +
                    xml.substring(attribute.valueEnd, attribute.end)
            }
        }
        return decodeNumericReferencesInText(times)
    }

    /** Decodes numeric references in text nodes only; markup and comments stay untouched. */
    private fun decodeNumericReferencesInText(xml: String): String {
        if (xml.indexOf("&#") < 0) return xml
        val out = StringBuilder(xml.length)
        var cursor = 0
        for (token in XmlScan.tokens(xml)) {
            if (token.start > cursor) {
                out.append(XmlText.decodeNumericReferences(xml.substring(cursor, token.start)))
            }
            out.append(xml, token.start, token.end)
            cursor = token.end
        }
        if (cursor < xml.length) {
            out.append(XmlText.decodeNumericReferences(xml.substring(cursor)))
        }
        return out.toString()
    }

    /**
     * Some providers name their singers `voice1`, `voice2`... Apple names them `v1`, `v2`....
     * The player highlights word by word only for the names it knows, so a `voice1` line comes
     * out as a plain line; `v1` keeps its word timing.
     */
    fun normalizeAgents(ttml: String): String {
        if (!ttml.contains("voice", ignoreCase = true)) return ttml
        return XmlScan.rewriteAttributes(ttml) { xml, attribute ->
            val isAgent = attribute.name.equals("xml:id", ignoreCase = true) ||
                attribute.name.equals("ttm:agent", ignoreCase = true)
            val match = if (isAgent) voiceValue.matchEntire(attribute.value.trim()) else null
            if (match == null) {
                null
            } else {
                val replacement = "v" + match.groupValues[1]
                xml.substring(attribute.start, attribute.valueStart) + replacement +
                    xml.substring(attribute.valueEnd, attribute.end)
            }
        }
    }

    /**
     * Stretches a last word that ends almost at once, which machine-made timing often does
     * (lrc.red, for one). A broken last word gets [REPAIRED_WORD_MS]; when the next line starts
     * sooner than that, the word ends where the next line starts.
     *
     * Only the last span of a paragraph can be wrong this way: a short word inside a line is
     * followed by another word, so its short length is right.
     *
     * lrc.red also ends each `<p>` where its last word ends, so a repaired word needs the line
     * and its `<div>` to grow with it. A word that ends after its line is clipped back to the
     * line end by the player, and the word still ends at once.
     *
     * Only lrc.red's TTML goes through this, in [LyricsFetcher.fetch]. A normal last word is
     * longer than [SHORT_WORD_MS] and stays as it is.
     */
    fun repairShortEnds(ttml: String): String {
        if (!ttml.contains("<span", ignoreCase = true)) return ttml
        val blocks = paragraphBlock.findAll(ttml).toList()
        if (blocks.isEmpty()) return ttml
        val starts = blocks.map { block ->
            beginAttribute.find(block.value)?.let { millisOf(it.groupValues[1]) }
        }
        val out = StringBuilder(ttml.length + 256)
        var cursor = 0
        blocks.forEachIndexed { index, block ->
            out.append(ttml, cursor, block.range.first)
            out.append(repairParagraph(block.value, starts.getOrNull(index + 1)))
            cursor = block.range.last + 1
        }
        out.append(ttml, cursor, ttml.length)
        return extendSectionEnds(out.toString())
    }

    private fun repairParagraph(paragraph: String, nextLineMs: Long?): String {
        var lastSpan: MatchResult? = null
        var lastBegin: Long? = null
        var lastEnd: Long? = null
        for (span in spanOpeningTag.findAll(paragraph)) {
            val begin = beginAttribute.find(span.value)?.let { millisOf(it.groupValues[1]) } ?: continue
            val end = endAttribute.find(span.value)?.let { millisOf(it.groupValues[2]) } ?: continue
            lastSpan = span
            lastBegin = begin
            lastEnd = end
        }
        val span = lastSpan ?: return paragraph
        val begin = lastBegin ?: return paragraph
        if ((lastEnd ?: return paragraph) - begin >= SHORT_WORD_MS) return paragraph

        var fixedEnd = begin + REPAIRED_WORD_MS
        val lineEnd = openingParagraph.find(paragraph)
            ?.let { tag -> endAttribute.find(tag.value)?.let { millisOf(it.groupValues[2]) } }
        // Only the next line limits the repair. The line's own end holds the broken value.
        val limit = nextLineMs?.takeIf { it > begin }
        if (limit != null && fixedEnd > limit) fixedEnd = limit
        if (fixedEnd <= begin) return paragraph

        val tag = span.value
        val endMatch = endAttribute.find(tag) ?: return paragraph
        val fixedTag = tag.replaceRange(
            endMatch.range,
            endMatch.groupValues[1] + clock(fixedEnd) + endMatch.groupValues[3]
        )
        var fixed = paragraph.replaceRange(span.range, fixedTag)
        // The line tag sits before the span, so its range is still valid after that edit.
        val lineTag = openingParagraph.find(paragraph)
        val lineEndMatch = lineTag?.let { endAttribute.find(it.value) }
        if (lineTag != null && lineEndMatch != null && lineEnd != null && fixedEnd > lineEnd) {
            val fixedLineTag = lineTag.value.replaceRange(
                lineEndMatch.range,
                lineEndMatch.groupValues[1] + clock(fixedEnd) + lineEndMatch.groupValues[3]
            )
            fixed = fixed.replaceRange(lineTag.range, fixedLineTag)
        }
        return fixed
    }

    /** Grows a `<div>` end to hold a line that grew with its repaired last word. */
    private fun extendSectionEnds(ttml: String): String {
        if (!ttml.contains("<div", ignoreCase = true)) return ttml
        return divBlock.replace(ttml) { block ->
            val text = block.value
            val open = divTag.find(text) ?: return@replace text
            val tag = open.value
            val endMatch = endAttribute.find(tag) ?: return@replace text
            val containerEnd = millisOf(endMatch.groupValues[2]) ?: return@replace text
            val lastLineEnd = paragraphBlock.findAll(text)
                .mapNotNull { p ->
                    openingParagraph.find(p.value)?.let { lineTag ->
                        endAttribute.find(lineTag.value)?.let { lineEnd ->
                            millisOf(lineEnd.groupValues[2])
                        }
                    }
                }
                .maxOrNull() ?: return@replace text
            if (lastLineEnd <= containerEnd) return@replace text
            val fixedTag = tag.replaceRange(
                endMatch.range,
                endMatch.groupValues[1] + clock(lastLineEnd) + endMatch.groupValues[3]
            )
            text.replaceRange(open.range, fixedTag)
        }
    }

    /**
     * lrc.red writes its own namespace (`lrc:timing="Word"`, `lrc:key`). Apple's parser looks
     * for the `itunes:` names instead, so the declaration and the prefixes are renamed.
     */
    fun adoptAppleNamespace(ttml: String): String {
        if (!ttml.contains("xmlns:lrc", ignoreCase = true)) return ttml
        val out = StringBuilder(ttml.length)
        var cursor = 0
        for (token in XmlScan.tokens(ttml)) {
            if (token.start > cursor) out.append(ttml, cursor, token.start)
            if (token.kind == XmlMarkupKind.TAG && token.tag != null) {
                out.append(rewriteLrcTag(ttml, token))
            } else {
                out.append(ttml, token.start, token.end)
            }
            cursor = token.end
        }
        if (cursor < ttml.length) out.append(ttml, cursor, ttml.length)
        return out.toString()
    }

    private fun rewriteLrcTag(xml: String, token: XmlToken): String {
        val tag = token.tag ?: return xml.substring(token.start, token.end)
        val raw = xml.substring(token.start, token.end)
        val removals = tag.attributes
            .filter { it.name.equals("lrc:byModel", ignoreCase = true) }
            .map { attribute ->
                var start = attribute.start - token.start
                while (start > 0 && raw[start - 1].isWhitespace()) start--
                start to (attribute.end - token.start)
            }
            .sortedBy { it.first }
        val filtered = if (removals.isEmpty()) {
            raw
        } else {
            buildString {
                var position = 0
                for ((start, end) in removals) {
                    if (start < position) continue
                    append(raw, position, start)
                    position = end
                }
                append(raw, position, raw.length)
            }
        }
        return filtered
            .replace("http://lrc.red/lyric-ttml-internal", ITUNES_NAMESPACE)
            .replace("xmlns:lrc", "xmlns:itunes")
            .replace("lrc:", "itunes:")
    }

    /** True when [text] looks like a TTML document Apple's parser can read. */
    fun looksLikeTtml(text: String?): Boolean =
        !text.isNullOrBlank() && ttOpen.containsMatchIn(text) && ttClose.containsMatchIn(text)

    /**
     * True when at least one line of this TTML has two or more timed words. Line-level TTML
     * carries one span per line, or none at all.
     */
    fun hasWordTiming(ttml: String): Boolean =
        paragraphClose.split(ttml).any { line -> spanOpen.findAll(line).take(2).count() > 1 }

    private fun clockValueOf(raw: String): String? = millisOf(raw)?.let { clock(it) }

    /** Reads a clock value (`0:20.835`, `00:00:20.835`) or a count (`10.5s`) as milliseconds. */
    private fun millisOf(raw: String): Long? {
        val value = raw.trim()
        if (value.isEmpty()) return null

        clockValue.find(value)?.let { match ->
            val first = match.groupValues[1].toLongOrNull() ?: return null
            val second = match.groupValues[2].toLongOrNull() ?: return null
            val third = match.groupValues[3]
            val millis = fractionMillis(match.groupValues[4])
            return if (third.isEmpty()) {
                first * 60_000L + second * 1_000L + millis
            } else {
                val seconds = third.toLongOrNull() ?: return null
                first * 3_600_000L + second * 60_000L + seconds * 1_000L + millis
            }
        }

        countValue.find(value)?.let { match ->
            val number = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val ms = when (match.groupValues[2]) {
                "ms" -> number
                "m" -> number * 60_000.0
                "h" -> number * 3_600_000.0
                else -> number * 1_000.0
            }
            return ms.toLong()
        }
        return null
    }

    private fun fractionMillis(raw: String): Long = when (raw.length) {
        0 -> 0L
        1 -> raw.toLongOrNull()?.times(100L) ?: 0L
        2 -> raw.toLongOrNull()?.times(10L) ?: 0L
        else -> raw.take(3).toLongOrNull() ?: 0L
    }

    private fun lineEnd(lines: List<Line>, index: Int, fallbackDurationMs: Long): Long {
        val line = lines[index]
        val next = lines.getOrNull(index + 1)?.startMs
        if (next != null && next > line.startMs) return next
        if (fallbackDurationMs > line.startMs) return fallbackDurationMs
        return line.startMs + 4000L
    }

    private fun parseLine(raw: String): List<Line> {
        var rest = raw.trim().trimStart('\uFEFF').trimStart()
        val starts = ArrayList<Long>(1)
        while (true) {
            val match = lineTag.find(rest) ?: break
            val minutes = match.groupValues[1].toLongOrNull() ?: break
            val seconds = match.groupValues[2].toLongOrNull() ?: break
            starts.add(minutes * 60_000L + seconds * 1000L + fractionMillis(match.groupValues[3]))
            rest = match.groupValues[4].trimStart()
            if (rest.isEmpty()) break
        }
        if (starts.isEmpty()) return emptyList()
        val body = rest.trim()
        if (body.isEmpty()) return emptyList()

        val chunks = mutableListOf<Chunk>()
        var endHint: Long? = null
        var spaceAfterPrevious = false
        val matches = wordTag.findAll(body).toList()
        if (matches.isNotEmpty()) {
            val prefixEnd = matches.first().range.first
            if (prefixEnd > 0) {
                val rawPrefix = body.substring(0, prefixEnd)
                val prefixText = rawPrefix.trim()
                if (prefixText.isNotEmpty()) {
                    chunks.add(Chunk(starts.first(), prefixText, false))
                    spaceAfterPrevious = rawPrefix.lastOrNull()?.isWhitespace() == true
                }
            }
            matches.forEachIndexed { index, wordMatch ->
                val wordStart = timeOf(wordMatch) ?: return@forEachIndexed
                val textStart = (wordMatch.range.last + 1).coerceAtMost(body.length)
                val textEnd = (matches.getOrNull(index + 1)?.range?.first ?: body.length)
                    .coerceAtMost(body.length)
                val rawText = body.substring(textStart, textEnd)
                val text = rawText.trim()
                if (text.isEmpty()) {
                    // A whitespace-only gap between stamps still separates two words.
                    if (rawText.isNotEmpty()) spaceAfterPrevious = true
                    // A stamp with no word after it closes the line, e.g. `<00:05.05>`.
                    if (index == matches.lastIndex) endHint = wordStart
                } else {
                    val leadingSpace = rawText.firstOrNull()?.isWhitespace() == true
                    val spaceBefore = chunks.isNotEmpty() && (spaceAfterPrevious || leadingSpace)
                    chunks.add(Chunk(wordStart, text, spaceBefore))
                    spaceAfterPrevious = rawText.lastOrNull()?.isWhitespace() == true
                }
            }
        }
        val plain = if (chunks.isEmpty()) {
            body
        } else {
            chunks.joinToString("") { chunk ->
                (if (chunk.spaceBefore) " " else "") + chunk.text
            }.trim()
        }
        return starts.map { Line(it, plain, chunks, endHint) }
    }

    private fun timeOf(match: MatchResult): Long? {
        val minutes = match.groupValues[1].toLongOrNull() ?: return null
        val seconds = match.groupValues[2].toLongOrNull() ?: return null
        return minutes * 60_000L + seconds * 1000L + fractionMillis(match.groupValues[3])
    }

    /** `hh:mm:ss.mmm`, the clock form Apple's TTML uses. */
    private fun clock(ms: Long): String {
        val total = maxOf(0L, ms)
        val hours = total / 3_600_000L
        val minutes = (total / 60_000L) % 60L
        val seconds = (total % 60_000L) / 1000.0
        return String.format(Locale.US, "%02d:%02d:%06.3f", hours, minutes, seconds)
    }

    private fun escape(text: String): String = XmlText.escape(text)
}
