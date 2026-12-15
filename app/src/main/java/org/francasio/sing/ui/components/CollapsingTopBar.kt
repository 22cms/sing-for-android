package org.francasio.sing.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.theme.*

sealed interface NavigationIcon {
    data class Morphing(val icon: Painter, val onBack: () -> Unit) : NavigationIcon
    data class Back(val onBack: () -> Unit) : NavigationIcon
    data class Fading(val icon: Painter) : NavigationIcon
    data object None : NavigationIcon
}

object CollapsingTopBarDefaults {
    val PinnedTopBarHeight: Dp = 64.dp
    val ExpandedTitleTop: Dp = 120.dp
    val ContentGap: Dp = 24.dp
    val DefaultMaxContentWidth: Dp = 680.dp
}

data class CollapsingTopBarLayout(
    val titleWidth: Dp,
    val titleHeight: Dp,
    val subtitleHeight: Dp
) {
    val subtitleTop: Dp get() = CollapsingTopBarDefaults.ExpandedTitleTop + titleHeight + 4.dp
    val contentTop: Dp get() = CollapsingTopBarDefaults.ExpandedTitleTop + titleHeight +
        (if (subtitleHeight > 0.dp) 4.dp + subtitleHeight else 0.dp) + CollapsingTopBarDefaults.ContentGap
    val collapseRange: Dp get() = contentTop - CollapsingTopBarDefaults.PinnedTopBarHeight - CollapsingTopBarDefaults.ContentGap
}

/** Measure the same text bounds used by the header, including wrapping and font scaling. */
@Composable
fun rememberCollapsingTopBarLayout(
    title: String,
    subtitle: String? = null,
    maxContentWidth: Dp? = CollapsingTopBarDefaults.DefaultMaxContentWidth
): CollapsingTopBarLayout {
    val density = LocalDensity.current
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val width = (maxContentWidth?.let { minOf(it, screenWidth) } ?: screenWidth) - 48.dp
    val measurer = rememberTextMeasurer()
    val baseStyle = androidx.compose.material3.LocalTextStyle.current
    val constraints = Constraints(maxWidth = with(density) { width.roundToPx() }.coerceAtLeast(1))
    val titleSize = measurer.measure(
        AnnotatedString(title),
        style = baseStyle.merge(TextStyle(fontSize = 36.sp, lineHeight = 44.sp, fontWeight = FontWeight.SemiBold)),
        constraints = constraints
    ).size
    val subtitleSize = subtitle?.let {
        measurer.measure(
            AnnotatedString(it),
            style = baseStyle.merge(TextStyle(fontSize = 13.5.sp, lineHeight = 20.sp)),
            constraints = constraints
        ).size
    }
    return with(density) {
        CollapsingTopBarLayout(titleWidth = width, titleHeight = titleSize.height.toDp(), subtitleHeight = subtitleSize?.height?.toDp() ?: 0.dp)
    }
}

@Composable
fun CollapsingTopBarContentSpacer(layout: CollapsingTopBarLayout) {
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    androidx.compose.foundation.layout.Spacer(Modifier.height(statusBarTop + layout.contentTop))
}

