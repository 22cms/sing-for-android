package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackLanguageResolverTest {

    @Test
    fun `parseAudioLocale reads Apple catalog metadata`() {
        val json = """
            {"data":[{"id":"6826288477","type":"songs","attributes":{
            "name":"Sentire La Musica","audioLocale":"it"}}]}
        """.trimIndent()
        assertEquals("it", TrackLanguageResolver.parseAudioLocale(json))
    }

    @Test
    fun `parseAudioLocale normalizes regional and underscore locales`() {
        assertEquals(
            "en",
            TrackLanguageResolver.parseAudioLocale("""{"data":[{"attributes":{"audioLocale":"en-US"}}]}""")
        )
        assertEquals(
            "pt",
            TrackLanguageResolver.parseAudioLocale("""{"data":[{"attributes":{"audioLocale":"pt_BR"}}]}""")
        )
    }

    @Test
    fun `parseAudioLocale ignores missing invalid or empty catalogs`() {
        assertNull(TrackLanguageResolver.parseAudioLocale(null))
        assertNull(TrackLanguageResolver.parseAudioLocale("not json"))
        assertNull(TrackLanguageResolver.parseAudioLocale("""{"data":[]}"""))
        assertNull(
            TrackLanguageResolver.parseAudioLocale(
                """{"data":[{"attributes":{"name":"No locale"}}]}"""
            )
        )
        assertNull(
            TrackLanguageResolver.parseAudioLocale(
                """{"data":[{"attributes":{"audioLocale":"und"}}]}"""
            )
        )
        assertNull(
            TrackLanguageResolver.parseAudioLocale(
                """{"data":[{"attributes":{"audioLocale":null}}]}"""
            )
        )
    }

    @Test
    fun `track metadata hides translation for a song in the system language`() {
        assertFalse(
            TrackLanguageResolver.shouldOfferTranslation(
                trackLanguage = "it",
                targetLanguage = "it",
                hasTranslation = false
            )
        )
    }

    @Test
    fun `track metadata offers translation for a different language`() {
        assertTrue(
            TrackLanguageResolver.shouldOfferTranslation(
                trackLanguage = "en",
                targetLanguage = "it",
                hasTranslation = false
            )
        )
    }

    @Test
    fun `missing or invalid metadata keeps translation hidden until verified`() {
        assertFalse(
            TrackLanguageResolver.shouldOfferTranslation(
                trackLanguage = null,
                targetLanguage = "it",
                hasTranslation = false
            )
        )
        assertFalse(
            TrackLanguageResolver.shouldOfferTranslation(
                trackLanguage = "und",
                targetLanguage = "it",
                hasTranslation = false
            )
        )
    }

    @Test
    fun `existing translation is never offered again`() {
        assertFalse(
            TrackLanguageResolver.shouldOfferTranslation(
                trackLanguage = "en",
                targetLanguage = "it",
                hasTranslation = true
            )
        )
    }
}
