package org.francasio.sing.ui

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.francasio.sing.R
import org.francasio.sing.ui.components.CollapsingTopBarContentSpacer
import org.francasio.sing.ui.components.rememberCollapsingTopBarLayout
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.components.rememberCollapsingProgress
import org.francasio.sing.ui.sections.MainTopBar
import org.francasio.sing.ui.sections.PerformanceSettingsCard
import org.francasio.sing.ui.sections.PipelineDetailsCard
import org.francasio.sing.ui.sections.PitchShiftingSettingsCard
import org.francasio.sing.ui.sections.QuickActionsRow
import org.francasio.sing.ui.sections.LyricsSettingsCard
import org.francasio.sing.ui.sections.SingSettingsCard
import org.francasio.sing.ui.sections.StatusCard
import org.francasio.sing.ui.theme.AppleMusicSingTheme
import org.francasio.sing.ui.theme.BackgroundDark
import org.francasio.sing.util.DeviceHelper
import org.francasio.sing.util.ModelLoader

data class BenchmarkUiState(
    val isRunning: Boolean = false,
    val result: BenchmarkResult? = null
)

data class BenchmarkResult(
    val rtf: Double,
    val totalMs: Double,
    val stftMs: Double,
    val nnMs: Double,
    val istftMs: Double,
    val threadCount: Int,
    val provider: String = "",
    val modelId: String = "",
    val audioFramesPerRun: Int = 0
)

@Composable
fun MainScreen(
    isModuleLoaded: Boolean = false,
    isModuleVersionMismatch: Boolean = false,
    appVersion: String = "",
    moduleVersion: String = "",
    xposedManagerInfo: String = "",
    preserveSide: Boolean,
    canPreserveSide: Boolean = true,
    twoWaySlider: Boolean,
    allowZeroFloor: Boolean,
    smoothVocalRamp: Boolean,
    enablePitchShifting: Boolean,
    preserveVocalFormants: Boolean,
    pitchShiftEcoMode: Boolean,
    useLatinNotation: Boolean,
    forceSongEligibility: Boolean,
    blurUnfocusedLyrics: Boolean,
    centerGroupLyrics: Boolean,
    englishTranslationFallback: Boolean,
    ecoMode: Boolean,
    mnnLowPrecision: Boolean,
    hardwareTarget: String,
    selectedModelId: String,
    threadCount: Int,
    benchmarkState: BenchmarkUiState,
    onPreserveSideChange: (Boolean) -> Unit,
    onTwoWaySliderChange: (Boolean) -> Unit,
    onAllowZeroFloorChange: (Boolean) -> Unit,
    onSmoothVocalRampChange: (Boolean) -> Unit,
    onEnablePitchShiftingChange: (Boolean) -> Unit,
    onPreserveVocalFormantsChange: (Boolean) -> Unit,
    onPitchShiftEcoModeChange: (Boolean) -> Unit,
    onUseLatinNotationChange: (Boolean) -> Unit,
    onForceSongEligibilityChange: (Boolean) -> Unit,
    onBlurUnfocusedLyricsChange: (Boolean) -> Unit,
    onCenterGroupLyricsChange: (Boolean) -> Unit,
    onEnglishTranslationFallbackChange: (Boolean) -> Unit,
    onEcoModeChange: (Boolean) -> Unit,
    onMnnLowPrecisionChange: (Boolean) -> Unit,
    onHardwareTargetChange: (String) -> Unit,
    onThreadCountChange: (Int) -> Unit,
    onRunBenchmark: () -> Unit,
    activeProvider: String = "",
    openedFromMusic: Boolean = false,
    onNavigateToModelSelection: (scrollToSelected: Boolean) -> Unit = {},
    onNavigateToInfo: () -> Unit = {},
    onBackFromMusic: () -> Unit = {},
    onOpenFlags: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val apkVersion = remember(context) { DeviceHelper.getAppVersion(context) }

    val currentModel = if (selectedModelId.isNotEmpty()) ModelLoader.findCatalogModel(selectedModelId) else null
    val isOnnxModel = currentModel?.engine?.equals(SingSettings.ENGINE_ONNX, ignoreCase = true) == true
    val isViNNetModel = currentModel?.isViNNet == true ||
        SingSettings.sanitizeModelId(selectedModelId).startsWith("apple_sing")

    LaunchedEffect(isOnnxModel, isViNNetModel, hardwareTarget) {
        if (isViNNetModel) {
            if (hardwareTarget != SingSettings.TARGET_CPU) {
                onHardwareTargetChange(SingSettings.TARGET_CPU)
            }
        } else if (isOnnxModel &&
            hardwareTarget != SingSettings.TARGET_NPU &&
            hardwareTarget != SingSettings.TARGET_GPU &&
            hardwareTarget != SingSettings.TARGET_CPU
        ) {
            onHardwareTargetChange(SingSettings.TARGET_NPU)
        }
    }

    val scrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()
    val headerLayout = rememberCollapsingTopBarLayout(stringResource(R.string.app_name))
    val progress = rememberCollapsingProgress(scrollState, headerLayout.collapseRange)

    val isBenchmarkEnabled = !benchmarkState.isRunning && selectedModelId.isNotEmpty() && currentModel != null

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BackgroundDark)
    ) {
        // Main Scrollable Content
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                CollapsingTopBarContentSpacer(headerLayout)

                Spacer(modifier = Modifier.height(22.dp))

                // 1. Status Card
                StatusCard(
                    isModuleLoaded = isModuleLoaded,
                    isModuleVersionMismatch = isModuleVersionMismatch,
                    appVersion = appVersion,
                    moduleVersion = moduleVersion,
                    xposedManagerInfo = xposedManagerInfo,
                    selectedModelId = selectedModelId,
                    currentModel = currentModel,
                    threadCount = threadCount,
                    onNavigateToModelSelection = onNavigateToModelSelection
                )

                // 2. Action Buttons Row
                QuickActionsRow(
                    isBenchmarkEnabled = isBenchmarkEnabled,
                    onNavigateToModelSelection = onNavigateToModelSelection,
                    onRunBenchmark = {
                        onRunBenchmark()
                        coroutineScope.launch {
                            scrollState.animateScrollTo(scrollState.maxValue)
                        }
                    }
                )

                // 3. Sing Settings Section
                SingSettingsCard(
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

                Spacer(modifier = Modifier.height(16.dp))

                // 3a. Pitch Shifting Section
                PitchShiftingSettingsCard(
                    enablePitchShifting = enablePitchShifting,
                    preserveVocalFormants = preserveVocalFormants,
                    pitchShiftEcoMode = pitchShiftEcoMode,
                    useLatinNotation = useLatinNotation,
                    canPreserveSide = canPreserveSide,
                    onEnablePitchShiftingChange = onEnablePitchShiftingChange,
                    onPreserveVocalFormantsChange = onPreserveVocalFormantsChange,
                    onPitchShiftEcoModeChange = onPitchShiftEcoModeChange,
                    onUseLatinNotationChange = onUseLatinNotationChange
                )

                Spacer(modifier = Modifier.height(16.dp))

                // 3b. Lyrics Section
                LyricsSettingsCard(
                    blurUnfocusedLyrics = blurUnfocusedLyrics,
                    centerGroupLyrics = centerGroupLyrics,
                    englishTranslationFallback = englishTranslationFallback,
                    onBlurUnfocusedLyricsChange = onBlurUnfocusedLyricsChange,
                    onCenterGroupLyricsChange = onCenterGroupLyricsChange,
                    onEnglishTranslationFallbackChange = onEnglishTranslationFallbackChange
                )

                Spacer(modifier = Modifier.height(16.dp))

                // 4. Performance & Hardware Section
                PerformanceSettingsCard(
                    ecoMode = ecoMode,
                    mnnLowPrecision = mnnLowPrecision,
                    hardwareTarget = hardwareTarget,
                    isOnnxModel = isOnnxModel,
                    isViNNetModel = isViNNetModel,
                    threadCount = threadCount,
                    onEcoModeChange = onEcoModeChange,
                    onMnnLowPrecisionChange = onMnnLowPrecisionChange,
                    onHardwareTargetChange = onHardwareTargetChange,
                    onThreadCountChange = onThreadCountChange
                )

                Spacer(modifier = Modifier.height(16.dp))

                // 5. Processing & Pipeline Details
                PipelineDetailsCard(
                    benchmarkState = benchmarkState,
                    isBenchmarkEnabled = isBenchmarkEnabled,
                    isOnnxModel = isOnnxModel,
                    currentModel = currentModel,
                    hardwareTarget = hardwareTarget,
                    mnnLowPrecision = mnnLowPrecision,
                    isViNNetModel = isViNNetModel,
                    activeProvider = activeProvider,
                    onRunBenchmark = onRunBenchmark
                )

                Spacer(modifier = Modifier.height(24.dp))
                Spacer(modifier = Modifier.navigationBarsPadding())
            }
        }

        // Pinned Top Bar & Animated Header
        MainTopBar(
            progress = progress,
            openedFromMusic = openedFromMusic,
            onBackFromMusic = onBackFromMusic,
            onNavigateToInfo = onNavigateToInfo
        )
    }
}

