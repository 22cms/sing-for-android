package org.francasio.sing.lyrics

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Translates the sung lines of an Apple TTML document and writes the translation back into the
 * same document.
 *
 * Two routes, the same two YouLy+ uses (see `docs/YOULYPLUS_TRANSLATION.md`):
 *  - Google, keyless: one request per line, on `translate.googleapis.com`.
 *  - Gemini: the whole song in one request, with the user's own key and model.
 *
 * The translation goes into Apple's own sidecar, `head/metadata/iTunesMetadata/translations`,
 * one `text` element per line, linked by the `itunes:key` of its paragraph. Apple's files carry
 * translations that way, so Apple's parser and views read it. A paragraph without a key gets
 * one, `L1`, `L2`, ..., in document order.
 *
 * Backing vocals stay apart from the lead words: they are read from the `ttm:role="x-bg"`
 * spans of the line, translated apart, and written back inside an `x-bg` span of the `text`,
 * where Apple draws them on the backing vocal line. A parenthesized phrase of the lead line is
 * not a backing vocal and keeps its place in the lead words.
 *
 * Only translations are replaced. Romanization and transliteration data stay in the document,
 * because they live in their own `transliterations` block and in inline `x-roman` spans.
 *
 * Every method is blocking: call it from a background thread. A null result means no usable
 * translation came back, so the caller must keep the lyrics it has.
 */
object LyricsTranslator {
    /** Model asked for when the user has not picked one. */
    const val DEFAULT_MODEL = "gemini-flash-lite-latest"

    /**
     * Models the user can pick in Settings, newest first. The `-latest` names follow whatever
     * Google ships as the stable Flash and Flash-Lite. The list is fixed here because the
     * Gemini API only lists models that the key in use may call.
     *
     * Checked against https://ai.google.dev/gemini-api/docs/models on 14 December 2026.
     * The Gemini 2.5 models route to other models now, so they are gone from this list.
     */
    val MODELS = listOf(
        "gemini-flash-latest",
        "gemini-flash-lite-latest",
        "gemini-4-carbon",
        "gemini-4-neon",
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3.5-flash-lite"
    )

    private const val GOOGLE_URL = "https://translate.googleapis.com/translate_a/single"
    private const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val ITUNES_NAMESPACE = "http://music.apple.com/lyric-ttml-internal"
    private const val USER_AGENT = "SingXposed/1.0 (Android)"
    private const val TIMEOUT_MS = 20_000

    /** Google is asked once per line; this many requests run at the same time. */
    private const val GOOGLE_LANES = 4

    /** Gemini refuses song text unless its filters are told not to judge it. */
    private val GEMINI_SAFETY = listOf(
        "HARM_CATEGORY_HARASSMENT",
        "HARM_CATEGORY_HATE_SPEECH",
        "HARM_CATEGORY_SEXUALLY_EXPLICIT",
        "HARM_CATEGORY_DANGEROUS_CONTENT"
    )