@Composable
fun rememberCollapsingProgress(
    scrollState: ScrollState,
    collapseRange: Dp
): Float {
    val density = LocalDensity.current
    val collapseRangePx = with(density) { collapseRange.toPx() }

    // Material's `scroll|exitUntilCollapsed|snap` behavior settles a partially
    // collapsed app bar to one of its two resting positions after a gesture.
    LaunchedEffect(scrollState, collapseRangePx) {
        var wasScrolling = false
        snapshotFlow { scrollState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { isScrolling ->
                if (wasScrolling && !isScrolling) {
                    val value = scrollState.value
                    // The real range is the smaller of the collapse distance and
                    // the space the page can actually scroll.
                    val rangeInt = minOf(collapseRangePx, scrollState.maxValue.toFloat()).toInt()
                    if (rangeInt > 0 && value in 1 until rangeInt) {
                        val target = if (value >= rangeInt / 2f) rangeInt else 0
                        scrollState.animateScrollTo(target)
                    }
                }
                wasScrolling = isScrolling
            }
    }

    // When the page cannot scroll the full collapse distance, the end of the
    // scroll counts as fully collapsed. A short page can then always hide the
    // title bar, whatever its height.
    val maxScrollPx = scrollState.maxValue.toFloat()
    val effectiveRangePx = minOf(collapseRangePx, maxScrollPx)
    return if (effectiveRangePx > 0f) {
        (scrollState.value.toFloat() / effectiveRangePx).coerceIn(0f, 1f)
    } else 0f
}

@Composable
fun BoxScope.ExpressiveCollapsingTopBar(
    progress: Float,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    navigationIcon: NavigationIcon = NavigationIcon.None,
    pinnedTopBarHeight: Dp = CollapsingTopBarDefaults.PinnedTopBarHeight,
    maxContentWidth: Dp? = CollapsingTopBarDefaults.DefaultMaxContentWidth,
    onSubtitleLongClick: (() -> Unit)? = null,
    trailingAction: (@Composable BoxScope.() -> Unit)? = null
) {
    val context = LocalContext.current
    val layout = rememberCollapsingTopBarLayout(title, subtitle, maxContentWidth)
    val configuration = LocalConfiguration.current
    val screenWidth = configuration.screenWidthDp.dp
    val contentMargin = if (maxContentWidth != null && screenWidth > maxContentWidth) {
        (screenWidth - maxContentWidth) / 2
    } else {
        0.dp
    }
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val totalPinnedHeight = pinnedTopBarHeight + statusBarTop

    val hasBackButton = navigationIcon is NavigationIcon.Morphing || navigationIcon is NavigationIcon.Back
    val hasBackButtonAndIcon = navigationIcon is NavigationIcon.Morphing

    var isTipDisabled by remember { mutableStateOf(SingSettings.backTipLearned) }
    var animationPlayed by remember { mutableStateOf(false) }
    var animationCancelled by remember { mutableStateOf(false) }
    val animProgress = remember { Animatable(0f) }

    val collapsedThresholdReached by rememberUpdatedState(progress > 0.4f)

    LaunchedEffect(hasBackButtonAndIcon, isTipDisabled) {
        if (!hasBackButtonAndIcon || isTipDisabled || collapsedThresholdReached) {
            animationCancelled = true
            return@LaunchedEffect
        }

        val job = launch {
            try {
                // Wait 500ms from the page being loaded before starting the animation
                delay(500)

                // Forward: icon spins 180° to the right and fades out;
                // back arrow symbol (sitting at -180°) fades in and spins 180° to the right (to 0°)
                animProgress.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing)
                )
                // Stay on screen for 500ms
                delay(500)
                // The animation reverses
                animProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing)
                )
                animationPlayed = true
            } finally {
                if (!animationPlayed) {
                    withContext(NonCancellable) {
                        animProgress.snapTo(0f)
                    }
                }
            }
        }

        // The animation cancels itself if the user scrolls enough for the arrow icon to automatically appear by itself (> 0.4f)
        snapshotFlow { collapsedThresholdReached }
            .filter { it }
            .take(1)
            .collect {
                animationCancelled = true
                job.cancel()
            }
    }

    // CollapsingToolbarLayout's scale mode tracks scroll progress linearly.
    val titleProgress = progress

    val startFontSize = 36f
    val endFontSize = 22f
    val titleScale = 1f - (1f - endFontSize / startFontSize) * titleProgress

    val titleStartX = contentMargin + 24.dp
    val titleEndX = if (hasBackButton) 72.dp else 24.dp
    val currentTitleX = titleStartX + (titleEndX - titleStartX) * titleProgress

    val titleStartY = statusBarTop + CollapsingTopBarDefaults.ExpandedTitleTop
    val titleEndY = statusBarTop + (pinnedTopBarHeight - 28.dp) / 2
    val currentTitleY = titleStartY - (titleStartY - titleEndY) * titleProgress

    val iconAlpha = (1f - progress * 2.2f).coerceIn(0f, 1f)
    val iconScale = 1f - progress * 0.35f
    val subtitleAlpha = (1f - progress * 2.4f).coerceIn(0f, 1f)

    // 1. Pinned Top Bar Background (fades in as user scrolls)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(totalPinnedHeight)
            .background(SurfaceDark.copy(alpha = progress))
    )

    // 2. Navigation Icon
    when (navigationIcon) {
        is NavigationIcon.Morphing -> {
            val interactionSource = remember { MutableInteractionSource() }
            val isHovered by interactionSource.collectIsHoveredAsState()
            val isPressed by interactionSource.collectIsPressedAsState()
            val isInteracting = isHovered || isPressed
            var hasInteracted by remember { mutableStateOf(false) }

            LaunchedEffect(isInteracting) {
                if (collapsedThresholdReached) return@LaunchedEffect
                if (isInteracting) {
                    hasInteracted = true
                    animationPlayed = true
                    animProgress.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing)
                    )
                } else if (hasInteracted) {
                    animProgress.animateTo(
                        targetValue = 0f,
                        animationSpec = tween(durationMillis = 350, easing = FastOutSlowInEasing)
                    )
                }
            }

            val circleSize = 52.dp - (12.dp * progress)
            val circleStartX = contentMargin + 20.dp
            val circleEndX = 16.dp
            val circleX = circleStartX + (circleEndX - circleStartX) * progress
            val circleStartY = titleStartY - 52.dp - 12.dp
            val circleEndY = statusBarTop + (pinnedTopBarHeight - 40.dp) / 2
            val circleY = circleStartY + (circleEndY - circleStartY) * progress

            val t = animProgress.value
            val effectiveT = maxOf(t, progress).coerceIn(0f, 1f)
            val arrowScale = circleSize / 40.dp
            val morphIconRotation = effectiveT * 180f
            val morphIconAlpha = (1f - effectiveT).coerceIn(0f, 1f)

            val morphArrowRotation = -180f + (effectiveT * 180f)
            val morphArrowAlpha = effectiveT

            val circleBg = if (LocalIsDarkTheme.current) SurfaceContainerHigh else CardDark

            Box(
                modifier = Modifier
                    .offset(x = circleX, y = circleY)
                    .size(circleSize)
                    .clip(CircleShape)
                    .background(circleBg)
                    .hoverable(interactionSource = interactionSource)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = androidx.compose.material3.ripple()
                    ) {
                        SingSettings.setBackTipLearned(context, true)
                        isTipDisabled = true
                        navigationIcon.onBack()
                    },
                contentAlignment = Alignment.Center
            ) {
                if (morphIconAlpha > 0.001f) {
                    Icon(
                        painter = navigationIcon.icon,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier
                            .size(32.dp)
                            .graphicsLayer {
                                alpha = morphIconAlpha
                                rotationZ = morphIconRotation
                            }
                    )
                }
                if (morphArrowAlpha > 0.001f) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = TextPrimary.copy(alpha = 0.78f),
                        modifier = Modifier
                            .size(24.dp)
                            .graphicsLayer {
                                alpha = morphArrowAlpha
                                rotationZ = morphArrowRotation
                                scaleX = arrowScale
                                scaleY = arrowScale
                            }
                    )
                }
            }
        }
        is NavigationIcon.Back -> {
            // A plain back glyph doesn't need the larger branded-icon circle.
            val circleSize = 40.dp
            val circleX = 16.dp
            val circleY = statusBarTop + (pinnedTopBarHeight - 40.dp) / 2
            val circleBg = if (LocalIsDarkTheme.current) SurfaceContainerHigh else CardDark

            Box(
                modifier = Modifier
                    .offset(x = circleX, y = circleY)
                    .size(circleSize)
                    .clip(CircleShape)
                    .background(circleBg)
                    .clickable(onClick = navigationIcon.onBack),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = TextPrimary.copy(alpha = 0.78f),
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        is NavigationIcon.Fading -> {
            // Launcher mode icon fading on scroll (MainScreen launcher mode style)
            if (iconAlpha > 0f) {
                val circleBg = if (LocalIsDarkTheme.current) SurfaceContainerHigh else CardDark
                Box(
                    modifier = Modifier
                        .offset(x = titleStartX, y = titleStartY - 52.dp - 12.dp)
                        .size(52.dp)
                        .graphicsLayer {
                            alpha = iconAlpha
                            scaleX = iconScale
                            scaleY = iconScale
                        }
                        .clip(CircleShape)
                        .background(circleBg),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = navigationIcon.icon,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
        }
        NavigationIcon.None -> {}
    }

    // 3. Subtitle (fades out on scroll)
    if (subtitle != null && subtitleAlpha > 0f) {
        val longClickMod = if (onSubtitleLongClick != null) {
            Modifier.pointerInput(onSubtitleLongClick) {
                detectTapGestures(onLongPress = { onSubtitleLongClick() })
            }
        } else Modifier

        Text(
            text = subtitle,
            color = TextSecondary.copy(alpha = subtitleAlpha),
            fontSize = 13.5.sp,
            lineHeight = 20.sp,
            modifier = Modifier
                .offset(x = titleStartX, y = statusBarTop + layout.subtitleTop)
                .width(layout.titleWidth)
                .then(longClickMod)
                .graphicsLayer {
                    alpha = subtitleAlpha
                }
        )
    }

    // 4. Keep both text layouts stable while scaling. Reflowing the same Text
    // during scroll would make words jump between lines instead of fading.
    val collapsedEndInset = if (trailingAction != null) 64.dp else 24.dp
    val collapsedTitleWidth = (screenWidth - titleEndX - collapsedEndInset).coerceAtLeast(1.dp)
    val collapsedScale = endFontSize / startFontSize
    val titleMeasurer = rememberTextMeasurer()
    val titleStyle = androidx.compose.material3.LocalTextStyle.current.merge(
        TextStyle(fontSize = startFontSize.sp, lineHeight = 44.sp, fontWeight = FontWeight.SemiBold)
    )
    val density = LocalDensity.current
    val expandedText = titleMeasurer.measure(
        AnnotatedString(title),
        style = titleStyle,
        constraints = Constraints(maxWidth = with(density) { layout.titleWidth.roundToPx() }.coerceAtLeast(1))
    )
    // Measure at the expanded font size, compensating for its final scale, so
    // the two layers share a baseline and their common prefix stays aligned.
    val collapsedText = titleMeasurer.measure(
        AnnotatedString(title),
        style = titleStyle,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        constraints = Constraints(
            maxWidth = with(density) { (collapsedTitleWidth / collapsedScale).roundToPx() }.coerceAtLeast(1)
        )
    )
    val visibleTitleWidth = layout.titleWidth + (collapsedTitleWidth - layout.titleWidth) * titleProgress
    val titleColor = TextPrimary
    Canvas(
        modifier = Modifier
            .offset(x = currentTitleX, y = currentTitleY)
            .size(visibleTitleWidth, layout.titleHeight * titleScale)
            // One full, untruncated accessibility label for both visual layers.
            .semantics { text = AnnotatedString(title) }
    ) {
        clipRect {
            scale(titleScale, pivot = Offset.Zero) {
                drawText(expandedText, color = titleColor, alpha = 1f - titleProgress)
                drawText(collapsedText, color = titleColor, alpha = titleProgress)
            }
        }
    }

    // 5. Trailing Action Slot (pinned like a Material toolbar menu item)
    trailingAction?.invoke(this)
}

@Composable
fun BoxScope.TopBarActionButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    pinnedTopBarHeight: Dp = CollapsingTopBarDefaults.PinnedTopBarHeight
) {
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val currentRightOffset = -12.dp
    // Keep the action in the pinned toolbar, like a standard Material toolbar
    // action, instead of animating it down from the expanded header.
    val currentY = statusBarTop + (pinnedTopBarHeight - 48.dp) / 2

    Box(
        modifier = modifier
            .align(Alignment.TopEnd)
            .offset(
                x = currentRightOffset,
                y = currentY
            )
            .size(48.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = TextPrimary,
            modifier = Modifier.size(26.dp)
        )
    }
}
