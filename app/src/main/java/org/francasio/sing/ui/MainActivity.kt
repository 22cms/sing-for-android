package org.francasio.sing.ui

import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.provider.WhatsNewStore
import org.francasio.sing.ui.components.BottomTabBar
import org.francasio.sing.ui.theme.AppleMusicSingTheme
import org.francasio.sing.ui.theme.BackgroundDark
import org.francasio.sing.audio.backend.InferenceBackend
import org.francasio.sing.audio.backend.OnnxBackendFactory
import org.francasio.sing.audio.backend.OnnxInferenceBackend
import org.francasio.sing.util.DeviceHelper
import org.francasio.sing.util.ModelDownloader
import org.francasio.sing.util.ModelLoader
import org.francasio.sing.R
import org.francasio.sing.util.NativeLibDownloader
import org.francasio.sing.update.UpdateChecker
import org.francasio.sing.update.UpdateInfo
import java.util.concurrent.Executors
import kotlin.math.sin

import org.francasio.sing.util.XposedStatus

class MainActivity : ComponentActivity() {

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val benchmarkRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val localSettingsChangedCallback: () -> Unit = {
        runOnUiThread { syncUiStatesWithSettings() }
    }
    private val isModuleLoadedState = mutableStateOf(false)
    private val selectedModelIdState = mutableStateOf(SingSettings.DEFAULT_MODEL_ID)
    private val currentTabState = mutableStateOf(AppTab.HOME)
    private val subPageState = mutableStateOf<AppSubPage?>(null)
    private val randomTweakState = mutableStateOf<SettingsTweak?>(null)
    private val tabOriginState = mutableStateOf<AppTab?>(null)
    private val openedFromMusicState = mutableStateOf(false)
    private val preserveSideState = mutableStateOf(false)
    private val twoWaySliderState = mutableStateOf(false)
    private val allowZeroFloorState = mutableStateOf(false)
    private val smoothVocalRampState = mutableStateOf(false)
    private val enablePitchShiftingState = mutableStateOf(false)
    private val preserveVocalFormantsState = mutableStateOf(false)
    private val pitchShiftEcoModeState = mutableStateOf(false)
    private val pitchSingleRowModeState = mutableStateOf(false)
    private val useLatinNotationState = mutableStateOf(false)
    private val forceSongEligibilityState = mutableStateOf(false)
    private val blurUnfocusedLyricsState = mutableStateOf(true)
    private val centerGroupLyricsState = mutableStateOf(true)
    private val englishTranslationFallbackState = mutableStateOf(true)
    private val thirdPartyLyricsState = mutableStateOf(false)
    private val spicyLyricsKeyState = mutableStateOf("")
    private val lyricsTranslationState = mutableStateOf(false)
    private val geminiTranslationState = mutableStateOf(false)
    private val geminiApiKeyState = mutableStateOf("")
    private val geminiModelState = mutableStateOf(
        org.francasio.sing.lyrics.LyricsTranslator.DEFAULT_MODEL
    )
    private val ecoModeState = mutableStateOf(true)
    private val mnnLowPrecisionState = mutableStateOf(true)
    private val hardwareTargetState = mutableStateOf(SingSettings.TARGET_NPU)
    private val threadCountState = mutableIntStateOf(4)
    private val materialYouState = mutableStateOf(true)
    private val qnnUnmappedSocModeState = mutableStateOf("")
    private val benchmarkState = mutableStateOf(BenchmarkUiState())
    private val isModuleVersionMismatchState = mutableStateOf(false)
    private val appVersionState = mutableStateOf("")
    private val moduleVersionState = mutableStateOf("")
    private val xposedManagerInfoState = mutableStateOf("")
    private val showRuntimeDownloadDialogState = mutableStateOf(false)
    private val runtimeDownloadLabelState = mutableStateOf("")
    private val runtimeDownloadProgressState = mutableFloatStateOf(0f)
    private var runtimeDownloadStarted = false
    private val showWhatsNewState = mutableStateOf(false)
    private var whatsNewSeenListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private val availableUpdateState = mutableStateOf<UpdateInfo?>(null)
    private val npuUpgradeSuggestionState = mutableStateOf<ModelLoader.ModelInfo?>(null)

