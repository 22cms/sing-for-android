package org.francasio.sing.ui.sections

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.SettingSwitchRow
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.TextSecondary

/**
 * Pitch shifting settings: the on/off switch on "Basic", the rest on
 * "Advanced".
 */
@Composable
fun PitchShiftingSettingsCard(
    enablePitchShifting: Boolean,
    preserveVocalFormants: Boolean,
    useLatinNotation: Boolean,
    pitchSingleRowMode: Boolean,
    onEnablePitchShiftingChange: (Boolean) -> Unit,
    onPreserveVocalFormantsChange: (Boolean) -> Unit,
    onUseLatinNotationChange: (Boolean) -> Unit,
    onPitchSingleRowModeChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    canPreserveSide: Boolean = true
) {
    // Keep the page switches in local state so the dependent rows hide at once,
    // without waiting for the settings screen to reload.
    val pitchOn = remember { mutableStateOf(enablePitchShifting) }
    LaunchedEffect(enablePitchShifting) { pitchOn.value = enablePitchShifting }

    GroupedSection(
        title = stringResource(id = R.string.title_basic),
        key = "basic",
        modifier = modifier
    ) {
        item(key = "enable_pitch_shifting") {
            SettingSwitchRow(
                icon = SingIcons.tuningforkExcited,
                title = stringResource(id = R.string.setting_enable_pitch_shifting_title),
                description = stringResource(id = R.string.desc_enable_pitch_shifting),
                checked = pitchOn.value,
                onCheckedChange = {
                    pitchOn.value = it
                    onEnablePitchShiftingChange(it)
                }
            )
        }
        item(key = "formants", visible = { pitchOn.value }) {
            SettingSwitchRow(
                icon = SingIcons.vocalsCheckmark,
                title = stringResource(id = R.string.setting_preserve_vocal_formants_title),
                descriptionContent = {
                    val desc = stringResource(id = R.string.setting_preserve_vocal_formants_desc)
                    val warning = stringResource(id = R.string.setting_preserve_vocal_formants_kara_warning)
                    Text(
                        text = buildAnnotatedString {
                            append(desc)
                            if (!canPreserveSide) {
                                append("\n")
                                withStyle(
                                    SpanStyle(
                                        fontWeight = FontWeight.Medium
                                    )
                                ) {
                                    append(warning)
                                }
                            }
                        },
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                },
                checked = preserveVocalFormants,
                onCheckedChange = onPreserveVocalFormantsChange
            )
        }
    }

    AnimatedVisibility(
        visible = pitchOn.value,
        enter = expandVertically(animationSpec = tween(durationMillis = 220)) +
            fadeIn(animationSpec = tween(durationMillis = 180)),
        exit = shrinkVertically(animationSpec = tween(durationMillis = 180)) +
            fadeOut(animationSpec = tween(durationMillis = 120))
    ) {
        GroupedSection(
            title = stringResource(id = R.string.title_advanced),
            key = "advanced"
        ) {
            item(key = "latin_notation") {
                SettingSwitchRow(
                    icon = SingIcons.clefBook,
                    title = stringResource(id = R.string.setting_use_latin_notation_title),
                    description = stringResource(id = R.string.desc_use_latin_notation),
                    checked = useLatinNotation,
                    onCheckedChange = onUseLatinNotationChange
                )
            }
            item(key = "single_row") {
                SettingSwitchRow(
                    icon = SingIcons.grid2x2Slash,
                    title = stringResource(id = R.string.setting_pitch_single_row_title),
                    description = stringResource(id = R.string.desc_pitch_single_row),
                    checked = pitchSingleRowMode,
                    onCheckedChange = onPitchSingleRowModeChange
                )
            }
        }
    }
}
