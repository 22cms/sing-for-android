package org.francasio.sing.ui

/** Root destinations of the bottom navigation bar. */
enum class AppTab {
    HOME,
    MODELS,
    SETTINGS,
    INFO
}

/** Pages that open on top of a tab and always keep a back button. */
enum class AppSubPage {
    SING_SETTINGS,
    PITCH_SHIFTING,
    LYRICS,
    PERFORMANCE,
    PIPELINE,
    FLAGS
}

/** One settings row, addressed by its page and the key of the row. */
data class SettingsTweak(val page: AppSubPage, val key: String) {
    companion object {
        /** Every row the "Random tweak" shortcut can pick on the Settings tab. */
        val ALL = listOf(
            SettingsTweak(AppSubPage.SING_SETTINGS, "preserve_side"),
            SettingsTweak(AppSubPage.SING_SETTINGS, "two_way"),
            SettingsTweak(AppSubPage.SING_SETTINGS, "smooth_ramp"),
            SettingsTweak(AppSubPage.SING_SETTINGS, "zero_floor"),
            SettingsTweak(AppSubPage.SING_SETTINGS, "force_song"),
            SettingsTweak(AppSubPage.PITCH_SHIFTING, "enable_pitch_shifting"),
            SettingsTweak(AppSubPage.PITCH_SHIFTING, "formants"),
            SettingsTweak(AppSubPage.PITCH_SHIFTING, "latin_notation"),
            SettingsTweak(AppSubPage.PITCH_SHIFTING, "single_row"),
            SettingsTweak(AppSubPage.LYRICS, "blur"),
            SettingsTweak(AppSubPage.LYRICS, "center"),
            SettingsTweak(AppSubPage.LYRICS, "translation_enable"),
            SettingsTweak(AppSubPage.LYRICS, "third_party"),
            SettingsTweak(AppSubPage.LYRICS, "spicy_key"),
            SettingsTweak(AppSubPage.PERFORMANCE, "hardware_target"),
            SettingsTweak(AppSubPage.PERFORMANCE, "thread_count"),
            SettingsTweak(AppSubPage.PERFORMANCE, "eco_mode"),
            SettingsTweak(AppSubPage.PERFORMANCE, "mnn_low_precision"),
            SettingsTweak(AppSubPage.PERFORMANCE, "pitch_shift_eco")
        )

        /** Picks one row at random. */
        fun random(): SettingsTweak = ALL.random()

        /** Rows that only show while pitch shifting is enabled. */
        private val PITCH_SHIFT_DEPENDENT = setOf(
            "formants",
            "latin_notation",
            "single_row",
            "pitch_shift_eco"
        )
    }

    /**
     * Returns the row itself when it is visible, or its parent toggle when the row is
     * hidden by a setting switch.
     */
    fun resolved(
        pitchShiftingEnabled: Boolean,
        thirdPartyLyricsEnabled: Boolean
    ): SettingsTweak {
        if (!pitchShiftingEnabled && key in PITCH_SHIFT_DEPENDENT) {
            return SettingsTweak(AppSubPage.PITCH_SHIFTING, "enable_pitch_shifting")
        }
        if (!thirdPartyLyricsEnabled && key == "spicy_key") {
            return SettingsTweak(AppSubPage.LYRICS, "third_party")
        }
        return this
    }
}
