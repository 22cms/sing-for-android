package org.francasio.sing.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.francasio.sing.R
import org.francasio.sing.lyrics.LyricsSource
import org.francasio.sing.lyrics.LyricsSourceStore
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.components.groupedItemShape
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.CardDark
import org.francasio.sing.ui.theme.Primary
import org.francasio.sing.ui.theme.SurfaceContainerHigh
import org.francasio.sing.ui.theme.SurfaceDark
import org.francasio.sing.ui.theme.TextPrimary
import org.francasio.sing.ui.theme.TextSecondary

/**
 * "Lyrics source" card, drawn in the same style as the Sing for Android update card.
 *
 * A tapped row fetches before the sheet closes. When a provider has no lyrics for the track,
 * its row stays in place, greyed out, with the caption "Lyrics unavailable". A provider that
 * only had Apple's own sync says "Fell back to Apple" instead. The refresh button in the
 * corner forgets the saved lyrics of this track and fetches them again. The translate button,
 * left of it, translates the words on screen into the device language and saves them with the
 * track; it becomes an undo button while the lyrics carry that translation.
 *
 * The rows sit in cards, like the settings list: a check mark marks the source in use, and
 * its card is one step lighter so the row reads clearly in the dark theme. The sheet opens
 * half tall, grows when it is dragged up and closes when it is dragged down. While expanded
 * the rows fill the whole sheet, and the back gesture closes the sheet in one step.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsSourceSheet(
    selected: LyricsSource,
    failures: Map<LyricsSource, LyricsSourceStore.Failure>,
    translated: Boolean,
    canTranslate: Boolean,
    onTranslate: ((Boolean) -> Unit) -> Unit,
    onSelect: (LyricsSource, (LyricsSourceStore.Failure?) -> Unit) -> Unit,
    onRefresh: ((Boolean) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val scope = rememberCoroutineScope()

    var current by remember { mutableStateOf(selected) }
    var failed by remember { mutableStateOf(failures) }
    var loading by remember { mutableStateOf<LyricsSource?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var isTranslated by remember { mutableStateOf(translated) }
    var translating by remember { mutableStateOf(false) }

    fun hideThen(action: () -> Unit) {
        if (closing) return
        closing = true
        scope.launch {
            sheetState.hide()
            action()
        }
    }

    val sources = remember { LyricsSource.entries }
    // Spicy Lyrics needs a key, which the user adds in Settings.
    val context = LocalContext.current
    val hasSpicyKey = remember(context) { SingSettings.getSpicyLyricsKey(context).isNotBlank() }

    ModalBottomSheet(
        onDismissRequest = { if (!closing) onDismiss() },
        sheetState = sheetState,
        sheetGesturesEnabled = true,
        // Back is handled below, so one gesture closes the card even when it is expanded.
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false),
        dragHandle = { BottomSheetDefaults.DragHandle() },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = SurfaceDark
    ) {
        BackHandler(enabled = !closing) { hideThen(onDismiss) }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()
        ) {
            SheetHeader(
                refreshing = refreshing,
                translating = translating,
                translated = isTranslated,
                canTranslate = canTranslate,
                enabled = loading == null,
                onTranslate = {
                    if (loading != null || refreshing || translating) return@SheetHeader
                    translating = true
                    onTranslate { nowTranslated ->
                        translating = false
                        isTranslated = nowTranslated
                    }
                },
                onRefresh = {
                    if (loading != null || refreshing || translating) return@SheetHeader
                    refreshing = true
                    onRefresh { success ->
                        refreshing = false
                        if (success) hideThen(onDismiss)
                    }
                }
            )

            Spacer(modifier = Modifier.height(8.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    // The inset sits inside the scroll area, so the rows fill the sheet to
                    // its bottom edge and only the last row stops above the navigation bar.
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                sources.forEachIndexed { index, source ->
                    SourceRow(
                        index = index,
                        total = sources.size,
                        source = source,
                        description = if (source == LyricsSource.SPICY_LYRICS && !hasSpicyKey) {
                            stringResource(R.string.lyrics_source_desc_spicy_key_needed)
                        } else {
                            stringResource(source.description)
                        },
                        isCurrent = source == current,
                        failure = failed[source],
                        isLoading = loading == source,
                        onClick = {
                            if (loading != null || refreshing || translating) return@SourceRow
                            if (source == current) {
                                hideThen(onDismiss)
                                return@SourceRow
                            }
                            loading = source
                            onSelect(source) { failure ->
                                loading = null
                                if (failure == null) {
                                    current = source
                                    hideThen(onDismiss)
                                } else if (failure != LyricsSourceStore.Failure.KEY_NEEDED) {
                                    failed = failed + (source to failure)
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SheetHeader(
    refreshing: Boolean,
    translating: Boolean,
    translated: Boolean,
    canTranslate: Boolean,
    enabled: Boolean,
    onTranslate: () -> Unit,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 24.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.lyrics_source_title),
            color = TextPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 28.sp,
            modifier = Modifier.weight(1f)
        )
        // Sits left of the refresh button, and turns into undo once a translation is saved.
        if (canTranslate) {
            if (translating) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = Primary
                )
                Spacer(modifier = Modifier.width(12.dp))
            } else {
                IconButton(onClick = onTranslate, enabled = enabled && !refreshing) {
                    Icon(
                        painter = if (translated) {
                            SingIcons.translateUndo
                        } else {
                            SingIcons.translateAddBadge
                        },
                        contentDescription = stringResource(
                            if (translated) {
                                R.string.lyrics_source_undo_translation
                            } else {
                                R.string.lyrics_source_translate
                            }
                        ),
                        tint = if (translated) Primary else TextSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
        if (refreshing) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = Primary
            )
            Spacer(modifier = Modifier.width(12.dp))
        } else {
            IconButton(onClick = onRefresh, enabled = enabled) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = stringResource(R.string.lyrics_source_refresh),
                    tint = TextSecondary,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

/** One source in a card, with a check mark and a centred leading slot. */
@Composable
private fun SourceRow(
    index: Int,
    total: Int,
    source: LyricsSource,
    description: String,
    isCurrent: Boolean,
    failure: LyricsSourceStore.Failure?,
    isLoading: Boolean,
    onClick: () -> Unit
) {
    val isUnavailable = failure != null && failure != LyricsSourceStore.Failure.KEY_NEEDED
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = groupedItemShape(index, total),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrent) SurfaceContainerHigh else CardDark
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(groupedItemShape(index, total))
                .clickable(enabled = !isUnavailable && !isLoading, onClick = onClick)
                .padding(
                    PaddingValues(
                        start = 18.dp,
                        top = 14.dp,
                        end = 18.dp,
                        bottom = 14.dp
                    )
                ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    strokeWidth = 2.dp,
                    color = Primary
                )
            } else if (isCurrent) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = Primary,
                    modifier = Modifier.size(20.dp)
                )
            } else {
                // Same room as the check, so every label starts at the same place.
                Spacer(modifier = Modifier.size(20.dp))
            }

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = source.label,
                    color = if (isUnavailable) TextSecondary else TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = when (failure) {
                        LyricsSourceStore.Failure.APPLE_FALLBACK ->
                            stringResource(R.string.lyrics_source_apple_fallback)
                        LyricsSourceStore.Failure.KEY_NEEDED ->
                            stringResource(R.string.lyrics_source_desc_spicy_key_needed)
                        LyricsSourceStore.Failure.NOT_FOUND ->
                            stringResource(R.string.lyrics_source_unavailable)
                        null -> description
                    },
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }
    }
}
