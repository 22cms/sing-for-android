package org.francasio.sing

import org.francasio.sing.provider.SettingsValidation
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.DeviceHelper
import org.francasio.sing.util.DeviceHelper.HtpFp16Support
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HtpFp16SupportTest {
    @Test
    fun knownSupportedSocsReturnSupported() {
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(557, listOf("SM8650"), "V75", 1)
        )
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(536, listOf("SM8550"), "V73", 1)
        )
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM8750"), "V79", 1)
        )
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM8975"), "V85", 1)
        )
    }

    @Test
    fun knownUnsupportedSocsReturnUnsupported() {
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM8735"), "V73", 1)
        )
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM8635"), "V73", 1)
        )
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM8350"), "V68", 0)
        )
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM6650"), "V73", 1)
        )
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(711, listOf("UNKNOWN"), "V73", 1)
        )
    }

    @Test
    fun unlistedSocsFallbackByHmxAndArch() {
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM9999"), "V73", 0)
        )
        assertEquals(
            HtpFp16Support.UNSUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM9999"), "V68", -1)
        )
        assertEquals(
            HtpFp16Support.UNKNOWN,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM9999"), "V73", 1)
        )
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM9999"), "V75", 1)
        )
        assertEquals(
            HtpFp16Support.SUPPORTED,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM9999"), "v75", 1)
        )
        assertEquals(
            HtpFp16Support.UNKNOWN,
            DeviceHelper.classifyHtpFp16Support(null, listOf("SM9999"), null, -1)
        )
    }

    @Test
    fun forceHtpFp16FlagIsValidBooleanSetting() {
        assertTrue(SettingsValidation.isValidSetting(SingSettings.KEY_FORCE_HTP_FP16_SUPPORTED, true))
        assertTrue(SettingsValidation.isValidSetting(SingSettings.KEY_FORCE_HTP_FP16_SUPPORTED, false))
    }
}
