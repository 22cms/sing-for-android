package org.francasio.sing.ui.sections

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.BenchmarkUiState
import org.francasio.sing.ui.components.PipelineSpecRow
import org.francasio.sing.ui.components.SectionHeader
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.BackgroundDark
import org.francasio.sing.ui.theme.*
import org.francasio.sing.util.DeviceHelper
import org.francasio.sing.util.ModelLoader
import org.francasio.sing.util.NativeLibDownloader
import org.francasio.sing.util.OnnxRuntimeVariant
import java.util.Locale

/**
 * Latency text for the details card. Steps under 10 ms keep one decimal, so a
 * 2.4 ms run is not shown as a flat 2 ms; larger values round to whole ms.
 */
private fun formatMs(value: Double): String =
    if (value < 9.95) String.format(Locale.US, "%.1f", value)
    else String.format(Locale.US, "%.0f", value)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PipelineDetailsCard(
    benchmarkState: BenchmarkUiState,
    isBenchmarkEnabled: Boolean,
    isOnnxModel: Boolean,
    currentModel: ModelLoader.ModelInfo?,
    hardwareTarget: String,
    mnnLowPrecision: Boolean = true,
    isViNNetModel: Boolean = currentModel?.isViNNet == true,
    activeProvider: String,
    onRunBenchmark: () -> Unit,
    showHeader: Boolean = true,
    modifier: Modifier = Modifier
) {
    val isMaterialYou = LocalIsMaterialYou.current
    val context = LocalContext.current
    val runtimeVariant = NativeLibDownloader.runtimeVariant(context)

    Column(modifier = modifier.fillMaxWidth()) {
        if (showHeader) {
            SectionHeader(title = stringResource(id = R.string.title_engine_details))
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = CardDark),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
        ) {
            Column(modifier = Modifier.padding(20.dp)) {
                // Header
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painter = SingIcons.speedometer70,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(14.dp))
                    Column {
                        Text(
                            text = stringResource(id = R.string.title_benchmark),
                            color = TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = stringResource(id = R.string.desc_benchmark_subtitle),
                            color = TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                val btnTextColor = androidx.compose.material3.MaterialTheme.colorScheme.onPrimary

                val benchmarkInteraction = remember { MutableInteractionSource() }
                val isBenchmarkPressed by benchmarkInteraction.collectIsPressedAsState()
                // Pill at rest, squircle while pressed or while disabled.
                val benchmarkCorner by animateFloatAsState(
                    targetValue = if (isBenchmarkPressed || !isBenchmarkEnabled) 8f else 24f,
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                    label = "benchmarkButtonShape"
                )

                Button(
                    onClick = onRunBenchmark,
                    enabled = isBenchmarkEnabled,
                    interactionSource = benchmarkInteraction,
                    shape = RoundedCornerShape(benchmarkCorner.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Primary,
                        disabledContainerColor = Primary.copy(alpha = 0.35f)
                    )
                ) {
                    Text(
                        text = if (benchmarkState.isRunning) {
                            stringResource(id = R.string.btn_benchmarking)
                        } else {
                            stringResource(id = R.string.btn_run_benchmark)
                        },
                        color = if (isBenchmarkEnabled) btnTextColor else btnTextColor.copy(alpha = 0.5f),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                if (benchmarkState.isRunning) {
                    Spacer(modifier = Modifier.height(16.dp))
                    LinearWavyProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = Primary,
                        trackColor = SurfaceContainerHigh
                    )
                }

                benchmarkState.error?.let { error ->
                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = DividerDark.copy(alpha = 0.5f))
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = stringResource(id = R.string.benchmark_error_detail, error),
                        color = DefaultYellowError,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                benchmarkState.result?.let { result ->
                    Spacer(modifier = Modifier.height(16.dp))
                    HorizontalDivider(color = DividerDark.copy(alpha = 0.5f))
                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(id = R.string.label_processing_speed),
                            color = TextSecondary,
                            fontSize = 13.5.sp
                        )
                        val isFast = result.rtf >= 1.2
                        val badgeBg = when {
                            !isFast -> SurfaceContainerHigh
                            isMaterialYou -> Primary
                            else -> Primary.copy(alpha = 0.16f)
                        }
                        val badgeTextColor = when {
                            !isFast -> TextSecondary
                            isMaterialYou -> Accent2_900
                            else -> Primary
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(badgeBg)
                                .padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = if (result.rtf <= 0.0) stringResource(id = R.string.benchmark_failed) else stringResource(id = R.string.benchmark_rtf_format, result.rtf),
                                color = badgeTextColor,
                                fontSize = 14.sp,
                                fontWeight = if (isFast) FontWeight.SemiBold else FontWeight.Medium
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    val verdictColor = if (result.rtf >= 1.2) {
                        Primary
                    } else {
                        TextSecondary
                    }
                    Text(
                        text = if (result.rtf <= 0.0) {
                            stringResource(id = R.string.benchmark_failed)
                        } else if (result.rtf >= 1.2) {
                            stringResource(id = R.string.verdict_fast_enough)
                        } else {
                            stringResource(id = R.string.verdict_too_slow)
                        },
                        color = verdictColor,
                        fontSize = 12.sp,
                        fontStyle = FontStyle.Italic
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))
                HorizontalDivider(color = DividerDark.copy(alpha = 0.5f))
                Spacer(modifier = Modifier.height(12.dp))

                // Technical readout specs
                val isQnn = runtimeVariant == OnnxRuntimeVariant.QNN
                val onnxVersionShort = NativeLibDownloader.ONNX_RUNTIME_VERSION.substringBeforeLast('.')
                val qnnPluginShort = NativeLibDownloader.QNN_EP_PLUGIN_VERSION.removeSuffix(".0")
                val neuralEngineText = when {
                    currentModel?.isViNNet == true -> "Native Vi-NNet (NEON C++)"
                    isOnnxModel -> if (isQnn) "ONNX Runtime v$onnxVersionShort (QNN v$qnnPluginShort)" else "ONNX Runtime v$onnxVersionShort"
                    else -> "Alibaba MNN v3.6.1"
                }
                PipelineSpecRow(
                    label = stringResource(id = R.string.label_neural_engine),
                    value = neuralEngineText
                )
                // The NPU/HTP backends force FP16 execution. Libraries do not report
                // on-the-fly quantization, so we infer it from an FP32 model running
                // on an NPU target (ONNX QNN HTP / MNN QNN).
                val modelPrecision = currentModel?.precision?.uppercase() ?: "FP16"
                val precisionLabel: String
                val precisionWarn: Boolean
                when {
                    currentModel == null -> {
                        precisionLabel = "FP16"
                        precisionWarn = false
                    }
                    modelPrecision == "FP32" && hardwareTarget == SingSettings.TARGET_NPU && (isOnnxModel || currentModel.isMnn) -> {
                        precisionLabel = "FP32→FP16"
                        precisionWarn = true
                    }
                    currentModel.isMnn && hardwareTarget != SingSettings.TARGET_NPU -> {
                        if (mnnLowPrecision && modelPrecision == "FP32") {
                            precisionLabel = "FP32→FP16"
                            precisionWarn = true
                        } else if (!mnnLowPrecision && modelPrecision == "FP16") {
                            precisionLabel = "FP16→FP32"
                            precisionWarn = false
                        } else {
                            precisionLabel = modelPrecision
                            precisionWarn = false
                        }
                    }
                    else -> {
                        precisionLabel = modelPrecision
                        precisionWarn = false
                    }
                }
                PipelineSpecRow(
                    label = stringResource(id = R.string.label_compute_precision),
                    value = precisionLabel,
                    valueColor = if (precisionWarn) DefaultYellowError else TextPrimary
                )

                val hasBenchResult = benchmarkState.result?.provider?.isNotBlank() == true
                val benchProvider = benchmarkState.result?.provider ?: ""
                val effectiveProvider = if (hasBenchResult) benchProvider else activeProvider
                val hasProviderInfo = effectiveProvider.isNotBlank()

                val isQnnReady = DeviceHelper.isQualcommWithHexagonHtp &&
                        (runtimeVariant == OnnxRuntimeVariant.QNN || NativeLibDownloader.isQnnRuntimeInstalled(context))

                val isHardwareFallback = if (isViNNetModel) {
                    false
                } else if (hasProviderInfo) {
                    when (hardwareTarget) {
                        SingSettings.TARGET_NPU -> !effectiveProvider.contains("HTP", ignoreCase = true) && !effectiveProvider.contains("NPU", ignoreCase = true)
                        SingSettings.TARGET_GPU -> !effectiveProvider.contains("GPU", ignoreCase = true) && !effectiveProvider.contains("OpenCL", ignoreCase = true) && !effectiveProvider.contains("Vulkan", ignoreCase = true)
                        SingSettings.TARGET_NNAPI -> !effectiveProvider.contains("NNAPI", ignoreCase = true)
                        else -> false
                    }
                } else {
                    when (hardwareTarget) {
                        SingSettings.TARGET_NPU -> !isQnnReady
                        else -> false
                    }
                }

                val actualHardwareDisplay = if (isViNNetModel) {
                    "CPU (required by Vi-NNet)"
                } else if (hasProviderInfo) {
                    if (isHardwareFallback) {
                        val fallbackTarget = when {
                            effectiveProvider.contains("CPU", ignoreCase = true) || effectiveProvider.contains("XNNPACK", ignoreCase = true) -> "CPU"
                            effectiveProvider.contains("GPU", ignoreCase = true) || effectiveProvider.contains("OpenCL", ignoreCase = true) || effectiveProvider.contains("Vulkan", ignoreCase = true) -> "GPU"
                            else -> effectiveProvider
                        }
                        val requested = when (hardwareTarget) {
                            SingSettings.TARGET_NPU -> "NPU"
                            SingSettings.TARGET_GPU -> "GPU"
                            SingSettings.TARGET_NNAPI -> "NNAPI"
                            else -> hardwareTarget
                        }
                        "$fallbackTarget (Fallback from $requested)"
                    } else {
                        effectiveProvider
                    }
                } else if (isHardwareFallback) {
                    val requested = when (hardwareTarget) {
                        SingSettings.TARGET_NPU -> "NPU"
                        SingSettings.TARGET_GPU -> "GPU"
                        SingSettings.TARGET_NNAPI -> "NNAPI"
                        else -> hardwareTarget
                    }
                    "CPU (Fallback from $requested)"
                } else {
                    when (hardwareTarget) {
                        SingSettings.TARGET_NPU -> "Qualcomm Hexagon HTP NPU"
                        SingSettings.TARGET_GPU -> if (isOnnxModel) "Vulkan Mobile GPU (WebGPU)" else "OpenCL / Vulkan Mobile GPU"
                        SingSettings.TARGET_NNAPI -> "Android NNAPI"
                        else -> "Multi-threaded CPU"
                    }
                }

                PipelineSpecRow(
                    label = stringResource(id = R.string.label_target_hardware),
                    value = actualHardwareDisplay,
                    valueColor = if (isHardwareFallback) DefaultYellowError else TextPrimary
                )
                PipelineSpecRow(
                    label = stringResource(id = R.string.label_audio_pipeline),
                    value = when {
                        currentModel?.isTimeDomain == true -> "Time-Domain Frame Pacing (${currentModel.blockSize}) ➔ NN"
                        currentModel?.isVr3Band == true -> "3-band KissFFT STFT (768) ➔ NN ➔ iSTFT"
                        else -> "KissFFT STFT (${currentModel?.fftSize ?: 6144}) ➔ NN ➔ iSTFT"
                    }
                )
                // The rate comes from the selected model: Band-SCNet runs at 48 kHz,
                // the 44.1 kHz models keep 44.1 kHz.
                val audioRate = currentModel?.sampleRate ?: 44100
                val audioRateLabel = if (audioRate % 1000 == 0) "${audioRate / 1000} kHz"
                    else String.format(Locale.US, "%.1f kHz", audioRate / 1000.0)
                PipelineSpecRow(
                    label = stringResource(id = R.string.label_audio_format),
                    value = "$audioRateLabel • Stereo"
                )

                benchmarkState.result?.let { result ->
                    val resultModel = ModelLoader.findCatalogModel(result.modelId) ?: currentModel
                    val isTimeDomain = resultModel?.isTimeDomain == true
                    val resultSampleRate = resultModel?.sampleRate ?: 44100
                    PipelineSpecRow(
                        label = stringResource(id = R.string.label_chunk_latency),
                        value = stringResource(
                            R.string.benchmark_processing_new_audio,
                            formatMs(result.totalMs),
                            result.audioFramesPerRun * 1000.0 / resultSampleRate
                        )
                    )
                    PipelineSpecRow(
                        label = stringResource(id = R.string.label_breakdown),
                        value = if (isTimeDomain) "Time-Domain NN: ${formatMs(result.nnMs)}ms" else "STFT: ${formatMs(result.stftMs)}ms • NN: ${formatMs(result.nnMs)}ms • iSTFT: ${formatMs(result.istftMs)}ms"
                    )
                }
            }
        }
    }
}