    private val paragraph = Regex("""<p\b[^>]*>[\s\S]*?</p>""")
    private val openTag = Regex("""<p\b[^>]*>""")
    private val ttOpenTag = Regex("""<tt\b[^>]*>""")
    private val keyAttribute = Regex("""\bitunes:key\s*=\s*"([^"]*)"""")
    private val anyTag = Regex("""<[^>]+>""")
    private val whitespace = Regex("""\s+""")
    private val roleAttribute = Regex("""\bttm:role\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
    private val itunesMetadataOpen = Regex("""<iTunesMetadata\b[^>]*>""", RegexOption.IGNORE_CASE)

    private const val CLOSE_PARAGRAPH = "</p>"

    private val translationsBlock = Regex(
        """<translations\b[^>]*>[\s\S]*?</translations>""",
        RegexOption.IGNORE_CASE
    )
    private val translationBlock = Regex(
        """<translation\b[^>]*>[\s\S]*?</translation>""",
        RegexOption.IGNORE_CASE
    )
    private val translationLanguage = Regex(
        """<translation\b[^>]*\bxml:lang\s*=\s*"([^"]*)"[^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val translationText = Regex(
        """<text\b[^>]*>([\s\S]*?)</text>""",
        RegexOption.IGNORE_CASE
    )
    private val inlineTranslationSpan = Regex(
        """<span\b[^>]*\bttm:role\s*=\s*"x-translation"[^>]*>[\s\S]*?</span>""",
        RegexOption.IGNORE_CASE
    )
    private val xmlLanguageAttribute = Regex(
        """\bxml:lang\s*=\s*"([^"]*)"""",
        RegexOption.IGNORE_CASE
    )
    private val timingAttribute = Regex(
        """\bitunes:timing\s*=\s*"([^"]*)"""",
        RegexOption.IGNORE_CASE
    )
    private val paragraphBegin = Regex("""<p\b[^>]*\bbegin\s*=""", RegexOption.IGNORE_CASE)
    private val ttLanguage = Regex(
        """<tt\b[^>]*\bxml:lang\s*=\s*"([^"]*)"""",
        RegexOption.IGNORE_CASE
    )

    /** Which service produced a translation. */
    enum class Provider { GEMINI, GOOGLE }

    /** Why Gemini was skipped or did not produce the translation. */
    enum class GeminiFailure { MISSING_KEY, REQUEST_FAILED }

    /** The translated document plus which route produced it. */
    data class TranslationResult(
        val ttml: String? = null,
        val provider: Provider? = null,
        val geminiFailure: GeminiFailure? = null,
        /** True when Gemini was requested but Google Translate answered instead. */
        val fallbackUsed: Boolean = false
    )

    /** One line of a song, apart from the other lines. */
    data class TranslationLine(
        /** The lead words, without the backing vocals. */
        val text: String,
        /** The backing vocal groups of the line, without brackets and apart from each other. */
        val backing: List<String> = emptyList(),
        /** True when the backing vocals start before the lead words in the source line. */
        val backingFirst: Boolean = false
    )

    /** One lyric paragraph of a TTML document. */
    private data class Paragraph(
        /** Offset of the opening tag in the document. */
        val start: Int,
        val openTag: String,
        /** Lead words of the line, as plain text. */
        val text: String,
        val backing: List<String>,
        val backingFirst: Boolean,
        /** Key that links the line to its translation; made up when the file has none. */
        val key: String
    )

    /** The words of one element of a line, and which part of the line they belong to. */
    private enum class Part { LEAD, BACKING, AUXILIARY }

    /**
     * Translates every line of [ttml] into [targetLanguage] (a BCP-47 code such as `it`) and
     * returns the same document with the translation added, or null when nothing usable came
     * back. Gemini is asked only when [useGemini] is set and [geminiKey] is not blank; every
     * other case, and every Gemini failure, goes to Google.
     *
     * [title] and [artist] go to Gemini as song context, so the model can work out who sings
     * and keep the singer's gender right in gendered languages.
     */
    fun translate(
        ttml: String,
        targetLanguage: String,
        geminiKey: String = "",
        model: String = DEFAULT_MODEL,
        useGemini: Boolean = false,
        title: String = "",
        artist: String = ""
    ): String? = translateWithResult(
        ttml, targetLanguage, geminiKey, model, useGemini, title, artist
    ).ttml

    /**
     * Same as [translate], with the route and Gemini failure reported so callers can tell the
     * user when Google Translate answered as a fallback.
     */
    fun translateWithResult(
        ttml: String,
        targetLanguage: String,
        geminiKey: String = "",
        model: String = DEFAULT_MODEL,
        useGemini: Boolean = false,
        title: String = "",
        artist: String = ""
    ): TranslationResult {
        if (ttml.isBlank()) return TranslationResult()
        val language = targetLanguage.trim().ifEmpty { "en" }
        // A second translation starts from the words, never from the first translation.
        val source = stripTranslations(ttml)
        val lines = paragraphs(source)
            .map { TranslationLine(it.text, it.backing, it.backingFirst) }
            .filter { it.text.isNotEmpty() || it.backing.isNotEmpty() }
        if (lines.isEmpty()) return TranslationResult()

        val geminiWanted = useGemini && geminiKey.isNotBlank()
        var geminiFailure = when {
            useGemini && !geminiWanted -> GeminiFailure.MISSING_KEY
            else -> null
        }
        val geminiTranslation = if (geminiWanted) {
            gemini(lines, language, geminiKey, model, title, artist, lyricsLanguage(source).orEmpty())
        } else {
            null
        }
        if (geminiWanted && geminiTranslation == null) {
            geminiFailure = GeminiFailure.REQUEST_FAILED
        }

        val fromGemini = geminiTranslation != null
        val translated = geminiTranslation ?: google(lines, language)
        if (translated == null || translated.size != lines.size) {
            return TranslationResult(geminiFailure = geminiFailure)
        }
        val embedded = embedTranslations(source, translated, language)
        if (embedded == null) return TranslationResult(geminiFailure = geminiFailure)
        val provider = if (fromGemini) Provider.GEMINI else Provider.GOOGLE
        return TranslationResult(
            ttml = embedded,
            provider = provider,
            geminiFailure = geminiFailure,
            // Gemini was requested (with a key or missing one) but Google answered.
            fallbackUsed = useGemini && !fromGemini
        )
    }

    /**
     * The document without the translations it carried before. A previous translation is
     * dropped, so the lines are translated again from the words they were sung in.
     *
     * Romanization is not a translation: the `transliterations` block of the iTunes metadata
     * and the inline `x-roman` spans stay, because Apple shows them next to the words.
     */
    internal fun stripTranslations(ttml: String): String =
        removeRoleSpans(ttml.replace(translationsBlock, ""), "x-translation")

    /** Plain text of the lead words of every paragraph of [ttml], in document order. */
    internal fun lineTexts(ttml: String): List<String> =
        paragraphs(ttml).map { it.text }.filter { it.isNotEmpty() }

    /** The `xml:lang` of the document, or null when it does not say one. */
    internal fun lyricsLanguage(ttml: String): String? =
        ttLanguage.find(ttml)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    /**
     * True when [ttml] has timed lines. Apple Music shows translations only on the timed page,
     * so the un-synced page must not get a translation button.
     */
    internal fun hasSync(ttml: String): Boolean {
        val timing = timingAttribute.find(ttml)?.groupValues?.get(1)?.trim()?.lowercase()
        if (timing == "none") return false
        if (timing == "line" || timing == "word") return true
        return paragraphBegin.containsMatchIn(ttml)
    }

    /**
     * True when [ttml] already holds a translation in [language], in Apple's sidecar or in
     * inline `x-translation` spans. The language is compared on its base code, so `it` matches
     * `it-IT`.
     */
    internal fun hasTranslation(ttml: String, language: String): Boolean {
        val target = baseLanguage(language)
        if (target.isEmpty()) return false
        for (block in translationBlock.findAll(ttml)) {
            val tag = translationLanguage.find(block.value)?.groupValues?.get(1) ?: continue
            if (baseLanguage(tag) != target) continue
            if (translationText.findAll(block.value).any { it.groupValues[1].isNotBlank() }) {
                return true
            }
        }
        for (span in inlineTranslationSpan.findAll(ttml)) {
            val openTag = span.value.substringBefore('>')
            val tag = xmlLanguageAttribute.find(openTag)?.groupValues?.get(1)
            if (tag != null && baseLanguage(tag) == target) {
                val body = span.value.substringAfter('>', "").trimEnd()
                    .removeSuffix("</span>").trim()
                if (body.isNotEmpty()) return true
            }
        }
        return false
    }

    private fun baseLanguage(language: String): String =
        language.trim().replace('_', '-').substringBefore('-').lowercase()

    /**
     * The document with one translation per line, in order, written into Apple's sidecar. Lines
     * that keep no text are left without a translation. Backing vocals are written inside an
     * `x-bg` span of the same `text`, without touching the transliterations of the document.
     */
    internal fun embedTranslations(
        ttml: String,
        translations: List<TranslationLine>,
        language: String
    ): String? {
        val lines = paragraphs(ttml)
        if (lines.isEmpty()) return null

        val entries = ArrayList<Pair<String, TranslationLine>>(lines.size)
        var taken = 0
        for (line in lines) {
            if (line.text.isEmpty() && line.backing.isEmpty()) continue
            val translation = translations.getOrNull(taken) ?: return null
            taken++
            if (translation.text.isBlank() && translation.backing.isEmpty()) continue
            entries.add(line.key to translation)
        }
        if (entries.isEmpty()) return null

        val builder = StringBuilder(ttml.length + 4096)
        var cursor = 0
        for (line in lines) {
            builder.append(ttml, cursor, line.start)
            builder.append(withKey(line.openTag, line.key))
            cursor = line.start + line.openTag.length
        }
        builder.append(ttml, cursor, ttml.length)

        // The namespace is said again on the block, so it fits in an iTunes block that another
        // namespace already opened.
        // `automaticallyCreated="true"` is Apple's marker for a translation its machine made,
        // not one a person wrote. Apple's TTML parser reads it on the translation element, and
        // shows the machine-translation notice when it is there.
        val block = StringBuilder(512)
        block.append("<translations xmlns=\"").append(ITUNES_NAMESPACE).append("\">")
            .append("<translation type=\"subtitle\" xml:lang=\"").append(escape(language))
            .append("\" automaticallyCreated=\"true\">")
        for ((key, line) in entries) {
            block.append("<text for=\"").append(escape(key)).append("\">")
                .append(sidecarText(line)).append("</text>")
        }
        block.append("</translation></translations>")
        val sidecar = "<iTunesMetadata xmlns=\"" + ITUNES_NAMESPACE + "\">" + block +
            "</iTunesMetadata>"

        // Romanization and other metadata share the iTunes block: keep the block, add to it.
        val existing = itunesMetadataOpen.find(builder)
        if (existing != null) {
            if (existing.value.endsWith("/>")) {
                builder.replace(existing.range.first, existing.range.last + 1, sidecar)
            } else {
                builder.insert(existing.range.last + 1, block)
            }
            return builder.toString()
        }

        // Apple keeps the sidecar in the head metadata; add it where Apple puts it.
        val metadataEnd = builder.indexOf("</metadata>", ignoreCase = true)
        if (metadataEnd >= 0) {
            builder.insert(metadataEnd, sidecar)
            return builder.toString()
        }
        val headEnd = builder.indexOf("</head>", ignoreCase = true)
        if (headEnd >= 0) {
            builder.insert(headEnd, "<metadata>" + sidecar + "</metadata>")
            return builder.toString()
        }
        val root = ttOpenTag.find(builder) ?: return null
        builder.insert(root.range.last + 1, "<head><metadata>" + sidecar + "</metadata></head>")
        return builder.toString()
    }

    /** The `text` content of one translated line: the lead words, then the backing vocals. */
    private fun sidecarText(line: TranslationLine): String {
        val lead = escape(line.text.trim())
        val groups = line.backing.map { it.trim() }.filter { it.isNotEmpty() }
        if (groups.isEmpty()) return lead
        val backing = "<span ttm:role=\"x-bg\">" +
            escape(groups.joinToString(" ") { "($it)" }) + "</span>"
        return when {
            lead.isEmpty() -> backing
            line.backingFirst -> backing + " " + lead
            else -> lead + " " + backing
        }
    }

    /** Every paragraph with its opening tag, its lead words, its backing vocals and its key. */
    private fun paragraphs(ttml: String): List<Paragraph> {
        val matches = paragraph.findAll(ttml).toList()
        val usedKeys = HashSet<String>()
        for (match in matches) {
            val open = openTag.find(match.value)?.value ?: continue
            val key = keyAttribute.find(open)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            if (key != null) usedKeys.add(key)
        }
        val found = ArrayList<Paragraph>(matches.size)
        var nextKey = 1
        for (match in matches) {
            val block = match.value
            val open = openTag.find(block) ?: continue
            val inner = block.substring(open.value.length, block.length - CLOSE_PARAGRAPH.length)
            val existing = keyAttribute.find(open.value)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() }
            val key = existing ?: run {
                while ("L$nextKey" in usedKeys) nextKey++
                val generated = "L$nextKey"
                usedKeys.add(generated)
                nextKey++
                generated
            }
            val words = lineWords(inner)
            found.add(
                Paragraph(
                    match.range.first,
                    open.value,
                    words.text,
                    words.backing,
                    words.backingFirst,
                    key
                )
            )
        }
        return found
    }

    /** One line of a paragraph, split into its lead words and its backing vocal groups. */
    private data class LineWords(
        val text: String,
        val backing: List<String>,
        val backingFirst: Boolean
    )

    /**
     * Reads the lead words and the backing vocals of one line. A `ttm:role="x-bg"` span is a
     * backing vocal, a `x-translation` or `x-roman` span is neither, and every other word is a
     * lead word, brackets included: a bracketed phrase of the lead line stays in the lead line.
     */
    private fun lineWords(markup: String): LineWords {
        val lead = StringBuilder()
        val backing = ArrayList<String>()
        var group: StringBuilder? = null
        var backingFirst = false
        var sawLead = false

        fun closeGroup() {
            val text = group ?: return
            group = null
            val words = unbracket(decode(text.toString()).replace(whitespace, " ").trim())
            if (words.isNotEmpty()) backing.add(words)
        }

        for ((part, words) in parts(markup)) {
            if (part == Part.BACKING) {
                val current = group ?: StringBuilder().also {
                    group = it
                    if (backing.isEmpty() && !sawLead) backingFirst = true
                }
                current.append(words)
            } else {
                closeGroup()
                if (part == Part.LEAD) {
                    lead.append(words)
                    if (words.isNotBlank()) sawLead = true
                }
            }
        }
        closeGroup()

        return LineWords(
            decode(lead.toString()).replace(whitespace, " ").trim(),
            backing,
            backingFirst
        )
    }

    /**
     * Every piece of text of a line, with the part of the line it belongs to. Tags are dropped;
     * the role of the span that holds a piece tells where the piece belongs.
     */
    private fun parts(markup: String): List<Pair<Part, String>> {
        val pieces = ArrayList<Pair<Part, String>>()
        val roles = ArrayList<String?>()
        var position = 0
        for (match in anyTag.findAll(markup)) {
            if (match.range.first > position) {
                pieces.add(partOf(roles) to markup.substring(position, match.range.first))
            }
            val tag = match.value
            if (tag.startsWith("</")) {
                if (roles.isNotEmpty()) roles.removeAt(roles.lastIndex)
            } else if (tag.startsWith("<?") || tag.startsWith("<!")) {
                // Processing instructions, comments and doctypes do not open spans.
            } else if (!tag.endsWith("/>")) {
                roles.add(roleAttribute.find(tag)?.groupValues?.get(1)?.lowercase())
            }
            position = match.range.last + 1
        }
        if (position < markup.length) pieces.add(partOf(roles) to markup.substring(position))
        return pieces
    }

    /** The part of the line a piece of text belongs to, from the open spans around it. */
    private fun partOf(roles: List<String?>): Part = when {
        roles.any { it == "x-translation" || it == "x-roman" } -> Part.AUXILIARY
        roles.any { it == "x-bg" } -> Part.BACKING
        else -> Part.LEAD
    }

    /** The document without the spans of [role], nested spans included. */
    private fun removeRoleSpans(ttml: String, role: String): String {
        val kept = StringBuilder(ttml.length)
        val stack = ArrayList<Boolean>()
        var cutStart = -1
        var cutDepth = 0
        var position = 0
        for (match in anyTag.findAll(ttml)) {
            val tag = match.value
            if (tag.startsWith("<?") || tag.startsWith("<!")) {
                continue
            }
            if (tag.startsWith("</")) {
                val wasRole = if (stack.isEmpty()) false else stack.removeAt(stack.lastIndex)
                if (wasRole) {
                    cutDepth--
                    if (cutDepth == 0) {
                        kept.append(ttml, position, cutStart)
                        position = match.range.last + 1
                    }
                }
            } else if (!tag.endsWith("/>")) {
                val isRole = roleAttribute.find(tag)?.groupValues?.get(1)
                    ?.equals(role, ignoreCase = true) == true
                if (isRole) {
                    if (cutDepth == 0) cutStart = match.range.first
                    cutDepth++
                }
                stack.add(isRole)
            }
        }
        kept.append(ttml, position, ttml.length)
        return kept.toString()
    }

    /** Backing vocals are bracketed by convention; the brackets are added back on the way out. */
    private fun unbracket(text: String): String =
        if (text.length >= 2 && text.startsWith("(") && text.endsWith(")")) {
            text.substring(1, text.length - 1).trim()
        } else {
            text
        }

    /** The opening tag with the key of the line, added when the file has none. */
    private fun withKey(openTagText: String, key: String): String {
        val match = keyAttribute.find(openTagText)
        if (match != null) {
            if (match.groupValues[1].isNotBlank()) return openTagText
            return openTagText.substring(0, match.range.first) +
                "itunes:key=\"" + escape(key) + "\"" +
                openTagText.substring(match.range.last + 1)
        }
        return openTagText.dropLast(1) + " itunes:key=\"" + escape(key) + "\">"
    }

    private fun decode(value: String): String = XmlText.decode(value)

    private fun escape(value: String): String = XmlText.escape(value)

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /**
     * Google, one request per text, a few at the same time. Blank texts get a blank answer.
     * Null on any failed request.
     */
    private fun google(lines: List<TranslationLine>, language: String): List<TranslationLine>? {
        val texts = ArrayList<String>(lines.size + 4)
        for (line in lines) {
            texts.add(line.text)
            texts.addAll(line.backing)
        }
        val answers = googleTexts(texts, language) ?: return null
        var cursor = 0
        return lines.map { line ->
            val text = answers[cursor++]
            val backing = line.backing.map { answers[cursor++] }
            TranslationLine(text, backing, line.backingFirst)
        }
    }

    private fun googleTexts(texts: List<String>, language: String): List<String>? {
        val answers = arrayOfNulls<String>(texts.size)
        val indexes = texts.indices.filter { texts[it].isNotBlank() }
        if (indexes.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(minOf(GOOGLE_LANES, indexes.size))
            try {
                val tasks: List<Callable<String?>> = indexes.map { index ->
                    Callable<String?> { googleLine(texts[index], language) }
                }
                val results = pool.invokeAll(tasks).map { answer ->
                    runCatching { answer.get() }.getOrNull()
                }
                for (slot in indexes.indices) {
                    answers[indexes[slot]] = results[slot] ?: return null
                }
            } catch (_: Throwable) {
                return null
            } finally {
                pool.shutdownNow()
            }
        }
        for (index in texts.indices) if (texts[index].isBlank()) answers[index] = ""
        return answers.map { it ?: "" }
    }

    private fun googleLine(line: String, language: String): String? {
        val url = "$GOOGLE_URL?client=gtx&sl=auto&tl=" + encode(language) + "&dt=t&q=" + encode(line)
        val body = readText(url) ?: return null
        val root = try {
            JSONArray(body)
        } catch (_: Throwable) {
            return null
        }
        // The answer holds the text in pieces: [[["first part","source",...], [...]], ...].
        val pieces = root.optJSONArray(0) ?: return null
        val text = StringBuilder()
        for (index in 0 until pieces.length()) {
            text.append(pieces.optJSONArray(index)?.optString(0, "").orEmpty())
        }
        return text.toString().trim().takeIf { it.isNotEmpty() }
    }

    /**
     * The prompt Gemini gets: the target language, the song context when we know it, the rules
     * on the singer's gender and on the backing vocals, and the lines as a JSON array. Same
     * song-metadata context as YouLy+'s prompt, plus explicit rules that decide the singer's
     * gender from the artist and the lyrics instead of defaulting to masculine, and that keep
     * the backing vocals out of the lead words.
     */
    internal fun translationPrompt(
        lines: List<TranslationLine>,
        language: String,
        title: String = "",
        artist: String = "",
        sourceLanguage: String = ""
    ): String = buildString {
        append("You translate song lyrics into the language with BCP-47 code \"")
        append(language).append("\".\n\n")
        append("SONG CONTEXT\n")
        if (title.isNotBlank() || artist.isNotBlank()) {
            append("Song metadata: Title=\"").append(title)
            append("\", Artist=\"").append(artist).append("\"\n")
        }
        if (sourceLanguage.isNotBlank()) {
            append("Source language: ").append(sourceLanguage).append("\n")
        }
        if (artist.isNotBlank()) {
            append("The singer is this artist. Use the singer's own gender, from the artist's ")
            append("name and who the artist is: for a solo artist the singer's gender is the ")
            append("artist's gender (a woman's name like Amira is a female singer). First-person ")
            append("words in the lyrics can also show the singer's gender.\n")
        }
        append("\nRULES\n")
        append("1. Singer gender. In a language where the words of the singer change with ")
        append("gender (adjectives, participles, pronouns), decide the singer's gender from ")
        append("the song context and the lyrics before translating, and keep it in every line. ")
        append("Never switch it between lines, and never default to masculine: the masculine ")
        append("form is not neutral when the singer is a woman.\n")
        append("2. Other people. When a line talks about someone other than the singer, keep ")
        append("the gender the lyrics or context makes clear, and add no gender when there is ")
        append("no cue.\n")
        append("3. Translate slang in context. Keep names as they are. Add no word that is not ")
        append("in the source.\n")
        append("4. Keep one entry for each line, in the same order and the same count. Keep ")
        append("repetition and punctuation.\n")
        append("5. Each line has \"text\" and \"backing\". The \"backing\" array holds the ")
        append("backing vocals sung with that line. Translate each backing line, and keep it in ")
        append("\"backing\", in the same order. Never move a backing vocal into \"text\" and ")
        append("never move a \"text\" word into \"backing\". Add no brackets of your own.\n")
        append("6. Reply with JSON only, in this shape: ")
        append("{\"singer_gender\":\"female\",\"lines\":[{\"text\":\"line 1\",")
        append("\"backing\":[\"backing line 1\"]}]}. ")
        append("Set \"singer_gender\" to \"female\", \"male\", \"mixed\" or \"unknown\", write ")
        append("it first, and keep every line consistent with it. ")
        append("Use an empty array for a line with no backing vocals.\n\n")
        append("Lines, as a JSON array:\n")
        val payload = JSONArray()
        for (line in lines) {
            val entry = JSONObject().put("text", line.text)
            if (line.backing.isNotEmpty()) entry.put("backing", JSONArray(line.backing))
            payload.put(entry)
        }
        append(payload.toString())
    }

    /** Gemini, the whole song in one request with a JSON reply. */
    private fun gemini(
        lines: List<TranslationLine>,
        language: String,
        key: String,
        model: String,
        title: String = "",
        artist: String = "",
        sourceLanguage: String = ""
    ): List<TranslationLine>? {
        val chosen = model.trim().ifEmpty { DEFAULT_MODEL }
        val prompt = translationPrompt(lines, language, title, artist, sourceLanguage)
        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                )
            )
            .put(
                "generationConfig",
                // Zero heat: the same song must not change its gender from one run to the next.
                JSONObject().put("responseMimeType", "application/json").put("temperature", 0.0)
            )
            .put(
                "safetySettings",
                JSONArray().apply {
                    for (category in GEMINI_SAFETY) {
                        put(JSONObject().put("category", category).put("threshold", "BLOCK_NONE"))
                    }
                }
            )

        val url = "$GEMINI_BASE/$chosen:generateContent?key=" + encode(key)
        val body = readText(url, method = "POST", payload = payload.toString()) ?: return null
        val root = try {
            JSONObject(body)
        } catch (_: Throwable) {
            return null
        }
        val parts = root.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts") ?: return null
        val reply = buildString {
            for (index in 0 until parts.length()) {
                append(parts.optJSONObject(index)?.optString("text", "").orEmpty())
            }
        }
        return geminiLines(reply, lines.size)?.mapIndexed { index, line ->
            line.copy(backingFirst = lines[index].backingFirst)
        }
    }

    /**
     * Lines of a Gemini reply, or null when the reply is not the JSON we asked for or does not
     * hold one entry per line. A plain string is accepted as a line without backing vocals.
     * Markdown fences are dropped: some models add them anyway, and a lost reply means the
     * context-free Google route takes over.
     */
    internal fun geminiLines(reply: String, expected: Int): List<TranslationLine>? {
        val body = reply.trim()
            .removePrefix("\u0060\u0060\u0060json")
            .removePrefix("\u0060\u0060\u0060")
            .removeSuffix("\u0060\u0060\u0060")
            .trim()
        val linesJson = try {
            JSONObject(body)
        } catch (_: Throwable) {
            return null
        }.optJSONArray("lines") ?: return null
        if (linesJson.length() != expected) return null

        val result = ArrayList<TranslationLine>(linesJson.length())
        for (index in 0 until linesJson.length()) {
            val entry = linesJson.optJSONObject(index)
            if (entry == null) {
                result.add(TranslationLine(linesJson.optString(index, "").trim()))
                continue
            }
            val backing = ArrayList<String>()
            val array = entry.optJSONArray("backing")
            if (array != null) {
                for (slot in 0 until array.length()) {
                    val words = unbracket(array.optString(slot, "").trim())
                    if (words.isNotEmpty()) backing.add(words)
                }
            }
            result.add(TranslationLine(entry.optString("text", "").trim(), backing))
        }
        return result
    }

    private fun readText(
        url: String,
        method: String = "GET",
        payload: String? = null
    ): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
                if (payload != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (payload != null) {
                connection.outputStream.use { it.write(payload.toByteArray()) }
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }
}
