package org.francasio.sing.lyrics

import org.junit.Assert.assertEquals
import org.junit.Test

class XmlTextTest {
    @Test
    fun decodeResolvesNamedAndNumericReferencesInOnePass() {
        assertEquals("&#39;", XmlText.decode("&amp;#39;"))
        assertEquals("<&>\"'", XmlText.decode("&lt;&amp;&gt;&quot;&apos;"))
        assertEquals("😀", XmlText.decode("&#x1F600;"))
        assertEquals("😀", XmlText.decode("&#128512;"))
        assertEquals("Don't", XmlText.decode("Don&#x27;t"))
    }

    @Test
    fun decodeLeavesUnknownAndInvalidReferencesUntouched() {
        val source = "&#0; &#xD800; &#x110000; &#xZZ; &#; &#-1; &nbsp; &amp"
        assertEquals(source, XmlText.decode(source))
    }

    @Test
    fun numericOnlyDecodingKeepsNamedEntitiesAndEscapesMarkup() {
        val decoded = XmlText.decodeNumericReferences(
            "&amp; &amp;#39; &#38; &#60; &#x1F600; Don&#x27;t &#xD800;"
        )

        assertEquals("&amp; &amp;#39; &amp; &lt; 😀 Don't &#xD800;", decoded)
    }

    @Test
    fun escapeEscapesXmlMetacharacters() {
        assertEquals(
            "a &amp; b &lt; c &gt; d &quot; e ' f",
            XmlText.escape("a & b < c > d \" e ' f")
        )
    }
}
