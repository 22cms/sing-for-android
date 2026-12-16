package org.francasio.sing.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.DashboardCustomize
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.francasio.sing.R
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.Accent2_900
import org.francasio.sing.ui.theme.LocalIsMaterialYou
import org.francasio.sing.ui.theme.Primary
import org.francasio.sing.ui.theme.SurfaceDark
import org.francasio.sing.ui.theme.SurfaceContainerHigh
import org.francasio.sing.ui.theme.TextPrimary
import org.francasio.sing.ui.theme.TextSecondary
import org.francasio.sing.util.XposedStatus
import org.francasio.sing.update.UpdateInfo

private data class WhatsNewFeature(val icon: Any, val title: Int, val description: Int)

private val releaseFeatures = listOf<WhatsNewFeature>(
    WhatsNewFeature(
        Icons.Outlined.DashboardCustomize,
        R.string.whats_new_title_1,
        R.string.whats_new_desc_1
    ),
    WhatsNewFeature(
        R.drawable.ic_tuningfork_excited,
        R.string.whats_new_title_2,
        R.string.whats_new_desc_2
    ),
    WhatsNewFeature(
        R.drawable.ic_ai_models,
        R.string.whats_new_title_3,
        R.string.whats_new_desc_3
    ),
    WhatsNewFeature(
        R.drawable.ic_cpu_sparkle,
        R.string.whats_new_title_4,
        R.string.whats_new_desc_4
    ),
    WhatsNewFeature(
        R.drawable.ic_translate_add_badge,
        R.string.whats_new_title_5,
        R.string.whats_new_desc_5
    ),
    WhatsNewFeature(
        R.drawable.ic_lyrics_plus_badge,
        R.string.whats_new_title_6,
        R.string.whats_new_desc_6
    )
)

