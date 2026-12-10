package org.francasio.sing.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.fastForEachIndexed
import androidx.compose.ui.util.fastMap
import org.francasio.sing.R
import org.francasio.sing.ui.AppTab
import org.francasio.sing.ui.icons.SingIcons
import kotlin.math.roundToInt

private data class TabSpec(
    val tab: AppTab,
    val selectedIcon: Painter,
    val unselectedIcon: Painter,
    val labelRes: Int
)

@Composable
private fun tabSpecs(): List<TabSpec> = listOf(
    TabSpec(
        AppTab.HOME,
        rememberVectorPainter(Icons.Filled.Home),
        rememberVectorPainter(Icons.Outlined.Home),
        R.string.tab_home
    ),
    TabSpec(
        AppTab.MODELS,
        SingIcons.neuralNetworkFill,
        SingIcons.neuralNetwork,
        R.string.tab_models
    ),
    TabSpec(
        AppTab.SETTINGS,
        rememberVectorPainter(Icons.Filled.Settings),
        rememberVectorPainter(Icons.Outlined.Settings),
        R.string.tab_settings
    ),
    TabSpec(
        AppTab.INFO,
        rememberVectorPainter(Icons.Filled.Info),
        rememberVectorPainter(Icons.Outlined.Info),
        R.string.tab_info
    )
)

private val BarHeight = 48.dp
private val TabSize = 48.dp
private val TabSpacing = 6.dp
private val EdgePadding = 8.dp

/**
 * Floating bottom navigation bar, ported from the bottom bar of xsigner-compose.
 *
 * The bar is a rounded surface with elevation that does not touch the screen
 * edges. It sits in the middle of the width. The selected destination is a pill
 * that holds the icon and its label. The other destinations are circles with
 * only an icon. The label width is animated by a layout pass, so it slides out
 * without jumping, and the icon pops when its destination gets selected.
 */
@Composable
fun BottomTabBar(
    selectedTab: AppTab,
    onTabSelected: (AppTab) -> Unit,
    modifier: Modifier = Modifier
) {
    val tabs = tabSpecs()
    val selectedIndex = tabs.indexOfFirst { it.tab == selectedTab }.coerceAtLeast(0)

    Row(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(horizontal = 12.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shadowElevation = 6.dp
        ) {
            TabsLayout(
                tabs = tabs,
                selectedIndex = selectedIndex,
                onTabSelected = onTabSelected
            )
        }
    }
}

@Composable
private fun TabsLayout(
    tabs: List<TabSpec>,
    selectedIndex: Int,
    onTabSelected: (AppTab) -> Unit
) {
    Layout(
        content = {
            tabs.forEachIndexed { index, spec ->
                TabItem(
                    spec = spec,
                    selected = index == selectedIndex,
                    onClick = { onTabSelected(spec.tab) }
                )
            }
        },
        modifier = Modifier
            .wrapContentSize(align = Alignment.Center)
            .padding(vertical = 8.dp)
            .selectableGroup()
    ) { measurables, constraints ->
        val edgePaddingPx = EdgePadding.roundToPx()
        val minTabWidthPx = TabSize.roundToPx()
        val barHeightPx = BarHeight.roundToPx()
        val spacingPx = TabSpacing.roundToPx()

        val tabConstraints = constraints.copy(
            minWidth = minTabWidthPx,
            minHeight = barHeightPx,
            maxHeight = barHeightPx
        )

        val placeables = measurables.fastMap { it.measure(tabConstraints) }
        var x = edgePaddingPx
        val positions = mutableListOf<Int>()

        placeables.fastForEachIndexed { index, placeable ->
            if (index > 0) x += spacingPx
            positions.add(x)
            x += maxOf(minTabWidthPx, placeable.width)
        }

        layout(x + edgePaddingPx, barHeightPx) {
            placeables.fastForEachIndexed { index, placeable ->
                placeable.placeRelative(x = positions[index], y = 0)
            }
        }
    }
}

@Composable
private fun TabItem(
    spec: TabSpec,
    selected: Boolean,
    onClick: () -> Unit
) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.92f else 1f,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "tabPressScale"
    )

    // The pill flattens a bit while it is pressed, like a Material button.
    val targetCornerRadius = when {
        selected && isPressed -> 12.dp
        selected -> BarHeight / 2
        isPressed -> 14.dp
        else -> TabSize / 2
    }
    val cornerRadius by animateDpAsState(
        targetValue = targetCornerRadius,
        animationSpec = spring(dampingRatio = 0.65f, stiffness = Spring.StiffnessMedium),
        label = "tabShapeMorph"
    )
    val shape = RoundedCornerShape(cornerRadius)

    val containerColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        animationSpec = spring(0.65f, Spring.StiffnessMedium),
        label = "tabContainerColor"
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        animationSpec = spring(0.65f, Spring.StiffnessMedium),
        label = "tabContentColor"
    )

    val expansion by animateFloatAsState(
        targetValue = if (selected) 1f else 0f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow),
        label = "tabExpansion"
    )
    val horizontalPadding by animateDpAsState(
        targetValue = if (selected) 16.dp else 12.dp,
        animationSpec = spring(0.65f, Spring.StiffnessMediumLow),
        label = "tabPadding"
    )

    // The icon of the selected destination grows for a moment.
    val iconPop = remember { Animatable(1f) }
    LaunchedEffect(selected) {
        if (selected) {
            iconPop.snapTo(1f)
            iconPop.animateTo(1.2f, tween(durationMillis = 100, easing = FastOutSlowInEasing))
            iconPop.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = Spring.StiffnessMedium))
        } else {
            iconPop.animateTo(1f, tween(durationMillis = 100))
        }
    }

    val label = stringResource(id = spec.labelRes)

    Row(
        modifier = Modifier
            .height(BarHeight)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(shape)
            .background(color = containerColor, shape = shape)
            .selectable(
                selected = selected,
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = contentColor),
                role = Role.Tab,
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.VirtualKey)
                    onClick()
                }
            )
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Icon(
            painter = if (selected) spec.selectedIcon else spec.unselectedIcon,
            contentDescription = if (selected) null else label,
            tint = contentColor,
            modifier = Modifier
                .size(22.dp)
                .graphicsLayer {
                    scaleX = iconPop.value
                    scaleY = iconPop.value
                }
        )

        val boundedExpansion = expansion.coerceAtLeast(0f)
        if (boundedExpansion > 0.005f) {
            val slidePx = with(density) { 12.dp.toPx() }
            Layout(
                content = {
                    Text(
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .graphicsLayer {
                                val p = expansion.coerceIn(0f, 1f)
                                alpha = p
                                translationX = (1f - p) * slidePx
                                scaleX = 0.92f + 0.08f * p
                                scaleY = 0.92f + 0.08f * p
                                transformOrigin = TransformOrigin(0f, 0.5f)
                            }
                            .semantics { contentDescription = label },
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Clip
                    )
                }
            ) { measurables, constraints ->
                val placeable = measurables.first().measure(constraints)
                val currentWidth = (placeable.width * boundedExpansion).roundToInt().coerceAtLeast(0)
                layout(currentWidth, placeable.height) {
                    placeable.placeRelative(x = 0, y = 0)
                }
            }
        }
    }
}
