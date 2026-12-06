package org.francasio.sing.ui.sections

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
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
import org.francasio.sing.ui.theme.TextSecondary

@Composable
fun PitchShiftingSettingsCard(
    enablePitchShifting: Boolean,
    preserveVocalFormants: Boolean,
    pitchShiftEcoMode: Boolean,
    useLatinNotation: Boolean,
    onEnablePitchShiftingChange: (Boolean) -> Unit,
    onPreserveVocalFormantsChange: (Boolean) -> Unit,
    onPitchShiftEcoModeChange: (Boolean) -> Unit,
    onUseLatinNotationChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    canPreserveSide: Boolean = true
) {
    GroupedSection(
        title = stringResource(id = R.string.title_pitch_shifting),
        modifier = modifier
    ) {
        item {
            SettingSwitchRow(
                icon = painterResource(id = R.drawable.ic_tuningfork),
                title = stringResource(id = R.string.setting_enable_pitch_shifting_title),
                description = stringResource(id = R.string.desc_enable_pitch_shifting),
                checked = enablePitchShifting,
                onCheckedChange = onEnablePitchShiftingChange
            )
        }
        item {
            SettingSwitchRow(
                icon = painterResource(id = R.drawable.ic_vocals_checkmark),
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
        item {
            SettingSwitchRow(
                icon = painterResource(id = R.drawable.ic_leaf),
                title = stringResource(id = R.string.setting_pitch_shift_eco_title),
                description = stringResource(id = R.string.setting_pitch_shift_eco_desc),
                checked = pitchShiftEcoMode,
                onCheckedChange = onPitchShiftEcoModeChange
            )
        }
        item {
            SettingSwitchRow(
                icon = painterResource(id = R.drawable.ic_clef_book),
                title = stringResource(id = R.string.setting_use_latin_notation_title),
                description = stringResource(id = R.string.desc_use_latin_notation),
                checked = useLatinNotation,
                onCheckedChange = onUseLatinNotationChange
            )
        }
    }
}
