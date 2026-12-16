package org.francasio.sing.ui

import org.francasio.sing.provider.SettingsValidation
import org.francasio.sing.provider.SingSettings
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WhatsNewReleaseTest {
    @Test fun freshInstallDoesNotShowReleaseNotes() {
        assertFalse(WhatsNewRelease.shouldShow(null, 100, 100))
    }

    @Test fun existingInstallSeesNotesAfterUpgradeWithoutOldPreference() {
        assertTrue(WhatsNewRelease.shouldShow(null, 100, 200))
    }

    @Test fun differentReleaseMarkerTriggersOnlyOnce() {
        assertTrue(WhatsNewRelease.shouldShow("previous-release", 100, 200))
        assertFalse(WhatsNewRelease.shouldShow(WhatsNewRelease.RELEASE_MARKER, 100, 200))
    }

    @Test fun minorUpdateSuppressesPopupWhileDetectingUpdate() {
        assertTrue(WhatsNewRelease.isAppUpdated("previous-release", 100, 200))
        assertFalse(WhatsNewRelease.shouldShow("previous-release", 100, 200, isMinorUpdate = true))
    }

    @Test fun majorUpdateShowsPopupAndDetectsUpdate() {
        assertTrue(WhatsNewRelease.isAppUpdated("previous-release", 100, 200))
        assertTrue(WhatsNewRelease.shouldShow("previous-release", 100, 200, isMinorUpdate = false))
    }

    @Test fun marksCurrentReleaseSeenOnFreshInstallAndMinorUpdate() {
        assertTrue(WhatsNewRelease.shouldMarkSeenOnLaunch(false, false, null))
        assertTrue(WhatsNewRelease.shouldMarkSeenOnLaunch(false, true, "previous-release"))
        assertFalse(WhatsNewRelease.shouldMarkSeenOnLaunch(true, true, "previous-release"))
        assertFalse(WhatsNewRelease.shouldMarkSeenOnLaunch(false, false, WhatsNewRelease.RELEASE_MARKER))
    }

    @Test fun forceFlagShowsSheetOnEveryLaunch() {
        assertTrue(WhatsNewRelease.shouldShow(null, 100, 100, force = true))
        assertTrue(
            WhatsNewRelease.shouldShow(
                WhatsNewRelease.RELEASE_MARKER,
                100,
                100,
                isMinorUpdate = true,
                force = true
            )
        )
        assertFalse(WhatsNewRelease.shouldShow(WhatsNewRelease.RELEASE_MARKER, 100, 100))
    }

    @Test fun forceWhatsNewSheetFlagIsBooleanSetting() {
        assertTrue(SingSettings.KEY_FORCE_WHATS_NEW_SHEET in SingSettings.booleanKeys)
        assertTrue(SettingsValidation.isValidSetting(SingSettings.KEY_FORCE_WHATS_NEW_SHEET, true))
        assertFalse(SettingsValidation.isValidSetting(SingSettings.KEY_FORCE_WHATS_NEW_SHEET, "true"))
    }
}
