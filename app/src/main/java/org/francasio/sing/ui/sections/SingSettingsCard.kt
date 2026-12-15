package org.francasio.sing.ui.sections

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.francasio.sing.R
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.SettingSwitchRow
import org.francasio.sing.ui.icons.SingIcons

/**
 * Sing settings: backing vocal handling, slider behavior and the advanced
 * "every song" switch, each in its own card.
 */
@Composable
fun SingSettingsCard(
    preserveSide: Boolean,
    twoWaySlider: Boolean,
    allowZeroFloor: Boolean,
    smoothVocalRamp: Boolean,
    forceSongEligibility: Boolean,
    onPreserveSideChange: (Boolean) -> Unit,
    onTwoWaySliderChange: (Boolean) -> Unit,
    onAllowZeroFloorChange: (Boolean) -> Unit,
    onSmoothVocalRampChange: (Boolean) -> Unit,
    onForceSongEligibilityChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    canPreserveSide: Boolean = true
) {
    GroupedSection(
        title = stringResource(id = R.string.title_backing_vocals),
        key = "backing_vocals",
        modifier = modifier
    ) {
        item(key = "preserve_side") {
            SettingSwitchRow(
                icon = SingIcons.preserveSides,
                title = stringResource(id = R.string.setting_preserve_side_title),
                description = if (canPreserveSide) {
                    stringResource(id = R.string.desc_preserve_side)
                } else {
                    stringResource(id = R.string.desc_preserve_side_disabled)
                },
                checked = preserveSide && canPreserveSide,
                onCheckedChange = onPreserveSideChange,
                enabled = canPreserveSide
            )
        }
    }

    GroupedSection(
        title = stringResource(id = R.string.title_slider_behavior),
        key = "slider_behavior"
    ) {
        item(key = "two_way") {
            SettingSwitchRow(
                icon = SingIcons.instrumental,
                title = stringResource(id = R.string.setting_two_way_slider_title),
                description = stringResource(id = R.string.desc_two_way_slider),
                checked = twoWaySlider,
                onCheckedChange = onTwoWaySliderChange
            )
        }
        item(key = "smooth_ramp") {
            SettingSwitchRow(
                icon = SingIcons.smoothingSliderHandle,
                title = stringResource(id = R.string.setting_smooth_vocal_ramp_title),
                description = stringResource(id = R.string.setting_smooth_vocal_ramp_desc),
                checked = smoothVocalRamp,
                onCheckedChange = onSmoothVocalRampChange
            )
        }
        item(key = "zero_floor") {
            SettingSwitchRow(
                icon = SingIcons.sliderUnlocked,
                title = stringResource(id = R.string.setting_full_vocal_mute_title),
                description = stringResource(id = R.string.setting_full_vocal_mute_desc),
                checked = allowZeroFloor,
                onCheckedChange = onAllowZeroFloorChange
            )
        }
    }

    GroupedSection(
        title = stringResource(id = R.string.title_advanced),
        key = "advanced"
    ) {
        item(key = "force_song") {
            SettingSwitchRow(
                icon = SingIcons.quarternotes,
                title = stringResource(id = R.string.setting_force_song_eligibility_title),
                description = stringResource(id = R.string.desc_force_song_eligibility),
                checked = forceSongEligibility,
                onCheckedChange = onForceSongEligibilityChange
            )
        }
    }
}
