package org.francasio.sing.ui.sections

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.francasio.sing.R
import org.francasio.sing.lyrics.LyricsTranslator
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.SettingActionRow
import org.francasio.sing.ui.components.SettingSwitchRow
import org.francasio.sing.ui.icons.SingIcons

/**
 * Lyrics enhancements, split in three cards: "Interface" holds the look of the
 * lyrics page, "Translation" holds the translate button and its providers,
 * "Lyrics Sources" holds the third-party lookup settings.
 */
@Composable
fun LyricsSettingsCard(
    blurUnfocusedLyrics: Boolean,
    centerGroupLyrics: Boolean,
    englishTranslationFallback: Boolean,
    thirdPartyLyrics: Boolean,
    spicyLyricsKey: String,
    lyricsTranslation: Boolean,
    geminiTranslation: Boolean,
    geminiApiKey: String,
    geminiModel: String,
    onBlurUnfocusedLyricsChange: (Boolean) -> Unit,
    onCenterGroupLyricsChange: (Boolean) -> Unit,
    onEnglishTranslationFallbackChange: (Boolean) -> Unit,
    onThirdPartyLyricsChange: (Boolean) -> Unit,
    onSpicyLyricsKeyChange: (String) -> Unit,
    onLyricsTranslationChange: (Boolean) -> Unit,
    onGeminiTranslationChange: (Boolean) -> Unit,
    onGeminiApiKeyChange: (String) -> Unit,
    onGeminiModelChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var showKeyDialog by remember { mutableStateOf(false) }
    var showGeminiKeyDialog by remember { mutableStateOf(false) }
    var showModelDialog by remember { mutableStateOf(false) }

    // Local copies so the dependent rows grow in at once, without waiting for
    // the settings screen to reload the saved value.
    //
    // Keep them as State objects, not plain variables. The row gates below read
    // these objects from inside GroupedSection. A plain Boolean would be copied
    // once into the gate lambda, and would never change again.
    val translationOn = remember { mutableStateOf(lyricsTranslation) }
    val thirdPartyOn = remember { mutableStateOf(thirdPartyLyrics) }
    val geminiOn = remember { mutableStateOf(geminiTranslation) }
    LaunchedEffect(lyricsTranslation) { translationOn.value = lyricsTranslation }
    LaunchedEffect(thirdPartyLyrics) { thirdPartyOn.value = thirdPartyLyrics }
    LaunchedEffect(geminiTranslation) { geminiOn.value = geminiTranslation }

    GroupedSection(
        title = stringResource(id = R.string.settings_group_interface),
        key = "lyrics_interface",
        modifier = modifier
    ) {
        item(key = "blur") {
            SettingSwitchRow(
                icon = SingIcons.lyricsBlur,
                title = stringResource(id = R.string.setting_blur_unfocused_lyrics_title),
                description = stringResource(id = R.string.desc_blur_unfocused_lyrics),
                checked = blurUnfocusedLyrics,
                onCheckedChange = onBlurUnfocusedLyricsChange
            )
        }
        item(key = "center") {
            SettingSwitchRow(
                icon = SingIcons.textAlignCenter,
                title = stringResource(id = R.string.setting_center_group_lyrics_title),
                description = stringResource(id = R.string.desc_center_group_lyrics),
                checked = centerGroupLyrics,
                onCheckedChange = onCenterGroupLyricsChange
            )
        }
    }

    GroupedSection(
        title = stringResource(id = R.string.settings_group_translation),
        key = "lyrics_translation"
    ) {
        item(key = "translation") {
            SettingSwitchRow(
                icon = SingIcons.translateWarning,
                title = stringResource(id = R.string.setting_english_translation_fallback_title),
                description = stringResource(id = R.string.desc_english_translation_fallback),
                checked = englishTranslationFallback,
                onCheckedChange = onEnglishTranslationFallbackChange
            )
        }
        item(key = "translation_enable") {
            SettingSwitchRow(
                icon = SingIcons.translateAddBadge,
                title = stringResource(id = R.string.setting_lyrics_translation_title),
                description = stringResource(id = R.string.desc_lyrics_translation),
                checked = translationOn.value,
                onCheckedChange = {
                    translationOn.value = it
                    onLyricsTranslationChange(it)
                }
            )
        }
        // The provider settings do nothing while the translate button is off.
        item(key = "gemini_translation", visible = { translationOn.value }) {
            SettingSwitchRow(
                icon = SingIcons.geminiSparkle,
                title = stringResource(id = R.string.setting_gemini_translation_title),
                description = stringResource(id = R.string.desc_gemini_translation),
                checked = geminiOn.value,
                onCheckedChange = {
                    geminiOn.value = it
                    onGeminiTranslationChange(it)
                }
            )
        }
        // The key and the model only matter while Gemini is the provider.
        item(key = "gemini_key", visible = { translationOn.value && geminiOn.value }) {
            SettingActionRow(
                icon = SingIcons.geminiApiKey,
                title = stringResource(id = R.string.setting_gemini_key_title),
                description = if (geminiApiKey.isBlank()) {
                    stringResource(id = R.string.desc_gemini_key_unset)
                } else {
                    stringResource(id = R.string.desc_gemini_key_set)
                },
                onClick = { showGeminiKeyDialog = true }
            )
        }
        item(key = "gemini_model", visible = { translationOn.value && geminiOn.value }) {
            SettingActionRow(
                icon = SingIcons.aiModels,
                title = stringResource(id = R.string.setting_gemini_model_title),
                description = geminiModel,
                onClick = { showModelDialog = true }
            )
        }
    }

    GroupedSection(
        title = stringResource(id = R.string.settings_group_lyrics_sources),
        key = "lyrics_sources"
    ) {
        item(key = "third_party") {
            SettingSwitchRow(
                icon = SingIcons.lyricsPlusBadge,
                title = stringResource(id = R.string.setting_third_party_lyrics_title),
                description = stringResource(id = R.string.desc_third_party_lyrics),
                checked = thirdPartyOn.value,
                onCheckedChange = {
                    thirdPartyOn.value = it
                    onThirdPartyLyricsChange(it)
                }
            )
        }
        // The key is only used by the community source, so it hides with it.
        item(key = "spicy_key", visible = { thirdPartyOn.value }) {
            SettingActionRow(
                icon = SingIcons.spicyLyricsApiKey,
                title = stringResource(id = R.string.setting_spicy_key_title),
                description = if (spicyLyricsKey.isBlank()) {
                    stringResource(id = R.string.desc_spicy_key_unset)
                } else {
                    stringResource(id = R.string.desc_spicy_key_set)
                },
                onClick = { showKeyDialog = true }
            )
        }
    }

    if (showKeyDialog) {
        var draft by remember { mutableStateOf(spicyLyricsKey) }
        AlertDialog(
            onDismissRequest = { showKeyDialog = false },
            title = { Text(text = stringResource(id = R.string.setting_spicy_key_title)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text(text = stringResource(id = R.string.setting_spicy_key_field)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onSpicyLyricsKeyChange(draft.trim())
                        showKeyDialog = false
                    }
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_save),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showKeyDialog = false }) {
                    Text(
                        text = stringResource(id = R.string.btn_cancel),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }

    if (showGeminiKeyDialog) {
        var draft by remember { mutableStateOf(geminiApiKey) }
        AlertDialog(
            onDismissRequest = { showGeminiKeyDialog = false },
            title = { Text(text = stringResource(id = R.string.setting_gemini_key_title)) },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text(text = stringResource(id = R.string.setting_gemini_key_field)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onGeminiApiKeyChange(draft.trim())
                        showGeminiKeyDialog = false
                    }
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_save),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showGeminiKeyDialog = false }) {
                    Text(
                        text = stringResource(id = R.string.btn_cancel),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }

    if (showModelDialog) {
        var draft by remember { mutableStateOf(geminiModel) }
        AlertDialog(
            onDismissRequest = { showModelDialog = false },
            title = { Text(text = stringResource(id = R.string.setting_gemini_model_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    for (model in LyricsTranslator.MODELS) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { draft = model }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = model == draft,
                                onClick = { draft = model }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = model, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(id = R.string.desc_gemini_model),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onGeminiModelChange(draft)
                        showModelDialog = false
                    }
                ) {
                    Text(
                        text = stringResource(id = R.string.btn_save),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showModelDialog = false }) {
                    Text(
                        text = stringResource(id = R.string.btn_cancel),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        )
    }
}
