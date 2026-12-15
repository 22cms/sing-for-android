package org.francasio.sing.ui.sections

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.francasio.sing.R
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.SettingHardwareTargetRow
import org.francasio.sing.ui.components.SettingSliderRow
import org.francasio.sing.ui.components.SettingSwitchRow
import org.francasio.sing.ui.icons.SingIcons

/**
 * Performance settings: where the work runs on "Hardware", how carefully it
 * runs on "Quality".
 */
@Composable
fun PerformanceSettingsCard(
    ecoMode: Boolean,
    mnnLowPrecision: Boolean,
    hardwareTarget: String,
    isOnnxModel: Boolean,
    isViNNetModel: Boolean = false,
    threadCount: Int,
    enablePitchShifting: Boolean = false,
    pitchShiftEcoMode: Boolean = false,
    onEcoModeChange: (Boolean) -> Unit,
    onMnnLowPrecisionChange: (Boolean) -> Unit,
    onHardwareTargetChange: (String) -> Unit,
    onThreadCountChange: (Int) -> Unit,
    onPitchShiftEcoModeChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    // Low precision only has an effect on the MNN engine; every other engine
    // ignores it, so the row stays visible but disabled.
    val lowPrecisionEnabled = !isOnnxModel && !isViNNetModel
    val pitchOn = remember { mutableStateOf(enablePitchShifting) }
    LaunchedEffect(enablePitchShifting) { pitchOn.value = enablePitchShifting }

    GroupedSection(
        title = stringResource(id = R.string.title_hardware),
        key = "hardware_$isViNNetModel-$isOnnxModel",
        modifier = modifier
    ) {
        if (!isViNNetModel) {
            item(key = "hardware_target") {
                SettingHardwareTargetRow(
                    hardwareTarget = hardwareTarget,
                    isOnnx = isOnnxModel,
                    onHardwareTargetChange = onHardwareTargetChange
                )
            }
        }
        item(key = "thread_count") {
            SettingSliderRow(
                icon = SingIcons.layers3,
                title = stringResource(id = R.string.setting_thread_count_title),
                value = threadCount,
                valueRange = 1f..12f,
                onValueChange = onThreadCountChange,
                description = stringResource(id = R.string.setting_thread_count_desc)
            )
        }
        item(key = "eco_mode") {
            SettingSwitchRow(
                icon = SingIcons.thermometerLow,
                title = stringResource(id = R.string.setting_eco_mode_title),
                description = stringResource(id = R.string.setting_eco_mode_desc),
                checked = ecoMode,
                onCheckedChange = onEcoModeChange
            )
        }
    }

    GroupedSection(
        title = stringResource(id = R.string.title_quality),
        key = "quality"
    ) {
        item(key = "mnn_low_precision") {
            SettingSwitchRow(
                icon = SingIcons.squareGrid3x3Crossfilled,
                title = stringResource(id = R.string.setting_mnn_low_precision_title),
                description = stringResource(id = R.string.setting_mnn_low_precision_desc),
                checked = mnnLowPrecision && lowPrecisionEnabled,
                onCheckedChange = onMnnLowPrecisionChange,
                enabled = lowPrecisionEnabled
            )
        }
        item(key = "pitch_shift_eco", visible = { pitchOn.value }) {
            SettingSwitchRow(
                icon = SingIcons.leaf,
                title = stringResource(id = R.string.setting_pitch_shift_eco_title),
                description = stringResource(id = R.string.setting_pitch_shift_eco_desc),
                checked = pitchShiftEcoMode,
                onCheckedChange = onPitchShiftEcoModeChange
            )
        }
    }
}
