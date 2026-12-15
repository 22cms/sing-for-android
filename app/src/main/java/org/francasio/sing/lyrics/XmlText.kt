package org.francasio.sing.lyrics

/**
 * XML text helpers shared by the TTML builder and the translator. References are decoded in a
 * single pass, so `&amp;#39;` becomes the literal text `&#39;` and never `'`.
 */
internal object XmlText {
    /** Decodes XML named entities and numeric character references, leaving unknown ones as written. */
    fun decode(text: String): String = replaceReferences(text, named = true, reescape = false)

    /**
     * Decodes only numeric character references, so existing named entities stay as written.
     * Decoded XML markup characters are escaped again, which keeps TTML well formed.
     */
    fun decodeNumericReferences(text: String): String = replaceReferences(text, named = false, reescape = true)

    /** Escapes the four characters that cannot appear plain in XML text. */
    fun escape(text: String): String = buildString(text.length) {
        for (char in text) {
            when (char) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(char)
            }
        }
    }

    private fun replaceReferences(text: String, named: Boolean, reescape: Boolean): String {
        if (text.indexOf('&') < 0) return text
        val out = StringBuilder(text.length)
        var index = 0
        while (index < text.length) {
            if (text[index] != '&') {
                out.append(text[index])
                index++
                continue
            }
            val end = referenceEnd(text, index)
            if (end < 0) {
                out.append('&')
                index++
                continue
            }
            val body = text.substring(index + 1, end)
            val decoded = when {
                body.startsWith('#') -> numeric(body.substring(1))
                named -> named(body)
                else -> null
            }
            if (decoded == null) {
                out.append('&')
                index++
                continue
            }
            if (reescape) {
                when (decoded) {
                    "&" -> out.append("&amp;")
                    "<" -> out.append("&lt;")
                    ">" -> out.append("&gt;")
                    "\"" -> out.append("&quot;")
                    else -> out.append(decoded)
                }
            } else {
                out.append(decoded)
            }
            index = end + 1
        }
        return out.toString()
    }

    /** Position of the semicolon ending the reference at [start], or -1 when there is none. */
    private fun referenceEnd(text: String, start: Int): Int {
        var index = start + 1
        while (index < text.length) {
            val char = text[index]
            if (char == ';') return index
            if (char == '&' || char == '<' || char.isWhitespace()) return -1
            index++
        }
        return -1
    }

    private fun named(name: String): String? = when (name) {
        "amp" -> "&"
        "lt" -> "<"
        "gt" -> ">"
        "quot" -> "\""
        "apos" -> "'"
        else -> null
    }

    private fun numeric(body: String): String? {
        if (body.isEmpty()) return null
        val hex = body[0] == 'x' || body[0] == 'X'
        val digits = if (hex) body.substring(1) else body
        if (digits.isEmpty()) return null
        val valid = if (hex) {
            digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        } else {
            digits.all { it in '0'..'9' }
        }
        if (!valid) return null
        val code = digits.toIntOrNull(if (hex) 16 else 10) ?: return null
        if (code <= 0 || code > 0x10FFFF || code in 0xD800..0xDFFF) return null
        return String(Character.toChars(code))
    }
}

internal enum class XmlMarkupKind { TAG, COMMENT, PI, CDATA, DECLARATION }

/** One parsed attribute, with offsets into the document it was scanned from. */
internal data class XmlAttribute(
    val name: String,
    /** Decoded attribute value. */
    val value: String,
    val rawValue: String,
    val start: Int,
    val end: Int,
    val valueStart: Int,
    val valueEnd: Int,
    val quote: Char
)

/** One opening, closing or self-closing tag. */
internal data class XmlTag(
    val start: Int,
    val end: Int,
    val name: String,
    val closing: Boolean,
    val selfClosing: Boolean,
    val attributes: List<XmlAttribute>
) {
    fun attribute(name: String, ignoreCase: Boolean = true): XmlAttribute? =
        attributes.firstOrNull { it.name.equals(name, ignoreCase) }

    fun attributeByLocalName(localName: String, ignoreCase: Boolean = true): XmlAttribute? =
        attributes.firstOrNull { attribute ->
            val colon = attribute.name.lastIndexOf(':')
            val local = if (colon >= 0) attribute.name.substring(colon + 1) else attribute.name
            local.equals(localName, ignoreCase)
        }
}

/** One piece of markup in a document. Non-tag tokens have a null [tag]. */
internal data class XmlToken(
    val kind: XmlMarkupKind,
    val start: Int,
    val end: Int,
    val tag: XmlTag? = null
)

/**
 * A small quote-aware XML scanner shared by the TTML transforms. It skips comments, processing
 * instructions, CDATA sections and declarations as whole tokens, so a tag written inside one of
 * them is never mistaken for a real element, and an attribute value containing `>` cannot end a
 * tag early.
 */
