package org.francasio.sing.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioInputPolicyTest {
    @Test
    fun allowsOnlyCanonicalAacAndAlacMimeOrCodecPrefixes() {
        val allowed = listOf(
            "audio/mp4a-latm",
            "AUDIO/MP4A-LATM",
            " audio/aac ",
            "audio/aac; codecs=mp4a.40.2",
            "audio/aac-adts",
            "audio/he-aac",
            "audio/aac-he",
            "audio/alac",
            "audio/x-alac",
            "alac",
            "aac",
            "mp4a",
            "mp4a.40.2",
            "aac.ld",
            "alac.1"
        )
        for (mime in allowed) {
            assertTrue("expected allowed: $mime", AudioFormatPolicy.isAllowedMime(mime))
        }
    }

    @Test
    fun rejectsSubstringAndUnsupportedCodecs() {
        val rejected = listOf(
            null,
            "",
            "   ",
            "not-aac",
            "my-aac-stream",
            "audio/aac-evil",
            "audio/mp4a-latm-fake",
            "audio/ac3",
            "audio/eac3",
            "audio/ec-3",
            "audio/mp4a-latm-joc",
            "audio/opus",
            "audio/mpeg",
            "video/mp4a-latm"
        )
        for (mime in rejected) {
            assertFalse("expected rejected: $mime", AudioFormatPolicy.isAllowedMime(mime))
        }
    }

    @Test
    fun pcmFramingRequiresPositiveWholeFrameCount() {
        // 16-bit stereo: 4-byte frames.
        assertEquals(4, PcmFraming.frameSize(2, 2))
        assertTrue(PcmFraming.hasWholeFrames(4, 2, 2))
        assertTrue(PcmFraming.hasWholeFrames(8, 2, 2))
        assertFalse(PcmFraming.hasWholeFrames(5, 2, 2))
        assertFalse(PcmFraming.hasWholeFrames(6, 2, 2))
        assertFalse(PcmFraming.hasWholeFrames(3, 2, 2))
        assertFalse(PcmFraming.hasWholeFrames(0, 2, 2))

        // 24-bit stereo: 6-byte frames.
        assertEquals(6, PcmFraming.frameSize(2, 3))
        assertTrue(PcmFraming.hasWholeFrames(12, 2, 3))
        assertFalse(PcmFraming.hasWholeFrames(7, 2, 3))

        // Invalid frame dimensions never divide by zero.
        assertEquals(0, PcmFraming.frameSize(0, 2))
        assertFalse(PcmFraming.hasWholeFrames(4, 0, 2))
        assertFalse(PcmFraming.hasWholeFrames(4, 2, 0))
    }
}
