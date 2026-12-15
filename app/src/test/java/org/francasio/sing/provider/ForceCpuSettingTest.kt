package org.francasio.sing.provider

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ForceCpuSettingTest {
    private class MapSource(private val values: Map<String, Any>) : SettingsSource {
        override fun contains(key: String): Boolean = values.containsKey(key)
        override fun getBoolean(key: String, default: Boolean): Boolean = values[key] as? Boolean ?: default
        override fun getInt(key: String, default: Int): Int = values[key] as? Int ?: default
        override fun getString(key: String, default: String?): String? = values[key] as? String ?: default
    }

    private class MapSink(private val values: MutableMap<String, Any>) : SettingsSink {
        override fun putBoolean(key: String, value: Boolean): SettingsSink = apply { values[key] = value }
        override fun putInt(key: String, value: Int): SettingsSink = apply { values[key] = value }
        override fun putString(key: String, value: String): SettingsSink = apply { values[key] = value }
    }

    private fun resetSettings() {
        SingSettings.loadSettingsFrom(MapSource(emptyMap()))
    }

    @Before fun setUp() = resetSettings()

    @After fun tearDown() = resetSettings()

    @Test fun legacyForceCpuPrefsLoadAndRewriteBothKeys() {
        SingSettings.loadSettingsFrom(MapSource(mapOf(SingSettings.KEY_FORCE_CPU to true)))

        assertTrue(SingSettings.forceCpu)
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)

        val written = mutableMapOf<String, Any>()
        SingSettings.writeSettingsTo(MapSink(written), syncedOnly = true)
        assertEquals(SingSettings.TARGET_CPU, written[SingSettings.KEY_HARDWARE_TARGET])
        assertEquals(true, written[SingSettings.KEY_FORCE_CPU])
    }

    @Test fun hardwareTargetWinsOverStaleLegacyForceCpuFlag() {
        SingSettings.loadSettingsFrom(
            MapSource(
                mapOf(
                    SingSettings.KEY_HARDWARE_TARGET to SingSettings.TARGET_GPU,
                    SingSettings.KEY_FORCE_CPU to true
                )
            )
        )
        assertEquals(SingSettings.TARGET_GPU, SingSettings.hardwareTarget)
        assertFalse(SingSettings.forceCpu)

        val written = mutableMapOf<String, Any>()
        SingSettings.writeSettingsTo(MapSink(written), syncedOnly = true)
        assertEquals(SingSettings.TARGET_GPU, written[SingSettings.KEY_HARDWARE_TARGET])
        assertEquals(false, written[SingSettings.KEY_FORCE_CPU])

        SingSettings.loadSettingsFrom(
            MapSource(
                mapOf(
                    SingSettings.KEY_HARDWARE_TARGET to SingSettings.TARGET_CPU,
                    SingSettings.KEY_FORCE_CPU to false
                )
            )
        )
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertTrue(SingSettings.forceCpu)
    }

    @Test fun legacyBundleForceCpuRoundTripsThroughProviderShape() {
        SingSettings.loadSettingsFrom(
            MapSource(mapOf(SingSettings.KEY_FORCE_CPU to true)),
            syncedOnly = true,
            keepMissing = true
        )
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertTrue(SingSettings.forceCpu)

        val bundle = mutableMapOf<String, Any>()
        SingSettings.writeSettingsTo(MapSink(bundle), syncedOnly = true)
        assertEquals(SingSettings.TARGET_CPU, bundle[SingSettings.KEY_HARDWARE_TARGET])
        assertEquals(true, bundle[SingSettings.KEY_FORCE_CPU])

        resetSettings()
        SingSettings.loadSettingsFrom(MapSource(bundle), syncedOnly = true, keepMissing = true)
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertTrue(SingSettings.forceCpu)
    }

    @Test fun writingForceCpuThroughGenericBooleanPathUpdatesHardwareTarget() {
        val sink = mutableMapOf<String, Any>()
        assertTrue(SingSettings.writeBooleanSetting(MapSink(sink), SingSettings.KEY_FORCE_CPU, true))
        assertTrue(SingSettings.forceCpu)
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertEquals(SingSettings.TARGET_CPU, sink[SingSettings.KEY_HARDWARE_TARGET])
        assertEquals(true, sink[SingSettings.KEY_FORCE_CPU])

        sink.clear()
        assertTrue(SingSettings.writeBooleanSetting(MapSink(sink), SingSettings.KEY_FORCE_CPU, false))
        assertFalse(SingSettings.forceCpu)
        assertEquals(SingSettings.TARGET_NPU, SingSettings.hardwareTarget)
        assertEquals(SingSettings.TARGET_NPU, sink[SingSettings.KEY_HARDWARE_TARGET])
        assertEquals(false, sink[SingSettings.KEY_FORCE_CPU])
    }

    @Test fun writingHardwareTargetThroughGenericStringPathUpdatesForceCpu() {
        val sink = mutableMapOf<String, Any>()
        assertTrue(
            SingSettings.writeStringSetting(
                MapSink(sink),
                SingSettings.KEY_HARDWARE_TARGET,
                SingSettings.TARGET_GPU
            )
        )
        assertEquals(SingSettings.TARGET_GPU, SingSettings.hardwareTarget)
        assertFalse(SingSettings.forceCpu)
        assertEquals(SingSettings.TARGET_GPU, sink[SingSettings.KEY_HARDWARE_TARGET])
        assertEquals(false, sink[SingSettings.KEY_FORCE_CPU])

        sink.clear()
        assertTrue(
            SingSettings.writeStringSetting(
                MapSink(sink),
                SingSettings.KEY_HARDWARE_TARGET,
                SingSettings.TARGET_CPU
            )
        )
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertTrue(SingSettings.forceCpu)
        assertEquals(true, sink[SingSettings.KEY_FORCE_CPU])
    }

    @Test fun prefsRoundTripAndValidationRecognizeForceCpuAsBooleanSetting() {
        assertTrue(SettingsValidation.isValidSetting(SingSettings.KEY_FORCE_CPU, true))
        assertTrue(SingSettings.KEY_FORCE_CPU in SingSettings.booleanKeys)

        val prefs = mutableMapOf<String, Any>()
        assertTrue(
            SingSettings.writeStringSetting(
                MapSink(prefs),
                SingSettings.KEY_HARDWARE_TARGET,
                SingSettings.TARGET_CPU
            )
        )
        resetSettings()
        SingSettings.loadSettingsFrom(MapSource(prefs))
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertTrue(SingSettings.forceCpu)
    }

    @Test fun missingKeysInProviderBundleKeepCurrentHardwareTarget() {
        assertTrue(
            SingSettings.writeStringSetting(
                MapSink(mutableMapOf()),
                SingSettings.KEY_HARDWARE_TARGET,
                SingSettings.TARGET_CPU
            )
        )
        SingSettings.loadSettingsFrom(MapSource(emptyMap()), syncedOnly = true, keepMissing = true)
        assertEquals(SingSettings.TARGET_CPU, SingSettings.hardwareTarget)
        assertTrue(SingSettings.forceCpu)
    }
}
