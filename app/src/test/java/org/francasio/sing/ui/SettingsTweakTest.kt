package org.francasio.sing.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTweakTest {

    @Test
    fun `lyrics translation tweak targets the translation toggle`() {
        assertTrue(SettingsTweak.ALL.any { it.page == AppSubPage.LYRICS && it.key == "translation_enable" })
        assertFalse(SettingsTweak.ALL.any { it.page == AppSubPage.LYRICS && it.key == "translation" })
    }
}
