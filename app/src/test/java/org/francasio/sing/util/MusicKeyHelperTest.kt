package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MusicKeyHelperTest {

    @Test
    fun `parseBaseKey handles major and minor tonics`() {
        val fSharpMin = MusicKeyHelper.parseBaseKey("F#", "minor")!!
        assertEquals("F#m", fSharpMin.format(0))
        assertEquals("Gm", fSharpMin.format(1))
        assertEquals("Fm", fSharpMin.format(-1))

        val cMaj = MusicKeyHelper.parseBaseKey("C", "major")!!
        assertEquals("C", cMaj.format(0))
        assertEquals("D", cMaj.format(2))
        assertEquals("B", cMaj.format(-1))
        assertEquals("C", cMaj.format(12))
        assertEquals("C", cMaj.format(-12))
    }

    @Test
    fun `parseBaseKey handles unicode accidentals and flat preference`() {
        val bbMin = MusicKeyHelper.parseBaseKey("B♭", "minor")!!
        assertEquals("Bbm", bbMin.format(0))
        assertEquals("Dbm", bbMin.format(3))

        val dbMaj = MusicKeyHelper.parseBaseKey("Db", "major")!!
        assertEquals("Db", dbMaj.format(0))
        assertEquals("Gb", dbMaj.format(-7))
    }

    @Test
    fun `formatSingBadgeText uses middle dot and Sing fallback`() {
        val cMaj = MusicKeyHelper.parseBaseKey("C", "major")!!
        assertEquals("C", MusicKeyHelper.formatSingBadgeText(cMaj, 0, "Sing"))
        assertEquals("C# · +1", MusicKeyHelper.formatSingBadgeText(cMaj, 1, "Sing"))
        assertEquals("B · -1", MusicKeyHelper.formatSingBadgeText(cMaj, -1, "Sing"))

        assertEquals("Sing", MusicKeyHelper.formatSingBadgeText(null, 0, "Sing"))
        assertEquals("Sing · +2", MusicKeyHelper.formatSingBadgeText(null, 2, "Sing"))
        assertEquals("Sing · -3", MusicKeyHelper.formatSingBadgeText(null, -3, "Sing"))
    }

    @Test
    fun `formatSingBadgeText supports Latin notation`() {
        val cMaj = MusicKeyHelper.parseBaseKey("C", "major")!!
        val fSharpMin = MusicKeyHelper.parseBaseKey("F#", "minor")!!
        val bbMin = MusicKeyHelper.parseBaseKey("Bb", "minor")!!

        assertEquals("Do", MusicKeyHelper.formatSingBadgeText(cMaj, 0, "Sing", useLatinNotation = true))
        assertEquals("Do# · +1", MusicKeyHelper.formatSingBadgeText(cMaj, 1, "Sing", useLatinNotation = true))
        assertEquals("Si · -1", MusicKeyHelper.formatSingBadgeText(cMaj, -1, "Sing", useLatinNotation = true))
        assertEquals("Fa#m", MusicKeyHelper.formatSingBadgeText(fSharpMin, 0, "Sing", useLatinNotation = true))
        assertEquals("Solm · +1", MusicKeyHelper.formatSingBadgeText(fSharpMin, 1, "Sing", useLatinNotation = true))
        assertEquals("Mibm · +5", MusicKeyHelper.formatSingBadgeText(bbMin, 5, "Sing", useLatinNotation = true))
        assertEquals("Sing · +1", MusicKeyHelper.formatSingBadgeText(null, 1, "Sing", useLatinNotation = true))
    }

    @Test
    fun `parseBaseKey returns null on blank or unknown tonic`() {
        assertNull(MusicKeyHelper.parseBaseKey(null, "major"))
        assertNull(MusicKeyHelper.parseBaseKey("", "minor"))
        assertNull(MusicKeyHelper.parseBaseKey("H", "major"))
    }

    @Test
    fun `parseKeyFromAudioAnalysisJson extracts main key`() {
        val json = """{"id":"1021871745","attributes":{"energy":{"main":0.49},"key":{"main":{"tonic":"A","mode":"minor"},"beginning":{"tonic":"F","mode":"major"}}}}"""
        val key = MusicKeyHelper.parseKeyFromAudioAnalysisJson(json)!!
        assertEquals("Am", key.format(0))
        assertEquals("Bbm", key.format(1))
        assertNull(MusicKeyHelper.parseKeyFromAudioAnalysisJson("""{"id":"1"}"""))
    }

    @Test
    fun `parseKeyFromAudioAnalysisJson decodes escaped tonic and top level key`() {
        val escaped = """{"attributes":{"key":{"main":{"mode":"minor","tonic":"B\u266d"}}}}"""
        assertEquals("Bbm", MusicKeyHelper.parseKeyFromAudioAnalysisJson(escaped)!!.format(0))

        val topLevel = """{"key":{"main":{"tonic":"F#","mode":"major"}}}"""
        assertEquals("F#", MusicKeyHelper.parseKeyFromAudioAnalysisJson(topLevel)!!.format(0))
    }
}