    private fun syncUiStatesWithSettings() {
        selectedModelIdState.value = SingSettings.selectedModelId
        preserveSideState.value = SingSettings.preserveSide
        twoWaySliderState.value = SingSettings.twoWaySlider
        allowZeroFloorState.value = SingSettings.allowZeroFloor
        smoothVocalRampState.value = SingSettings.smoothVocalRamp
        enablePitchShiftingState.value = SingSettings.enablePitchShifting
        preserveVocalFormantsState.value = SingSettings.preserveVocalFormants
        pitchShiftEcoModeState.value = SingSettings.pitchShiftEcoMode
        pitchSingleRowModeState.value = SingSettings.getPitchSingleRowMode(this)
        useLatinNotationState.value = SingSettings.useLatinNotation
        forceSongEligibilityState.value = SingSettings.forceSongEligibility
        blurUnfocusedLyricsState.value = SingSettings.blurUnfocusedLyrics
        centerGroupLyricsState.value = SingSettings.centerGroupLyrics
        englishTranslationFallbackState.value = SingSettings.englishTranslationFallback
        thirdPartyLyricsState.value = SingSettings.thirdPartyLyrics
        spicyLyricsKeyState.value = SingSettings.spicyLyricsKey
        lyricsTranslationState.value = SingSettings.lyricsTranslation
        geminiTranslationState.value = SingSettings.geminiTranslation
        geminiApiKeyState.value = SingSettings.getGeminiApiKey(this)
        geminiModelState.value = SingSettings.getGeminiModel(this)
        ecoModeState.value = SingSettings.ecoMode
        mnnLowPrecisionState.value = SingSettings.mnnLowPrecision
        hardwareTargetState.value = SingSettings.hardwareTarget
        threadCountState.intValue = SingSettings.threadCount.coerceIn(1, 12)
        materialYouState.value = SingSettings.materialYou
        qnnUnmappedSocModeState.value = SingSettings.qnnUnmappedSocMode
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        androidx.appcompat.app.AppCompatDelegate.setDefaultNightMode(androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        openedFromMusicState.value = intent?.getBooleanExtra("from_apple_music", false) ?: false
        handleScreenIntent(intent)

        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val whatsNewLaunch = WhatsNewStore.evaluateLaunch(
            this,
            force = SingSettings.getForceWhatsNewSheet(this)
        )
        val isUpdated = whatsNewLaunch.isUpdated
        showWhatsNewState.value = whatsNewLaunch.shouldShow
        whatsNewSeenListener = WhatsNewStore.registerSeenListener(this) {
            runOnUiThread { showWhatsNewState.value = false }
        }

        SingSettings.loadLocal(this)
        ModelLoader.loadModels(this)
        // The cached catalog may already contain the QDQ16 sibling; the
        // refresh callback below retries once a freshly fetched catalog lands.
        maybeScheduleNpuUpgradePrompt(isUpdated)
        synchronized(SingSettings) {
            SingSettings.onLocalSettingsChanged = localSettingsChangedCallback
        }
        syncUiStatesWithSettings()
        bgExecutor.execute {
            SingSettings.updateHasDownloadedModels(this)
            ModelDownloader.prewarmDownloadStates(this, ModelLoader.AVAILABLE_MODELS)
            ModelLoader.refreshModels(this) {
                SingSettings.updateHasDownloadedModels(this, force = true)
                if (isUpdated) {
                    val updatedInfo = ModelLoader.findCatalogModel(SingSettings.selectedModelId)
                    if (updatedInfo != null) {
                        ModelLoader.saveSelectedModel(this, updatedInfo)
                        SingSettings.broadcastSettings(this)
                    }
                }
                runOnUiThread { maybeScheduleNpuUpgradePrompt(isUpdated) }
            }
            val update = UpdateChecker.check(
                this,
                packageInfo.versionName ?: XposedStatus.getAppVersion(this)
            )
            if (update != null) {
                runOnUiThread {
                    // Let the update sheet win; the NPU suggestion is still
                    // pending and will be offered on the next launch.
                    npuUpgradeSuggestionState.value = null
                    availableUpdateState.value = update
                }
            }
        }

        isModuleLoadedState.value = XposedStatus.isModuleActive(this)
        isModuleVersionMismatchState.value = XposedStatus.isModuleVersionMismatch(this)
        appVersionState.value = "v${XposedStatus.getAppVersion(this)}"
        moduleVersionState.value = XposedStatus.getModuleVersion(this)
        xposedManagerInfoState.value = XposedStatus.getEffectiveManagerInfo(this)

        XposedStatus.initServiceListener {
            runOnUiThread {
                isModuleLoadedState.value = XposedStatus.isModuleActive(this)
                isModuleVersionMismatchState.value = XposedStatus.isModuleVersionMismatch(this)
                moduleVersionState.value = XposedStatus.getModuleVersion(this)
                xposedManagerInfoState.value = XposedStatus.getEffectiveManagerInfo(this)
            }
        }

        setContent {
            val isModuleLoaded by isModuleLoadedState
            val selectedModelId by selectedModelIdState
            val currentTab by currentTabState
            val subPage by subPageState
            val randomTweak by randomTweakState
            val tabOrigin by tabOriginState
            val openedFromMusic by openedFromMusicState
            val preserveSide by preserveSideState
            val twoWaySlider by twoWaySliderState
            val allowZeroFloor by allowZeroFloorState
            val smoothVocalRamp by smoothVocalRampState
            val enablePitchShifting by enablePitchShiftingState
            val preserveVocalFormants by preserveVocalFormantsState
            val pitchShiftEcoMode by pitchShiftEcoModeState
            val pitchSingleRowMode by pitchSingleRowModeState
            val useLatinNotation by useLatinNotationState
            val forceSongEligibility by forceSongEligibilityState
            val blurUnfocusedLyrics by blurUnfocusedLyricsState
            val centerGroupLyrics by centerGroupLyricsState
            val englishTranslationFallback by englishTranslationFallbackState
            val thirdPartyLyrics by thirdPartyLyricsState
            val spicyLyricsKey by spicyLyricsKeyState
            val lyricsTranslation by lyricsTranslationState
            val geminiTranslation by geminiTranslationState
            val geminiApiKey by geminiApiKeyState
            val geminiModel by geminiModelState
            val ecoMode by ecoModeState
            val mnnLowPrecision by mnnLowPrecisionState
            val hardwareTarget by hardwareTargetState
            val threadCount by threadCountState
            val materialYou by materialYouState
            val currentBenchmarkState by benchmarkState
            val isModuleVersionMismatch by isModuleVersionMismatchState
            val appVersion by appVersionState
            val moduleVersion by moduleVersionState
            val xposedManagerInfo by xposedManagerInfoState
            val npuUpgradeSuggestion by npuUpgradeSuggestionState

            var backProgress by remember { mutableFloatStateOf(0f) }
            var isPredictiveBackActive by remember { mutableStateOf(false) }
            var closedViaPredictiveBack by remember { mutableStateOf(false) }
            val tabContentScale = remember { Animatable(1f) }
            val tabContentAlpha = remember { Animatable(1f) }

            val isOverlayVisible = subPage != null
            // Keep the page on screen while the close animation runs, otherwise
            // the exit slide has nothing to move out and closing looks instant.
            var lastSubPage by remember { mutableStateOf(subPage) }
            if (subPage != null && lastSubPage != subPage) lastSubPage = subPage

            LaunchedEffect(isOverlayVisible) {
                if (isOverlayVisible) {
                    backProgress = 0f
                    isPredictiveBackActive = false
                    closedViaPredictiveBack = false
                    launch { tabContentScale.animateTo(0.92f, tween(durationMillis = 280, easing = FastOutSlowInEasing)) }
                    launch { tabContentAlpha.animateTo(0.7f, tween(durationMillis = 240, easing = FastOutSlowInEasing)) }
                } else {
                    if (!closedViaPredictiveBack) {
                        launch { tabContentScale.animateTo(1f, tween(durationMillis = 280, easing = FastOutSlowInEasing)) }
                        launch { tabContentAlpha.animateTo(1f, tween(durationMillis = 240, easing = FastOutSlowInEasing)) }
                    } else {
                        tabContentScale.snapTo(1f)
                        tabContentAlpha.snapTo(1f)
                        closedViaPredictiveBack = false
                    }
                }
            }

            AppleMusicSingTheme(dynamicColor = materialYou) {
                if (isOverlayVisible) {
                    PredictiveBackHandler(enabled = true) { progressFlow: Flow<BackEventCompat> ->
                        var receivedProgress = false
                        try {
                            progressFlow.collect { event ->
                                receivedProgress = true
                                isPredictiveBackActive = true
                                backProgress = event.progress
                            }
                            if (receivedProgress) {
                                withContext(NonCancellable) {
                                    closedViaPredictiveBack = true
                                    val anim = Animatable(backProgress)
                                    anim.animateTo(1f, animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)) {
                                        backProgress = value
                                    }
                                    tabContentScale.snapTo(1f)
                                    tabContentAlpha.snapTo(1f)
                                    subPageState.value = null
                                    isPredictiveBackActive = false
                                    // Keep backProgress at 1f so unmounting frame does not jump back to center
                                }
                            } else {
                                closedViaPredictiveBack = false
                                subPageState.value = null
                            }
                        } catch (e: CancellationException) {
                            withContext(NonCancellable) {
                                val anim = Animatable(backProgress)
                                anim.animateTo(0f, animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)) {
                                    backProgress = value
                                }
                                isPredictiveBackActive = false
                                backProgress = 0f
                            }
                        }
                    }
                }

                // A tab opened from another tab goes back to that tab. Do not
                // intercept root back when the app came from Apple Music: the
                // system default finish() keeps the predictive back animation.
                BackHandler(enabled = !isOverlayVisible && tabOrigin != null) {
                    val origin = tabOrigin ?: return@BackHandler
                    tabOriginState.value = null
                    currentTabState.value = origin
                }

                Box(modifier = Modifier.fillMaxSize().background(BackgroundDark)) {
                    // Read the catalog version so a background catalog update
                    // recomposes the pages that show model information.
                    val catalogVersion = ModelLoader.catalogVersion
                    val activeModelInfo = remember(catalogVersion, selectedModelId) {
                        currentModelInfo(selectedModelId)
                    }
                    val canPreserveSide = activeModelInfo?.keepsBackingVocals != true
                    val isOnnxModel = activeModelInfo?.engine?.equals(SingSettings.ENGINE_ONNX, ignoreCase = true) == true
                    val isViNNetModel = activeModelInfo?.isViNNet == true ||
                        SingSettings.sanitizeModelId(selectedModelId).startsWith("apple_sing")
                    val activeProvider = if (currentBenchmarkState.result?.provider?.isNotBlank() == true) {
                        currentBenchmarkState.result!!.provider
                    } else {
                        SingSettings.activeProvider
                    }
                    val isBenchmarkEnabled = !currentBenchmarkState.isRunning &&
                        selectedModelId.isNotEmpty() && activeModelInfo != null

                    LaunchedEffect(isOnnxModel, isViNNetModel, hardwareTarget) {
                        if (isViNNetModel) {
                            if (hardwareTarget != SingSettings.TARGET_CPU) {
                                hardwareTargetState.value = SingSettings.TARGET_CPU
                                SingSettings.saveLocalString(this@MainActivity, SingSettings.KEY_HARDWARE_TARGET, SingSettings.TARGET_CPU)
                                SingSettings.broadcastSettings(this@MainActivity)
                            }
                        } else if (isOnnxModel &&
                            hardwareTarget != SingSettings.TARGET_NPU &&
                            hardwareTarget != SingSettings.TARGET_GPU &&
                            hardwareTarget != SingSettings.TARGET_CPU
                        ) {
                            hardwareTargetState.value = SingSettings.TARGET_NPU
                            SingSettings.saveLocalString(this@MainActivity, SingSettings.KEY_HARDWARE_TARGET, SingSettings.TARGET_NPU)
                            SingSettings.broadcastSettings(this@MainActivity)
                        }
                    }

                    val tabShowBack = tabOrigin != null || openedFromMusic
                    val onTabBack: () -> Unit = {
                        val origin = tabOrigin
                        if (origin != null) {
                            tabOriginState.value = null
                            currentTabState.value = origin
                        } else {
                            finish()
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val s = if (isPredictiveBackActive) (0.92f + backProgress * 0.08f) else tabContentScale.value
                                val a = if (isPredictiveBackActive) (0.7f + backProgress * 0.3f) else tabContentAlpha.value
                                scaleX = s
                                scaleY = s
                                alpha = a
                            }
                    ) {
                        AnimatedContent(
                            targetState = currentTab,
                            modifier = Modifier.fillMaxSize(),
                            label = "tab",
                            transitionSpec = {
                                val direction = if (targetState.ordinal > initialState.ordinal) 1 else -1
                                (
                                    slideInHorizontally(
                                        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
                                    ) { width -> direction * width / 6 } +
                                        fadeIn(animationSpec = tween(durationMillis = 180))
                                    ) togetherWith (
                                    slideOutHorizontally(
                                        animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
                                    ) { width -> -direction * width / 6 } +
                                        fadeOut(animationSpec = tween(durationMillis = 140))
                                    )
                            }
                        ) { tab ->
                        when (tab) {
                            AppTab.HOME -> HomeScreen(
                                isModuleLoaded = isModuleLoaded,
                                isModuleVersionMismatch = isModuleVersionMismatch,
                                appVersion = appVersion,
                                moduleVersion = moduleVersion,
                                xposedManagerInfo = xposedManagerInfo,
                                selectedModelId = selectedModelId,
                                threadCount = threadCount,
                                openedFromMusic = openedFromMusic,
                                onOpenModels = {
                                    if (currentTabState.value != AppTab.MODELS) {
                                        tabOriginState.value = currentTabState.value
                                    }
                                    currentTabState.value = AppTab.MODELS
                                },
                                onOpenBenchmark = { subPageState.value = AppSubPage.PIPELINE },
                                isBenchmarkEnabled = isBenchmarkEnabled,
                                onRandomTweak = {
                                    val tweak = SettingsTweak.random().resolved(
                                        pitchShiftingEnabled = enablePitchShiftingState.value,
                                        thirdPartyLyricsEnabled = thirdPartyLyricsState.value
                                    )
                                    randomTweakState.value = tweak
                                    subPageState.value = tweak.page
                                },
                                onBackFromMusic = { finish() }
                            )
                            AppTab.MODELS -> ModelSelectionScreen(
                                selectedModelId = selectedModelId,
                                onModelSelect = { modelId -> selectModel(modelId) },
                                showBack = tabShowBack,
                                onBack = onTabBack
                            )
                            AppTab.SETTINGS -> SettingsScreen(
                                showBack = tabShowBack,
                                onBack = onTabBack,
                                onOpenSubPage = { page ->
                                    randomTweakState.value = null
                                    subPageState.value = page
                                }
                            )
                            AppTab.INFO -> InfoScreen(
                                materialYou = materialYou,
                                onToggleMaterialYou = { enabled ->
                                    materialYouState.value = enabled
                                    SingSettings.setMaterialYou(this@MainActivity, enabled)
                                },
                                onVersionClick = { showWhatsNewState.value = true },
                                onOpenFlags = { subPageState.value = AppSubPage.FLAGS },
                                showBack = tabShowBack,
                                onBack = onTabBack
                            )
                        }
                        }
                    }

                    AnimatedVisibility(
                        visible = isOverlayVisible,
                        enter = slideInHorizontally(
                            initialOffsetX = { fullWidth -> fullWidth },
                            animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
                        ) + fadeIn(animationSpec = tween(durationMillis = 200)),
                        exit = if (closedViaPredictiveBack || isPredictiveBackActive) {
                            ExitTransition.None
                        } else {
                            slideOutHorizontally(
                                targetOffsetX = { fullWidth -> fullWidth },
                                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing)
                            ) + fadeOut(animationSpec = tween(durationMillis = 200))
                        }
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    if (isPredictiveBackActive || backProgress > 0.001f) {
                                        val s = 1f - backProgress * 0.10f
                                        scaleX = s
                                        scaleY = s
                                        translationX = backProgress * size.width
                                        alpha = (1f - backProgress * 0.15f).coerceIn(0f, 1f)
                                        clip = true
                                        shape = RoundedCornerShape((backProgress * 28).dp)
                                        shadowElevation = (backProgress * 16).dp.toPx()
                                    }
                                }
                        ) {
                            val closeOverlay: () -> Unit = {
                                closedViaPredictiveBack = false
                                randomTweakState.value = null
                                subPageState.value = null
                            }
                            when (lastSubPage) {
                                AppSubPage.SING_SETTINGS,
                                AppSubPage.PITCH_SHIFTING,
                                AppSubPage.LYRICS,
                                AppSubPage.PERFORMANCE,
                                AppSubPage.PIPELINE -> SettingsCategoryScreen(
                                    subPage = lastSubPage ?: AppSubPage.SING_SETTINGS,
                                    preserveSide = preserveSide,
                                    canPreserveSide = canPreserveSide,
                                    twoWaySlider = twoWaySlider,
                                    allowZeroFloor = allowZeroFloor,
                                    smoothVocalRamp = smoothVocalRamp,
                                    enablePitchShifting = enablePitchShifting,
                                    preserveVocalFormants = preserveVocalFormants,
                                    pitchShiftEcoMode = pitchShiftEcoMode,
                                    useLatinNotation = useLatinNotation,
                                    pitchSingleRowMode = pitchSingleRowMode,
                                    forceSongEligibility = forceSongEligibility,
                                    blurUnfocusedLyrics = blurUnfocusedLyrics,
                                    centerGroupLyrics = centerGroupLyrics,
                                    englishTranslationFallback = englishTranslationFallback,
                                    thirdPartyLyrics = thirdPartyLyrics,
                                    spicyLyricsKey = spicyLyricsKey,
                                    lyricsTranslation = lyricsTranslation,
                                    geminiTranslation = geminiTranslation,
                                    geminiApiKey = geminiApiKey,
                                    geminiModel = geminiModel,
                                    ecoMode = ecoMode,
                                    mnnLowPrecision = mnnLowPrecision,
                                    hardwareTarget = hardwareTarget,
                                    threadCount = threadCount,
                                    benchmarkState = currentBenchmarkState,
                                    isBenchmarkEnabled = isBenchmarkEnabled,
                                    currentModel = activeModelInfo,
                                    isOnnxModel = isOnnxModel,
                                    isViNNetModel = isViNNetModel,
                                    activeProvider = activeProvider,
                                    onPreserveSideChange = { isChecked ->
                                        preserveSideState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_PRESERVE_SIDE, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onTwoWaySliderChange = { isChecked ->
                                        twoWaySliderState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_TWO_WAY_SLIDER, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onAllowZeroFloorChange = { isChecked ->
                                        allowZeroFloorState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_ALLOW_ZERO_FLOOR, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onSmoothVocalRampChange = { isChecked ->
                                        smoothVocalRampState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_SMOOTH_VOCAL_RAMP, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onEnablePitchShiftingChange = { isChecked ->
                                        enablePitchShiftingState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_ENABLE_PITCH_SHIFTING, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onPreserveVocalFormantsChange = { isChecked ->
                                        preserveVocalFormantsState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_PRESERVE_VOCAL_FORMANTS, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onPitchShiftEcoModeChange = { isChecked ->
                                        pitchShiftEcoModeState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_PITCH_SHIFT_ECO_MODE, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onUseLatinNotationChange = { isChecked ->
                                        useLatinNotationState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_USE_LATIN_NOTATION, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onPitchSingleRowModeChange = { isChecked ->
                                        pitchSingleRowModeState.value = isChecked
                                        SingSettings.setPitchSingleRowMode(this@MainActivity, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onForceSongEligibilityChange = { isChecked ->
                                        forceSongEligibilityState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_FORCE_SONG_ELIGIBILITY, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onBlurUnfocusedLyricsChange = { isChecked ->
                                        blurUnfocusedLyricsState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_BLUR_UNFOCUSED_LYRICS, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onCenterGroupLyricsChange = { isChecked ->
                                        centerGroupLyricsState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_CENTER_GROUP_LYRICS, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onEnglishTranslationFallbackChange = { isChecked ->
                                        englishTranslationFallbackState.value = isChecked
                                        SingSettings.saveLocal(
                                            this@MainActivity,
                                            SingSettings.KEY_ENGLISH_TRANSLATION_FALLBACK,
                                            isChecked
                                        )
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onThirdPartyLyricsChange = { isChecked ->
                                        thirdPartyLyricsState.value = isChecked
                                        SingSettings.saveLocal(
                                            this@MainActivity,
                                            SingSettings.KEY_THIRD_PARTY_LYRICS,
                                            isChecked
                                        )
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onSpicyLyricsKeyChange = { key ->
                                        spicyLyricsKeyState.value = key
                                        SingSettings.setSpicyLyricsKey(this@MainActivity, key)
                                    },
                                    onLyricsTranslationChange = { isChecked ->
                                        lyricsTranslationState.value = isChecked
                                        SingSettings.saveLocal(
                                            this@MainActivity,
                                            SingSettings.KEY_LYRICS_TRANSLATION,
                                            isChecked
                                        )
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onGeminiTranslationChange = { isChecked ->
                                        geminiTranslationState.value = isChecked
                                        SingSettings.saveLocal(
                                            this@MainActivity,
                                            SingSettings.KEY_GEMINI_TRANSLATION,
                                            isChecked
                                        )
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onGeminiApiKeyChange = { key ->
                                        geminiApiKeyState.value = key
                                        SingSettings.setGeminiApiKey(this@MainActivity, key)
                                    },
                                    onGeminiModelChange = { model ->
                                        geminiModelState.value = model
                                        SingSettings.setGeminiModel(this@MainActivity, model)
                                    },
                                    onEcoModeChange = { isChecked ->
                                        ecoModeState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_ECO_MODE, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onMnnLowPrecisionChange = { isChecked ->
                                        mnnLowPrecisionState.value = isChecked
                                        SingSettings.saveLocal(this@MainActivity, SingSettings.KEY_MNN_LOW_PRECISION, isChecked)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onHardwareTargetChange = { target ->
                                        hardwareTargetState.value = target
                                        SingSettings.saveLocalString(this@MainActivity, SingSettings.KEY_HARDWARE_TARGET, target)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onThreadCountChange = { threads ->
                                        threadCountState.intValue = threads
                                        SingSettings.saveLocalInt(this@MainActivity, SingSettings.KEY_THREAD_COUNT, threads)
                                        SingSettings.broadcastSettings(this@MainActivity)
                                    },
                                    onRunBenchmark = { runBenchmarkForSelection() },
                                    onBack = closeOverlay,
                                    highlightKey = randomTweak
                                        ?.takeIf { it.page == lastSubPage }
                                        ?.key
                                )
                                AppSubPage.FLAGS -> FlagsScreen(onBack = closeOverlay)
                                null -> Unit
                            }
                        }
                    }

                    AnimatedVisibility(
                        visible = !isOverlayVisible,
                        modifier = Modifier.align(Alignment.BottomCenter),
                        enter = slideInVertically(
                            initialOffsetY = { fullHeight -> fullHeight },
                            animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
                        ) + fadeIn(animationSpec = tween(durationMillis = 160)),
                        exit = slideOutVertically(
                            targetOffsetY = { fullHeight -> fullHeight },
                            animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
                        ) + fadeOut(animationSpec = tween(durationMillis = 140))
                    ) {
                        BottomTabBar(
                            selectedTab = currentTab,
                                                            onTabSelected = { tab ->
                                    tabOriginState.value = null
                                    randomTweakState.value = null
                                    subPageState.value = null
                                currentTabState.value = tab
                            }
                        )
                    }

                    if (showRuntimeDownloadDialogState.value) {
                        AlertDialog(
                            onDismissRequest = {},
                            title = { Text(text = runtimeDownloadLabelState.value) },
                            text = {
                                LinearProgressIndicator(
                                    progress = { runtimeDownloadProgressState.value },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            },
                            confirmButton = {}
                        )
                    }
                }

                if (showWhatsNewState.value) {
                    val dismissWhatsNew = {
                        WhatsNewStore.markSeen(this@MainActivity)
                        showWhatsNewState.value = false
                    }
                    ReleaseHighlightsSheet(
                        mode = ReleaseSheetMode.WhatsNew,
                        onDismiss = dismissWhatsNew,
                        onPrimaryAction = dismissWhatsNew
                    )
                } else if (availableUpdateState.value != null) {
                    availableUpdateState.value?.let { update ->
                        val deferUpdate = {
                            UpdateChecker.defer(this@MainActivity, update.tagName)
                            availableUpdateState.value = null
                        }
                        ReleaseHighlightsSheet(
                            mode = ReleaseSheetMode.UpdateAvailable(update),
                            onDismiss = deferUpdate,
                            onPrimaryAction = {
                                availableUpdateState.value = null
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.releaseUrl)))
                            },
                            onSecondaryAction = deferUpdate
                        )
                    }
                } else if (npuUpgradeSuggestion != null) {
                    val suggestion = npuUpgradeSuggestion!!
                    val activeModel = currentModelInfo(selectedModelId)
                    NpuUpgradeDialog(
                        currentModelName = activeModel?.let {
                            "${it.modelDisplayName} (${it.displayName})"
                        } ?: selectedModelId,
                        suggestedModel = suggestion,
                        onSwitch = { acceptNpuUpgrade(suggestion) },
                        onDismiss = { dismissNpuUpgrade() }
                    )
                }
            }
        }
    }

    private fun currentModelInfo(modelId: String): ModelLoader.ModelInfo? =
        if (modelId.isEmpty()) null else ModelLoader.findCatalogModel(modelId)

    /**
     * Shows the one-time "switch to QDQ16" sheet after an update, but only when
     * the current model actually has a QDQ16 sibling and the device's HTP needs
     * integer precision. Called again after the catalog refresh because the
     * QDQ16 entries may only arrive with the freshly fetched catalog.
     */
    private fun maybeScheduleNpuUpgradePrompt(isUpdated: Boolean) {
        if (!isUpdated) return
        if (npuUpgradeSuggestionState.value != null) return
        if (NpuUpgradeNotice.wasAsked(this)) return
        if (!DeviceHelper.prefersQdq16Models(this)) return
        val upgrade = ModelLoader.findQdq16UpgradeFor(SingSettings.selectedModelId) ?: return
        npuUpgradeSuggestionState.value = upgrade
    }

    private fun acceptNpuUpgrade(info: ModelLoader.ModelInfo) {
        NpuUpgradeNotice.markAsked(this)
        npuUpgradeSuggestionState.value = null

        val downloaded = ModelDownloader.getDownloadState(this, info) is ModelDownloader.DownloadState.Completed
        if (downloaded) {
            switchToNpuModel(info)
            startNpuBenchmark()
            return
        }

        // Show the download in the model list, where the row already renders
        // progress and the completed selection.
        if (currentTabState.value != AppTab.MODELS) {
            tabOriginState.value = currentTabState.value
            currentTabState.value = AppTab.MODELS
        }
        // Integer-only HTPs are often absent from libQnnHtp's skeleton table;
        // use the "try all skeletons" mode the picker recommends for them.
        if (NativeLibDownloader.isUnmappedQualcommHtp(this) &&
            SingSettings.getQnnUnmappedSocMode(this).isEmpty()
        ) {
            SingSettings.setQnnUnmappedSocMode(this, SingSettings.QNN_UNMAPPED_ALL_SKELETONS)
            qnnUnmappedSocModeState.value = SingSettings.QNN_UNMAPPED_ALL_SKELETONS
        }
        ModelDownloader.startDownload(this, info) {
            switchToNpuModel(info)
            startNpuBenchmark()
        }
    }

    /** Verifies the NPU switch right away and shows the result. */
    private fun startNpuBenchmark() {
        subPageState.value = AppSubPage.PIPELINE
        runBenchmarkForSelection()
    }

    private fun dismissNpuUpgrade() {
        NpuUpgradeNotice.markAsked(this)
        npuUpgradeSuggestionState.value = null
    }

    private fun switchToNpuModel(info: ModelLoader.ModelInfo) {
        hardwareTargetState.value = SingSettings.TARGET_NPU
        SingSettings.saveLocalString(this, SingSettings.KEY_HARDWARE_TARGET, SingSettings.TARGET_NPU)
        selectModel(info.id)
    }

    /** Applies the hardware-target rules that belong to the selected model. */
    private fun selectModel(modelId: String) {
        selectedModelIdState.value = modelId
        SingSettings.saveLocalString(this, SingSettings.KEY_SELECTED_MODEL, modelId)
        val info = ModelLoader.findCatalogModel(modelId)
        if (info?.isViNNet == true || modelId.startsWith("apple_sing")) {
            hardwareTargetState.value = SingSettings.TARGET_CPU
            SingSettings.saveLocalString(this, SingSettings.KEY_HARDWARE_TARGET, SingSettings.TARGET_CPU)
        } else if (info?.engine?.equals(SingSettings.ENGINE_ONNX, ignoreCase = true) == true) {
            if (hardwareTargetState.value != SingSettings.TARGET_NPU &&
                hardwareTargetState.value != SingSettings.TARGET_GPU &&
                hardwareTargetState.value != SingSettings.TARGET_CPU
            ) {
                hardwareTargetState.value = SingSettings.TARGET_NPU
                SingSettings.saveLocalString(this, SingSettings.KEY_HARDWARE_TARGET, SingSettings.TARGET_NPU)
            }
        }
        SingSettings.broadcastSettings(this)
    }

    private fun runBenchmarkForSelection() {
        val modelId = selectedModelIdState.value
        if (modelId.isEmpty()) return
        if (!benchmarkRunning.compareAndSet(false, true)) {
            android.util.Log.i("AppleSing_Bench", "Ignoring benchmark request: another benchmark is running")
            return
        }
        benchmarkState.value = BenchmarkUiState(isRunning = true)
        val currentThreads = threadCountState.intValue
        val currentTarget = hardwareTargetState.value
        bgExecutor.execute {
            runBenchmark(
                currentThreads,
                currentTarget,
                modelId,
                onResult = { rtf, totalMs, stftMs, nnMs, istftMs, provider, audioFrames ->
                    runOnUiThread {
                        benchmarkState.value = BenchmarkUiState(
                            isRunning = false,
                            result = BenchmarkResult(
                                rtf = rtf,
                                totalMs = totalMs,
                                stftMs = stftMs,
                                nnMs = nnMs,
                                istftMs = istftMs,
                                threadCount = currentThreads,
                                provider = provider,
                                modelId = modelId,
                                audioFramesPerRun = audioFrames
                            )
                        )
                    }
                },
                onError = { message ->
                    runOnUiThread {
                        benchmarkState.value = BenchmarkUiState(
                            isRunning = false,
                            error = message
                        )
                    }
                }
            )
        }
    }

    private fun runBenchmark(
        threadCount: Int,
        hardwareTarget: String,
        modelId: String,
        onResult: (rtf: Double, totalMs: Double, stftMs: Double, nnMs: Double, istftMs: Double, provider: String, audioFrames: Int) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        try {
            require(modelId.isNotEmpty()) { "No model selected" }
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            android.util.Log.i("AppleSing_Bench", "Starting benchmark: threads=$threadCount, target=$hardwareTarget, modelId=$modelId")
            // A cached backend from a previous case would silently answer for the
            // requested provider (for example an XNNPACK session for a "plain CPU"
            // run), so every benchmark builds its own.
            ModelLoader.invalidateBackend()
            val backend = ModelLoader.getOrCreateBackend(this, applicationInfo.sourceDir, threadCount, hardwareTarget, modelId)
                ?: error("Could not initialize benchmark backend")
            val provider = ModelLoader.activeProviderShort
            android.util.Log.i("AppleSing_Bench", "Backend initialized: provider=${ModelLoader.activeProviderName}")

            if (backend.modelInfo.isTimeDomain) {
                val blockSize = backend.modelInfo.blockSize
                val pcmIn = FloatArray(blockSize * 2)
                val pcmOut = FloatArray(blockSize * 2)
                val twoPi = 2.0 * Math.PI
                for (i in 0 until blockSize) {
                    val s = (0.5 * sin(twoPi * 440.0 * i / 44100.0)).toFloat()
                    pcmIn[i * 2] = s
                    pcmIn[i * 2 + 1] = s
                }

                // Warmup
                val warmupT0 = System.currentTimeMillis()
                backend.runTimeDomain(pcmIn, pcmOut, blockSize)
                android.util.Log.i("AppleSing_Bench", "td warmup: ${System.currentTimeMillis() - warmupT0}ms")

                // Benchmark iterations (10 blocks)
                val iterations = 10
                var totalNnNs = 0L
                for (it in 0 until iterations) {
                    val t0 = System.nanoTime()
                    backend.runTimeDomain(pcmIn, pcmOut, blockSize)
                    val elapsedNs = System.nanoTime() - t0
                    totalNnNs += elapsedNs
                    android.util.Log.i("AppleSing_Bench", "td iter $it: ${elapsedNs / 1_000_000.0}ms")
                }

                val avgNn = maxOf(totalNnNs / iterations / 1_000_000.0, 0.1)
                val audioDurationMs = (blockSize * 1000.0) / backend.modelInfo.sampleRate
                val rtf = audioDurationMs / avgNn
                val hasNan = pcmOut.any { it.isNaN() || it.isInfinite() }

                android.util.Log.i("AppleSing_Bench", "Time-domain benchmark: avgNn=${avgNn}ms, rtf=$rtf, out[0]=${pcmOut[0]}, out[100]=${pcmOut[100]}, hasNaN=$hasNan")
                onResult(rtf, avgNn, 0.0, avgNn, 0.0, provider, blockSize)
                exportDebugIfRequested(backend)
                return
            }

            val result = org.francasio.sing.audio.SpectralBenchmark.run(backend)
            android.util.Log.i("AppleSing_Bench", "Benchmark successful: avgTotal=${result.totalMs}ms, rtf=${result.rtf}")
            onResult(result.rtf, result.totalMs, result.forwardMs, result.inferenceMs, result.inverseMs, provider, result.audioFrames)
            exportDebugIfRequested(backend)

        } catch (e: Throwable) {
            android.util.Log.e("AppleSing_Bench", "Benchmark failed: ${e.javaClass.simpleName}: ${e.message}", e)
            onError(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
        } finally {
            // Do not leave a benchmark-only session cached after the run.
            ModelLoader.invalidateBackend()
            benchmarkRunning.set(false)
        }
    }

    private fun handleScreenIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.getStringExtra("open_screen")) {
            "model_selection" -> {
                if (currentTabState.value != AppTab.MODELS) {
                    tabOriginState.value = currentTabState.value
                }
                subPageState.value = null
                currentTabState.value = AppTab.MODELS
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openedFromMusicState.value = intent.getBooleanExtra("from_apple_music", false)
        handleScreenIntent(intent)
        checkRunBenchmarkIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (SingSettings.getForceWhatsNewSheet(this) && !showWhatsNewState.value) {
            showWhatsNewState.value = true
        }
    }

    override fun onResume() {
        super.onResume()
        if (showWhatsNewState.value &&
            !SingSettings.getForceWhatsNewSheet(this) &&
            WhatsNewStore.isSeen(this)
        ) {
            showWhatsNewState.value = false
        }
        SingSettings.loadLocal(this)
        syncUiStatesWithSettings()
        // On upgrade, an ONNX model may already be selected while its runtime
        // libs are missing: fetch them up front with a visible dialog.
        val sel = selectedModelIdState.value
        val selectedInfo = ModelLoader.findCatalogModel(sel)
        val needsOnnxRuntime = selectedInfo?.isOnnx == true || sel.contains("onnx", ignoreCase = true)
        if (!runtimeDownloadStarted && needsOnnxRuntime &&
            !NativeLibDownloader.isOnnxRuntimeInstalled(this)) {
            runtimeDownloadStarted = true
            showRuntimeDownloadDialogState.value = true
            runtimeDownloadLabelState.value = getString(R.string.downloading_onnx_runtime)
            bgExecutor.execute {
                val ok = try {
                    NativeLibDownloader.ensureOnnxRuntime(this@MainActivity) { label, p ->
                        runOnUiThread {
                            runtimeDownloadLabelState.value = label
                            runtimeDownloadProgressState.value = p
                        }
                    }
                } catch (t: Throwable) {
                    android.util.Log.w("AppleSing", "Runtime download failed: ${t.message}")
                    false
                }
                runOnUiThread {
                    showRuntimeDownloadDialogState.value = false
                    // Allow a retry on the next resume after a transient failure.
                    if (!ok) runtimeDownloadStarted = false
                }
            }
        }
        isModuleLoadedState.value = XposedStatus.isModuleActive(this)
        isModuleVersionMismatchState.value = XposedStatus.isModuleVersionMismatch(this)
        appVersionState.value = "v${XposedStatus.getAppVersion(this)}"
        moduleVersionState.value = XposedStatus.getModuleVersion(this)
        xposedManagerInfoState.value = XposedStatus.getEffectiveManagerInfo(this)
        checkRunBenchmarkIntent(intent)
    }

    private fun checkRunBenchmarkIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("run_benchmark", false) == true) {
            intent.removeExtra("run_benchmark")
            // A recents/history relaunch replays the ORIGINAL launch intent (extras
            // included) when the process was killed, which once silently re-ran an
            // MDX ONNX bench in the background and ballooned the app to ~8 GB
            // (RSS+swap) and nearly took the whole device down. Never bench on a
            // history relaunch.
            if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
                android.util.Log.i("AppleSing_Bench", "Ignoring bench intent: activity relaunched from history")
                return
            }
            if ((applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
                android.util.Log.i("AppleSing_Bench", "Ignoring bench intent: debuggable build required")
                return
            }
            val t = intent.getIntExtra("threads", SingSettings.threadCount)
            val target = intent.getStringExtra("hardware_target") ?: if (intent.getBooleanExtra("force_cpu", false)) SingSettings.TARGET_CPU else SingSettings.hardwareTarget
            val m = intent.getStringExtra("model_id") ?: SingSettings.selectedModelId
            if (!benchmarkRunning.compareAndSet(false, true)) {
                android.util.Log.i("AppleSing_Bench", "Ignoring bench intent: benchmark already running")
                return
            }
            val prevQnnDebug = OnnxBackendFactory.qnnDebug
            val prevBypassXnnpack = OnnxBackendFactory.bypassXnnpack
            val prevMnnBackend = org.francasio.sing.audio.backend.MnnInferenceBackend.currentBackendPreference
            val prevMnnLowPrecision = SingSettings.mnnLowPrecision
            val dbg = intent.getIntExtra("qnn_debug", 0)
            OnnxBackendFactory.qnnDebug = dbg
            OnnxBackendFactory.bypassXnnpack = intent.getBooleanExtra("bypass_xnnpack", false)
            val mnnBackend = if (intent.hasExtra("mnn_backend")) {
                intent.getIntExtra("mnn_backend", org.francasio.sing.audio.backend.MnnInferenceBackend.BACKEND_AUTO)
            } else {
                org.francasio.sing.audio.backend.MnnInferenceBackend.BACKEND_AUTO
            }
            org.francasio.sing.audio.backend.MnnInferenceBackend.currentBackendPreference = mnnBackend
            if (intent.hasExtra("mnn_low_precision")) {
                SingSettings.mnnLowPrecision = intent.getBooleanExtra("mnn_low_precision", prevMnnLowPrecision)
            }
            bgExecutor.execute {
                try {
                    runBenchmark(
                        t,
                        target,
                        m,
                        onResult = { rtf, totalMs, stftMs, nnMs, istftMs, provider, audioFrames ->
                            android.util.Log.i("AppleSing_Bench", "Benchmark intent result: rtf=$rtf, total=$totalMs, stft=$stftMs, nn=$nnMs, istft=$istftMs, provider=$provider, audioFrames=$audioFrames")
                        },
                        onError = { message ->
                            android.util.Log.e("AppleSing_Bench", "Benchmark intent failed: $message")
                        }
                    )
                } finally {
                    org.francasio.sing.audio.backend.MnnInferenceBackend.currentBackendPreference = prevMnnBackend
                    OnnxBackendFactory.qnnDebug = prevQnnDebug
                    OnnxBackendFactory.bypassXnnpack = prevBypassXnnpack
                    SingSettings.mnnLowPrecision = prevMnnLowPrecision
                }
            }
        }
    }

    /**
     * Debug only (QNN profiler): close the session so QNN flushes its profiling
     * output, then copy artifacts somewhere adb can reach.
     */
    private fun exportDebugIfRequested(backend: InferenceBackend) {
        if (OnnxBackendFactory.qnnDebug <= 0) return
        try {
            (backend as? OnnxInferenceBackend)?.close()
            // Do not leave ModelLoader's cache pointing at the closed session.
            ModelLoader.invalidateBackend()
        } catch (t: Throwable) {
            android.util.Log.w("AppleSing_Bench", "Debug close failed: ${t.message}")
        }
        Thread.sleep(1000)
        OnnxBackendFactory.exportDebugArtifacts(this)
    }

    override fun onDestroy() {
        XposedStatus.clearServiceListener()
        whatsNewSeenListener?.let {
            WhatsNewStore.unregisterSeenListener(this, it)
            whatsNewSeenListener = null
        }
        synchronized(SingSettings) {
            if (SingSettings.onLocalSettingsChanged === localSettingsChangedCallback) {
                SingSettings.onLocalSettingsChanged = null
            }
        }
        super.onDestroy()
        bgExecutor.shutdown()
    }
}