@Preview(showBackground = true)
@Composable
fun MainScreenPreview() {
    AppleMusicSingTheme {
        MainScreen(
            isModuleLoaded = true,
            preserveSide = false,
            twoWaySlider = true,
            allowZeroFloor = true,
            smoothVocalRamp = false,
            enablePitchShifting = true,
            preserveVocalFormants = false,
            pitchShiftEcoMode = false,
            useLatinNotation = false,
            forceSongEligibility = true,
            blurUnfocusedLyrics = true,
            centerGroupLyrics = true,
            englishTranslationFallback = true,
            ecoMode = true,
            mnnLowPrecision = true,
            hardwareTarget = SingSettings.TARGET_NPU,
            selectedModelId = "uvr_mdxnet_fp16",
            threadCount = 4,
            benchmarkState = BenchmarkUiState(
                isRunning = false,
                result = BenchmarkResult(
                    rtf = 3.2,
                    totalMs = 1850.0,
                    stftMs = 12.0,
                    nnMs = 1820.0,
                    istftMs = 18.0,
                    threadCount = 4,
                    provider = "ONNX QNN (Hexagon HTP NPU)"
                )
            ),
            onPreserveSideChange = {},
            onTwoWaySliderChange = {},
            onAllowZeroFloorChange = {},
            onSmoothVocalRampChange = {},
            onEnablePitchShiftingChange = {},
            onPreserveVocalFormantsChange = {},
            onPitchShiftEcoModeChange = {},
            onUseLatinNotationChange = {},
            onForceSongEligibilityChange = {},
            onBlurUnfocusedLyricsChange = {},
            onCenterGroupLyricsChange = {},
            onEnglishTranslationFallbackChange = {},
            onEcoModeChange = {},
            onMnnLowPrecisionChange = {},
            onHardwareTargetChange = {},
            onThreadCountChange = {},
            onRunBenchmark = {}
        )
    }
}
