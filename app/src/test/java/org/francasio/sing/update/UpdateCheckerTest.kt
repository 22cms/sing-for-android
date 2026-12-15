package org.francasio.sing.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test fun normalizesGithubTags() {
        assertEquals("1.2.0", UpdateChecker.normalizeVersion("v1.2.0"))
        assertEquals("2.0", UpdateChecker.normalizeVersion("2.0"))
        assertNull(UpdateChecker.normalizeVersion("latest"))
        assertNull(UpdateChecker.normalizeVersion("v2.0.0-rc1"))
    }

    @Test fun stableVersionRequirementsIgnorePrereleaseTags() {
        assertTrue(org.francasio.sing.util.ModelLoader.isVersionAtLeast("1.3", "1.2.9"))
        assertTrue(org.francasio.sing.util.ModelLoader.isVersionAtLeast("1.3", "v1.3"))
        org.junit.Assert.assertFalse(org.francasio.sing.util.ModelLoader.isVersionAtLeast("1.2.9", "1.3"))
        org.junit.Assert.assertFalse(org.francasio.sing.util.ModelLoader.isVersionAtLeast("1.3-rc1", "1.3"))
    }

    @Test fun comparesNumericVersions() {
        assertTrue(UpdateChecker.compareVersions("1.10", "1.9") > 0)
        assertEquals(0, UpdateChecker.compareVersions("1.1", "1.1.0"))
        assertTrue(UpdateChecker.compareVersions("2.0", "1.99") > 0)
    }

    @Test fun parsesNewStableRelease() {
        val result = UpdateChecker.parseRelease(
            """{"tag_name":"v1.2","html_url":"https://github.com/22cms/sing-for-android/releases/tag/v1.2","body":"Changes","draft":false,"prerelease":false}""",
            "1.1"
        )
        assertEquals("1.2", result?.availableVersion)
        assertEquals("Changes", result?.releaseNotes)
    }

    @Test fun rejectsUntrustedReleaseUrl() {
        assertNull(UpdateChecker.parseRelease(
            """{"tag_name":"v1.2","html_url":"javascript:alert(1)","draft":false,"prerelease":false}""",
            "1.1"
        ))
        assertNull(UpdateChecker.parseRelease(
            """{"tag_name":"v1.2","html_url":"http://example.com/release","draft":false,"prerelease":false}""",
            "1.1"
        ))
    }

    @Test fun ignoresCurrentOlderAndPrereleaseVersions() {
        assertNull(UpdateChecker.parseRelease(
            """{"tag_name":"v1.0","html_url":"https://example.com","draft":false,"prerelease":false}""",
            "1.1"
        ))
        assertNull(UpdateChecker.parseRelease(
            """{"tag_name":"v1.2-beta","html_url":"https://example.com","draft":false,"prerelease":true}""",
            "1.1"
        ))
        assertNull(UpdateChecker.parseRelease(
            """{"tag_name":"v1.2-beta","html_url":"https://github.com/22cms/sing-for-android/releases/tag/v1.2-beta","draft":false,"prerelease":false}""",
            "1.1"
        ))
    }
}