sealed interface ReleaseSheetMode {
    data object WhatsNew : ReleaseSheetMode
    data class UpdateAvailable(val update: UpdateInfo) : ReleaseSheetMode
}

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
@Composable
fun ReleaseHighlightsSheet(
    mode: ReleaseSheetMode,
    onDismiss: () -> Unit,
    onPrimaryAction: () -> Unit,
    onSecondaryAction: () -> Unit = onDismiss,
    updateHeadingRes: Int = R.string.update_available_heading,
    whatsNewVersion: String? = null
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val appVersion = remember(context, whatsNewVersion) {
        whatsNewVersion ?: XposedStatus.getAppVersion(context)
    }
    val buttonTextColor = androidx.compose.material3.MaterialTheme.colorScheme.onPrimary
    var isConfirming by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val update = (mode as? ReleaseSheetMode.UpdateAvailable)?.update
    val scrollState = rememberScrollState()
    val showTopFade by remember {
        derivedStateOf { scrollState.value > 0 }
    }
    val showBottomFade by remember {
        derivedStateOf {
            scrollState.maxValue != Int.MAX_VALUE && scrollState.value < scrollState.maxValue
        }
    }

    fun hideThen(action: () -> Unit) {
        if (isConfirming) return
        isConfirming = true
        coroutineScope.launch {
            sheetState.hide()
            action()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isConfirming) onDismiss() },
        sheetState = sheetState,
        sheetGesturesEnabled = false,
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .pointerInput(Unit) {
                        var dragged = 0f
                        detectVerticalDragGestures(
                            onDragStart = { dragged = 0f },
                            onDragEnd = {
                                if (dragged > 24.dp.toPx()) {
                                    coroutineScope.launch {
                                        sheetState.hide()
                                        if (!isConfirming) onDismiss()
                                    }
                                }
                            },
                            onVerticalDrag = { change, dragAmount ->
                                change.consume()
                                dragged += dragAmount
                            }
                        )
                    },
                contentAlignment = Alignment.Center
            ) {
                BottomSheetDefaults.DragHandle()
            }
        },
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        containerColor = SurfaceDark
    ) {
        Column(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.88f)) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (update == null) {
                        stringResource(R.string.whats_new_heading)
                    } else {
                        stringResource(updateHeadingRes)
                    },
                    color = TextPrimary,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 36.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (update == null) {
                        stringResource(R.string.whats_new_version, appVersion)
                    } else {
                        stringResource(
                            R.string.update_available_version,
                            update.currentVersion,
                            update.availableVersion
                        )
                    },
                    color = TextSecondary,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
            }

            Spacer(modifier = Modifier.height(20.dp))
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    if (update != null) {
                        Text(
                            text = update.releaseNotes,
                            color = TextSecondary,
                            fontSize = 15.sp,
                            lineHeight = 22.sp
                        )
                    } else {
                        val hasMajorChanges = releaseFeatures.isNotEmpty()
                        if (hasMajorChanges) {
                            releaseFeatures.forEach { feature -> FeatureRow(feature) }
                            HorizontalDivider(color = TextSecondary.copy(alpha = 0.12f))
                        }

                        val isPermaExpanded = !hasMajorChanges
                        var isManuallyExpanded by remember { mutableStateOf(false) }
                        val isExpanded = isPermaExpanded || isManuallyExpanded
                        val arrowRotation by animateFloatAsState(
                            targetValue = if (isExpanded) 180f else 0f,
                            label = "minor_changes_arrow"
                        )

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .animateContentSize()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .then(
                                        if (!isPermaExpanded) {
                                            Modifier.clickable { isManuallyExpanded = !isManuallyExpanded }
                                        } else {
                                            Modifier
                                        }
                                    )
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = stringResource(R.string.whats_new_minor_changes),
                                    color = Primary,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (!isPermaExpanded) {
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowDown,
                                        contentDescription = null,
                                        tint = Primary,
                                        modifier = Modifier
                                            .size(24.dp)
                                            .rotate(arrowRotation)
                                    )
                                }
                            }

                            if (isExpanded) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = stringResource(R.string.minor_changes),
                                    color = TextSecondary,
                                    fontSize = 14.sp,
                                    lineHeight = 21.sp
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }
                if (showTopFade) {
                    ScrollEdgeFade(
                        modifier = Modifier.align(Alignment.TopCenter),
                        fromTop = true
                    )
                }
                if (showBottomFade) {
                    ScrollEdgeFade(
                        modifier = Modifier.align(Alignment.BottomCenter),
                        fromTop = false
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
            HorizontalDivider(color = TextSecondary.copy(alpha = 0.15f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { hideThen(onPrimaryAction) },
                    modifier = Modifier.fillMaxWidth().height(48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Primary)
                ) {
                    Text(
                        text = stringResource(
                            if (update == null) R.string.whats_new_close
                            else R.string.update_available_downloads
                        ),
                        color = buttonTextColor,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (update != null) {
                    Button(
                        onClick = { hideThen(onSecondaryAction) },
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = SurfaceContainerHigh)
                    ) {
                        Text(
                            text = stringResource(R.string.update_available_later),
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScrollEdgeFade(modifier: Modifier = Modifier, fromTop: Boolean) {
    val edgeColor = SurfaceDark
    val fadeColor = edgeColor.copy(alpha = 0f)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(32.dp)
            .background(
                Brush.verticalGradient(
                    colors = if (fromTop) {
                        listOf(edgeColor, fadeColor)
                    } else {
                        listOf(fadeColor, edgeColor)
                    }
                )
            )
    )
}

@Composable
private fun FeatureRow(feature: WhatsNewFeature) {
    Row(verticalAlignment = Alignment.Top) {
        when (val icon = feature.icon) {
            is ImageVector -> Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Primary,
                modifier = Modifier.size(36.dp)
            )
            is Int -> Icon(
                painter = SingIcons.painter(icon),
                contentDescription = null,
                tint = Primary,
                modifier = Modifier.size(36.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(feature.title),
                color = TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = stringResource(feature.description),
                color = TextSecondary,
                fontSize = 14.sp,
                lineHeight = 20.sp
            )
        }
    }
}
