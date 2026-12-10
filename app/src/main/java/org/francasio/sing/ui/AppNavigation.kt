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
