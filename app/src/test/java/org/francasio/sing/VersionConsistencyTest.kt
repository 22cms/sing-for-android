package org.francasio.sing

import org.francasio.sing.update.UpdateChecker
import org.francasio.sing.util.DeviceHelper
import org.francasio.sing.util.DeviceHelper.HtpFp16Support
import org.francasio.sing.util.VersionUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionConsistencyTest {
    @Test fun stableVersionParsingRejectsPrereleasesAndInvalidInput() {
        assertEquals("1.2.0", VersionUtils.normalizeStable("v1.2.0"))
        assertEquals("2.0", VersionUtils.normalizeStable(" V2.0 "))
        assertNull(VersionUtils.normalizeStable("v2.0.0-rc1"))
        assertNull(VersionUtils.normalizeStable("1.2+build"))
        assertNull(VersionUtils.normalizeStable("latest"))
        assertEquals(listOf(1L, 3L), VersionUtils.parseStable("v1.3"))
    }

    @Test fun numericComparisonAndAtLeastAreConsistent() {
        assertTrue(VersionUtils.compareVersions("1.10", "1.9") > 0)
        assertEquals(0, VersionUtils.compareVersions("1.1", "1.1.0"))
        assertEquals(0, VersionUtils.compareVersions("v1.1.0", "1.1"))
        assertTrue(VersionUtils.compareVersions("2.0", "1.99") > 0)

        assertTrue(VersionUtils.isAtLeast("1.3", "1.2.9"))
        assertTrue(VersionUtils.isAtLeast("1.3", "v1.3"))
        assertTrue(VersionUtils.isAtLeast("1.3", ""))
        assertFalse(VersionUtils.isAtLeast("1.2.9", "1.3"))
        assertFalse(VersionUtils.isAtLeast("1.3-rc1", "1.3"))
        assertFalse(VersionUtils.isAtLeast("latest", "1.0"))

        assertTrue(VersionUtils.sameStable("1.3", "1.3.0"))
        assertTrue(VersionUtils.sameStable("v1.3", "1.3"))
        assertFalse(VersionUtils.sameStable("1.3-rc1", "1.3"))
        assertFalse(VersionUtils.sameStable("1.30", "1.3"))
        assertFalse(VersionUtils.sameStable("?", "1.3"))
    }

    @Test fun updateCheckerNormalizationUsesSameStrictStableRules() {
        assertEquals("1.2.0", UpdateChecker.normalizeVersion("v1.2.0"))
        assertNull(UpdateChecker.normalizeVersion("1.2.0-rc1"))
        assertTrue(UpdateChecker.compareVersions("1.10", "1.9") > 0)
        assertEquals(0, UpdateChecker.compareVersions("v1.1", "1.1.0"))
    }

    @Test fun rejectsUnsafeOrUnexpectedReleaseUrls() {
        fun releaseWithUrl(url: String) = UpdateChecker.parseRelease(
            """{"tag_name":"v1.2","html_url":"$url","body":"Notes","draft":false,"prerelease":false}""",
            "1.1"
        )

        assertTrue(releaseWithUrl("https://github.com/22cms/sing-for-android/releases/tag/v1.2") != null)
        assertTrue(releaseWithUrl("HTTPS://GITHUB.COM/22cms/sing-for-android/releases/tag/v1.2") != null)
        assertNull(releaseWithUrl("http://github.com/22cms/sing-for-android/releases/tag/v1.2"))
        assertNull(releaseWithUrl("javascript:alert(1)"))
        assertNull(releaseWithUrl("ftp://github.com/22cms/sing-for-android/releases/tag/v1.2"))
        assertNull(releaseWithUrl("https://github.com.evil.example/22cms/sing-for-android/releases/tag/v1.2"))
        assertNull(releaseWithUrl("https://user@github.com/22cms/sing-for-android/releases/tag/v1.2"))
        assertNull(releaseWithUrl("https://github.com:8443/22cms/sing-for-android/releases/tag/v1.2"))
        assertNull(releaseWithUrl("https://github.com/other/repo/releases/tag/v1.2"))
    }

    @Test fun prereleaseTagsNeverProduceUpdates() {
        val result = UpdateChecker.parseRelease(
            """{"tag_name":"v1.3-rc1","html_url":"https://github.com/22cms/sing-for-android/releases/tag/v1.3-rc1","draft":false,"prerelease":false}""",
            "1.2"
        )
        assertNull(result)
    }

    @Test fun socPrefixMatchingTrimsCandidateWhitespace() {
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf(" SM8550 "), "V73", 0)
        )
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf(" SM6650 "), "V73", 1)
        )
    }
}