internal object XmlScan {
    fun tokens(xml: String): List<XmlToken> {
        val result = ArrayList<XmlToken>()
        var index = 0
        while (index < xml.length) {
            val lt = xml.indexOf('<', index)
            if (lt < 0) break
            if (xml.startsWith("<!--", lt)) {
                val close = xml.indexOf("-->", lt + 4)
                val end = if (close < 0) xml.length else close + 3
                result.add(XmlToken(XmlMarkupKind.COMMENT, lt, end))
                index = end
                continue
            }
            if (xml.startsWith("<![CDATA[", lt)) {
                val close = xml.indexOf("]]>", lt + 9)
                val end = if (close < 0) xml.length else close + 3
                result.add(XmlToken(XmlMarkupKind.CDATA, lt, end))
                index = end
                continue
            }
            if (xml.startsWith("<?", lt)) {
                val close = xml.indexOf("?>", lt + 2)
                val end = if (close < 0) xml.length else close + 2
                result.add(XmlToken(XmlMarkupKind.PI, lt, end))
                index = end
                continue
            }
            if (xml.startsWith("<!", lt)) {
                var cursor = lt + 2
                var quote: Char? = null
                var bracketDepth = 0
                while (cursor < xml.length) {
                    val char = xml[cursor]
                    if (quote != null) {
                        if (char == quote) quote = null
                    } else {
                        when (char) {
                            '"', '\'' -> quote = char
                            '[' -> bracketDepth++
                            ']' -> if (bracketDepth > 0) bracketDepth--
                            '>' -> if (bracketDepth == 0) {
                                cursor++
                                break
                            }
                        }
                    }
                    cursor++
                }
                val end = cursor.coerceAtMost(xml.length)
                result.add(XmlToken(XmlMarkupKind.DECLARATION, lt, end))
                index = end
                continue
            }
            val closing = xml.startsWith("</", lt)
            val nameStart = lt + if (closing) 2 else 1
            if (nameStart >= xml.length || !isNameStart(xml[nameStart])) {
                index = lt + 1
                continue
            }
            val tag = parseTag(xml, lt, closing)
            if (tag != null) {
                result.add(XmlToken(XmlMarkupKind.TAG, tag.start, tag.end, tag))
                index = tag.end
            } else {
                index = lt + 1
            }
        }
        return result
    }

    fun tags(xml: String): List<XmlTag> = tokens(xml).mapNotNull { it.tag }

    /** Replaces attributes for which [transform] returns a non-null replacement. */
    fun rewriteAttributes(
        xml: String,
        transform: (String, XmlAttribute) -> String?
    ): String {
        val out = StringBuilder(xml.length)
        var cursor = 0
        for (token in tokens(xml)) {
            val tag = token.tag ?: continue
            if (tag.closing || tag.attributes.isEmpty()) continue
            for (attribute in tag.attributes) {
                val replacement = transform(xml, attribute) ?: continue
                out.append(xml, cursor, attribute.start)
                out.append(replacement)
                cursor = attribute.end
            }
        }
        out.append(xml, cursor, xml.length)
        return out.toString()
    }

    private fun parseTag(xml: String, start: Int, closing: Boolean): XmlTag? {
        var cursor = start + if (closing) 2 else 1
        val nameStart = cursor
        while (cursor < xml.length && isNameChar(xml[cursor])) cursor++
        if (cursor == nameStart) return null
        val name = xml.substring(nameStart, cursor)
        val attributes = ArrayList<XmlAttribute>()
        while (cursor < xml.length) {
            val char = xml[cursor]
            if (char == '>') {
                return XmlTag(start, cursor + 1, name, closing, false, attributes)
            }
            if (char == '/') {
                var next = cursor + 1
                while (next < xml.length && xml[next].isWhitespace()) next++
                if (next < xml.length && xml[next] == '>') {
                    return XmlTag(start, next + 1, name, closing, true, attributes)
                }
                cursor++
                continue
            }
            if (char.isWhitespace()) {
                cursor++
                continue
            }
            if (closing) {
                cursor++
                continue
            }
            val attributeStart = cursor
            while (cursor < xml.length) {
                val current = xml[cursor]
                if (current.isWhitespace() || current == '=' || current == '>' || current == '/') break
                cursor++
            }
            if (cursor == attributeStart) {
                cursor++
                continue
            }
            val attributeName = xml.substring(attributeStart, cursor)
            while (cursor < xml.length && xml[cursor].isWhitespace()) cursor++
            if (cursor < xml.length && xml[cursor] == '=') {
                cursor++
                while (cursor < xml.length && xml[cursor].isWhitespace()) cursor++
                if (cursor < xml.length && (xml[cursor] == '"' || xml[cursor] == '\'')) {
                    val quote = xml[cursor]
                    val valueStart = cursor + 1
                    val closeQuote = xml.indexOf(quote, valueStart)
                    if (closeQuote < 0) return null
                    val rawValue = xml.substring(valueStart, closeQuote)
                    val attributeEnd = closeQuote + 1
                    attributes.add(
                        XmlAttribute(
                            attributeName,
                            XmlText.decode(rawValue),
                            rawValue,
                            attributeStart,
                            attributeEnd,
                            valueStart,
                            closeQuote,
                            quote
                        )
                    )
                    cursor = attributeEnd
                } else {
                    val valueStart = cursor
                    while (cursor < xml.length &&
                        !xml[cursor].isWhitespace() && xml[cursor] != '>'
                    ) {
                        cursor++
                    }
                    val rawValue = xml.substring(valueStart, cursor)
                    attributes.add(
                        XmlAttribute(
                            attributeName,
                            XmlText.decode(rawValue),
                            rawValue,
                            attributeStart,
                            cursor,
                            valueStart,
                            cursor,
                            '\u0000'
                        )
                    )
                }
            } else {
                attributes.add(
                    XmlAttribute(
                        attributeName,
                        "",
                        "",
                        attributeStart,
                        cursor,
                        cursor,
                        cursor,
                        '\u0000'
                    )
                )
            }
        }
        return null
    }

    private fun isNameStart(char: Char): Boolean =
        char.isLetter() || char == '_' || char == ':'

    private fun isNameChar(char: Char): Boolean =
        char.isLetterOrDigit() || char == '_' || char == '-' || char == '.' || char == ':'
}
