package org.francasio.sing.ui.icons

import androidx.annotation.DrawableRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.res.painterResource
import org.francasio.sing.R

/**
 * Central registry for the app's custom `ic_*` drawables.
 *
 * Usage inside a composable:
 * ```
 * Icon(painter = SingIcons.sing, contentDescription = null)
 * ```
 *
 * For call sites that only have a drawable resource id at hand (for example
 * data classes that cannot hold a composable [Painter]) use [painter].
 */
object SingIcons {

    /** Resolves any of the custom `ic_*` drawables to a [Painter]. */
    @Composable
    fun painter(@DrawableRes resId: Int): Painter = painterResource(resId)

    val aiModels: Painter @Composable get() = painterResource(R.drawable.ic_ai_models)
    val checkmarkCircle: Painter @Composable get() = painterResource(R.drawable.ic_checkmark_circle)
    val clefBook: Painter @Composable get() = painterResource(R.drawable.ic_clef_book)
    val cloudDownload: Painter @Composable get() = painterResource(R.drawable.ic_cloud_download)
    val code: Painter @Composable get() = painterResource(R.drawable.ic_code)
    val cpu: Painter @Composable get() = painterResource(R.drawable.ic_cpu)
    val cpuSparkle: Painter @Composable get() = painterResource(R.drawable.ic_cpu_sparkle)
    val engineSparkles: Painter @Composable get() = painterResource(R.drawable.ic_engine_sparkles)
    val geminiApiKey: Painter @Composable get() = painterResource(R.drawable.ic_gemini_api_key)
    val geminiSparkle: Painter @Composable get() = painterResource(R.drawable.ic_gemini_sparkle)
    val grid2x2Slash: Painter @Composable get() = painterResource(R.drawable.ic_grid_2x2_slash)
    val instrumental: Painter @Composable get() = painterResource(R.drawable.ic_instrumental)
    val layers3: Painter @Composable get() = painterResource(R.drawable.ic_layers_3)
    val leaf: Painter @Composable get() = painterResource(R.drawable.ic_leaf)
    val lyrics: Painter @Composable get() = painterResource(R.drawable.ic_lyrics)
    val lyricsBlur: Painter @Composable get() = painterResource(R.drawable.ic_lyrics_blur)
    val lyricsPlusBadge: Painter @Composable get() = painterResource(R.drawable.ic_lyrics_plus_badge)
    val micMute: Painter @Composable get() = painterResource(R.drawable.ic_mic_mute)
    val musicAppIcon: Painter @Composable get() = painterResource(R.drawable.ic_music_app_icon)
    val musicalNotationFlat: Painter @Composable get() = painterResource(R.drawable.ic_musical_notation_flat)
    val musicalNotationSharp: Painter @Composable get() = painterResource(R.drawable.ic_musical_notation_sharp)
    val neuralNetwork: Painter @Composable get() = painterResource(R.drawable.ic_neural_network)
    val neuralNetworkFill: Painter @Composable get() = painterResource(R.drawable.ic_neural_network_fill)
    val palette: Painter @Composable get() = painterResource(R.drawable.ic_palette)
    val playlistChecked: Painter @Composable get() = painterResource(R.drawable.ic_playlist_checked)
    val preserveSides: Painter @Composable get() = painterResource(R.drawable.ic_preserve_sides)
    val quarternotes: Painter @Composable get() = painterResource(R.drawable.ic_quarternotes)
    val shuffle: Painter @Composable get() = painterResource(R.drawable.ic_shuffle)
    val sing: Painter @Composable get() = painterResource(R.drawable.ic_sing)
    val sliderInstrumental: Painter @Composable get() = painterResource(R.drawable.ic_slider_instrumental)
    val sliderSing: Painter @Composable get() = painterResource(R.drawable.ic_slider_sing)
    val sliderUnlocked: Painter @Composable get() = painterResource(R.drawable.ic_slider_unlocked)
    val smoothingSliderHandle: Painter @Composable get() = painterResource(R.drawable.ic_smoothing_slider_handle)
    val speedometer70: Painter @Composable get() = painterResource(R.drawable.ic_speedometer_70)
    val spicyLyricsApiKey: Painter @Composable get() = painterResource(R.drawable.ic_spicy_lyrics_api_key)
    val squareGrid3x3Crossfilled: Painter @Composable get() = painterResource(R.drawable.ic_square_grid_3x3_crossfilled)
    val textAlignCenter: Painter @Composable get() = painterResource(R.drawable.ic_text_align_center)
    val thermometerLow: Painter @Composable get() = painterResource(R.drawable.ic_thermometer_low)
    val translateAddBadge: Painter @Composable get() = painterResource(R.drawable.ic_translate_add_badge)
    val translateUndo: Painter @Composable get() = painterResource(R.drawable.ic_translate_undo)
    val translateWarning: Painter @Composable get() = painterResource(R.drawable.ic_translate_warning)
    val tuningfork: Painter @Composable get() = painterResource(R.drawable.ic_tuningfork)
    val tuningforkExcited: Painter @Composable get() = painterResource(R.drawable.ic_tuningfork_excited)
    val updateNotice: Painter @Composable get() = painterResource(R.drawable.ic_update_notice)
    val vocalsCheckmark: Painter @Composable get() = painterResource(R.drawable.ic_vocals_checkmark)
    val warningSign: Painter @Composable get() = painterResource(R.drawable.ic_warning_sign)
    val waveform: Painter @Composable get() = painterResource(R.drawable.ic_waveform)
    val waveformStopwatch: Painter @Composable get() = painterResource(R.drawable.ic_waveform_stopwatch)
    val xmarkCircle: Painter @Composable get() = painterResource(R.drawable.ic_xmark_circle)
}
