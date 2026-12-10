package org.francasio.sing.ui.sections

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.francasio.sing.R
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.SettingSwitchRow
import org.francasio.sing.ui.icons.SingIcons

@Composable
fun LyricsSettingsCard(
    blurUnfocusedLyrics: Boolean,
    centerGroupLyrics: Boolean,
    englishTranslationFallback: Boolean,
    onBlurUnfocusedLyricsChange: (Boolean) -> Unit,
    onCenterGroupLyricsChange: (Boolean) -> Unit,
    onEnglishTranslationFallbackChange: (Boolean) -> Unit,
    showHeader: Boolean = true,
    modifier: Modifier = Modifier
) {
    GroupedSection(
        title = if (showHeader) stringResource(id = R.string.title_lyrics) else null,
        modifier = modifier
    ) {
        item {
            SettingSwitchRow(
                icon = SingIcons.lyricsBlur,
                title = stringResource(id = R.string.setting_blur_unfocused_lyrics_title),
                description = stringResource(id = R.string.desc_blur_unfocused_lyrics),
                checked = blurUnfocusedLyrics,
                onCheckedChange = onBlurUnfocusedLyricsChange
            )
        }
        item {
            SettingSwitchRow(
                icon = SingIcons.textAlignCenter,
                title = stringResource(id = R.string.setting_center_group_lyrics_title),
                description = stringResource(id = R.string.desc_center_group_lyrics),
                checked = centerGroupLyrics,
                onCheckedChange = onCenterGroupLyricsChange
            )
        }
        item {
            SettingSwitchRow(
                icon = SingIcons.translateWarning,
                title = stringResource(id = R.string.setting_english_translation_fallback_title),
                description = stringResource(id = R.string.desc_english_translation_fallback),
                checked = englishTranslationFallback,
                onCheckedChange = onEnglishTranslationFallbackChange
            )
        }
    }
}
