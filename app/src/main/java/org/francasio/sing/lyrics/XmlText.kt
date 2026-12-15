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
        val hex = body[0] == 'x'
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
