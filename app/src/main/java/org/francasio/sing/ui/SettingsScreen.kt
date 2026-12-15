package org.francasio.sing.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.heightIn
import org.francasio.sing.ui.components.PageSurface

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.francasio.sing.R
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.components.CollapsingTopBarContentSpacer
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.LocalSettingsHighlightKey
import org.francasio.sing.ui.components.NavigationIcon
import org.francasio.sing.ui.components.SettingActionRow
import org.francasio.sing.ui.components.rememberCollapsingProgress
import org.francasio.sing.ui.components.rememberCollapsingTopBarLayout
import org.francasio.sing.ui.sections.LyricsSettingsCard
import org.francasio.sing.ui.sections.PerformanceSettingsCard
import org.francasio.sing.ui.sections.PipelineDetailsCard
import org.francasio.sing.ui.sections.PitchShiftingSettingsCard
import org.francasio.sing.ui.sections.SingSettingsCard
import org.francasio.sing.ui.sections.SingTopBar
import org.francasio.sing.ui.theme.BackgroundDark
import org.francasio.sing.util.ModelLoader

/**
 * Settings tab: one row per settings category. Each row opens the category on
 * its own page, so the tab stays a short, stable index.
 */
@Composable
fun SettingsScreen(
    showBack: Boolean,
    onBack: () -> Unit,
    onOpenSubPage: (AppSubPage) -> Unit,
    modifier: Modifier = Modifier
) {
    val title = stringResource(id = R.string.title_settings)
    val chevron = rememberVectorPainter(Icons.AutoMirrored.Filled.KeyboardArrowRight)
    val scrollState = rememberScrollState()
    val headerLayout = rememberCollapsingTopBarLayout(title)
    val progress = rememberCollapsingProgress(scrollState, headerLayout.collapseRange)

    PageSurface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .heightIn(min = LocalConfiguration.current.screenHeightDp.dp + headerLayout.collapseRange * 2)
                .padding(bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                CollapsingTopBarContentSpacer(headerLayout)

                GroupedSection {
                    item(key = "sing") {
                        SettingActionRow(
                            icon = SingIcons.micMute,
                            title = stringResource(id = R.string.title_sing_settings),
                            description = stringResource(id = R.string.desc_settings_sing),
                            trailingIcon = chevron,
                            onClick = { onOpenSubPage(AppSubPage.SING_SETTINGS) }
                        )
                    }
                    item(key = "pitch") {
                        SettingActionRow(
                            icon = SingIcons.tuningfork,
                            title = stringResource(id = R.string.title_pitch_shifting),
                            description = stringResource(id = R.string.desc_settings_pitch),
                            trailingIcon = chevron,
                            onClick = { onOpenSubPage(AppSubPage.PITCH_SHIFTING) }
                        )
                    }
                    item(key = "lyrics") {
                        SettingActionRow(
                            icon = SingIcons.lyrics,
                            title = stringResource(id = R.string.title_lyrics_settings),
                            description = stringResource(id = R.string.desc_settings_lyrics),
                            trailingIcon = chevron,
                            onClick = { onOpenSubPage(AppSubPage.LYRICS) }
                        )
                    }
                    item(key = "performance") {
                        SettingActionRow(
                            icon = SingIcons.speedometer70,
                            title = stringResource(id = R.string.title_performance_settings),
                            description = stringResource(id = R.string.desc_settings_performance),
                            trailingIcon = chevron,
                            onClick = { onOpenSubPage(AppSubPage.PERFORMANCE) }
                        )
                    }
                    item(key = "pipeline") {
                        SettingActionRow(
                            icon = SingIcons.waveformStopwatch,
                            title = stringResource(id = R.string.title_engine_details),
                            description = stringResource(id = R.string.desc_settings_pipeline),
                            trailingIcon = chevron,
                            onClick = { onOpenSubPage(AppSubPage.PIPELINE) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Spacer(modifier = Modifier.navigationBarsPadding())
            }
        }

        SingTopBar(
            progress = progress,
            title = title,
            navigationIcon = if (showBack) {
                NavigationIcon.Back(onBack = onBack)
            } else {
                NavigationIcon.None
            }
        )
    }
}

/**
 * One settings category on its own page. The card itself is the one the app
 * already defines for that category.
 */
@Composable
fun SettingsCategoryScreen(
    subPage: AppSubPage,
    preserveSide: Boolean,
    canPreserveSide: Boolean,
    twoWaySlider: Boolean,
    allowZeroFloor: Boolean,
    smoothVocalRamp: Boolean,
    enablePitchShifting: Boolean,
    preserveVocalFormants: Boolean,
    pitchShiftEcoMode: Boolean,
    useLatinNotation: Boolean,
    pitchSingleRowMode: Boolean,
    forceSongEligibility: Boolean,
    blurUnfocusedLyrics: Boolean,
    centerGroupLyrics: Boolean,
    englishTranslationFallback: Boolean,
    thirdPartyLyrics: Boolean,
    spicyLyricsKey: String,
    lyricsTranslation: Boolean,
    geminiTranslation: Boolean,
    geminiApiKey: String,
    geminiModel: String,
    ecoMode: Boolean,
    mnnLowPrecision: Boolean,
    hardwareTarget: String,
    threadCount: Int,
    benchmarkState: BenchmarkUiState,
    isBenchmarkEnabled: Boolean,
    currentModel: ModelLoader.ModelInfo?,
    isOnnxModel: Boolean,
    isViNNetModel: Boolean,
    activeProvider: String,
    onPreserveSideChange: (Boolean) -> Unit,
    onTwoWaySliderChange: (Boolean) -> Unit,
    onAllowZeroFloorChange: (Boolean) -> Unit,
    onSmoothVocalRampChange: (Boolean) -> Unit,
    onEnablePitchShiftingChange: (Boolean) -> Unit,
    onPreserveVocalFormantsChange: (Boolean) -> Unit,
    onPitchShiftEcoModeChange: (Boolean) -> Unit,
    onUseLatinNotationChange: (Boolean) -> Unit,
    onPitchSingleRowModeChange: (Boolean) -> Unit,
    onForceSongEligibilityChange: (Boolean) -> Unit,
    onBlurUnfocusedLyricsChange: (Boolean) -> Unit,
    onCenterGroupLyricsChange: (Boolean) -> Unit,
    onEnglishTranslationFallbackChange: (Boolean) -> Unit,
    onThirdPartyLyricsChange: (Boolean) -> Unit,
    onSpicyLyricsKeyChange: (String) -> Unit,
    onLyricsTranslationChange: (Boolean) -> Unit,
    onGeminiTranslationChange: (Boolean) -> Unit,
    onGeminiApiKeyChange: (String) -> Unit,
    onGeminiModelChange: (String) -> Unit,
    onEcoModeChange: (Boolean) -> Unit,
    onMnnLowPrecisionChange: (Boolean) -> Unit,
    onHardwareTargetChange: (String) -> Unit,
    onThreadCountChange: (Int) -> Unit,
    onRunBenchmark: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** Row to pulse, picked by the "Random tweak" shortcut on the home tab. */
    highlightKey: String? = null
) {
    val title = stringResource(
        id = when (subPage) {
            AppSubPage.SING_SETTINGS -> R.string.title_sing_settings
            AppSubPage.PITCH_SHIFTING -> R.string.title_pitch_shifting
            AppSubPage.LYRICS -> R.string.title_lyrics_settings
            AppSubPage.PERFORMANCE -> R.string.title_performance_settings
            else -> R.string.title_engine_details
        }
    )

    val scrollState = rememberScrollState()
    val headerLayout = rememberCollapsingTopBarLayout(title)
    val progress = rememberCollapsingProgress(scrollState, headerLayout.collapseRange)

    PageSurface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .heightIn(min = LocalConfiguration.current.screenHeightDp.dp + headerLayout.collapseRange * 2)
                .padding(bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                CollapsingTopBarContentSpacer(headerLayout)

                CompositionLocalProvider(LocalSettingsHighlightKey provides highlightKey) {
                    when (subPage) {
                        AppSubPage.SING_SETTINGS -> SingSettingsCard(
                            preserveSide = preserveSide,
                            canPreserveSide = canPreserveSide,
                            twoWaySlider = twoWaySlider,
                            allowZeroFloor = allowZeroFloor,
                            smoothVocalRamp = smoothVocalRamp,
                            forceSongEligibility = forceSongEligibility,
                            onPreserveSideChange = onPreserveSideChange,
                            onTwoWaySliderChange = onTwoWaySliderChange,
                            onAllowZeroFloorChange = onAllowZeroFloorChange,
                            onSmoothVocalRampChange = onSmoothVocalRampChange,
                            onForceSongEligibilityChange = onForceSongEligibilityChange
                        )
                        AppSubPage.PITCH_SHIFTING -> PitchShiftingSettingsCard(
                            enablePitchShifting = enablePitchShifting,
                            preserveVocalFormants = preserveVocalFormants,
                            useLatinNotation = useLatinNotation,
                            pitchSingleRowMode = pitchSingleRowMode,
                            canPreserveSide = canPreserveSide,
                            onEnablePitchShiftingChange = onEnablePitchShiftingChange,
                            onPreserveVocalFormantsChange = onPreserveVocalFormantsChange,
                            onUseLatinNotationChange = onUseLatinNotationChange,
                            onPitchSingleRowModeChange = onPitchSingleRowModeChange
                        )
                        AppSubPage.LYRICS -> LyricsSettingsCard(
                            blurUnfocusedLyrics = blurUnfocusedLyrics,
                            centerGroupLyrics = centerGroupLyrics,
                            englishTranslationFallback = englishTranslationFallback,
                            thirdPartyLyrics = thirdPartyLyrics,
                            spicyLyricsKey = spicyLyricsKey,
                            lyricsTranslation = lyricsTranslation,
                            geminiTranslation = geminiTranslation,
                            geminiApiKey = geminiApiKey,
                            geminiModel = geminiModel,
                            onBlurUnfocusedLyricsChange = onBlurUnfocusedLyricsChange,
                            onCenterGroupLyricsChange = onCenterGroupLyricsChange,
                            onEnglishTranslationFallbackChange = onEnglishTranslationFallbackChange,
                            onThirdPartyLyricsChange = onThirdPartyLyricsChange,
                            onSpicyLyricsKeyChange = onSpicyLyricsKeyChange,
                            onLyricsTranslationChange = onLyricsTranslationChange,
                            onGeminiTranslationChange = onGeminiTranslationChange,
                            onGeminiApiKeyChange = onGeminiApiKeyChange,
                            onGeminiModelChange = onGeminiModelChange
                        )
                        AppSubPage.PERFORMANCE -> PerformanceSettingsCard(
                            ecoMode = ecoMode,
                            mnnLowPrecision = mnnLowPrecision,
                            hardwareTarget = hardwareTarget,
                            isOnnxModel = isOnnxModel,
                            isViNNetModel = isViNNetModel,
                            threadCount = threadCount,
                            enablePitchShifting = enablePitchShifting,
                            pitchShiftEcoMode = pitchShiftEcoMode,
                            onEcoModeChange = onEcoModeChange,
                            onMnnLowPrecisionChange = onMnnLowPrecisionChange,
                            onHardwareTargetChange = onHardwareTargetChange,
                            onThreadCountChange = onThreadCountChange,
                            onPitchShiftEcoModeChange = onPitchShiftEcoModeChange
                        )
                        else -> PipelineDetailsCard(
                            benchmarkState = benchmarkState,
                            isBenchmarkEnabled = isBenchmarkEnabled,
                            isOnnxModel = isOnnxModel,
                            currentModel = currentModel,
                            hardwareTarget = hardwareTarget,
                            mnnLowPrecision = mnnLowPrecision,
                            isViNNetModel = isViNNetModel,
                            activeProvider = activeProvider,
                            onRunBenchmark = onRunBenchmark,
                            showHeader = false
                        )
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
                Spacer(modifier = Modifier.navigationBarsPadding())
            }
        }

        SingTopBar(
            progress = progress,
            title = title,
            navigationIcon = NavigationIcon.Back(onBack = onBack)
        )
    }
}
