package org.francasio.sing.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.*

// Row metrics. The sizes follow the M3 Expressive list item tokens, the padding
// is the previous in-app padding so the rows keep their roomier look.
private val SettingRowContentPadding =
    PaddingValues(start = 18.dp, top = 15.dp, end = 18.dp, bottom = 15.dp)
private val SettingRowLeadingSpace = 18.dp   // match content padding for the custom rows
private val SettingRowTopSpace = 15.dp
private val SettingRowBetweenSpace = 12.dp   // space between icon and text
private val SettingRowIconSize = 26.dp

// M3 list items switch from centering their content to top-aligning it once the
// inner height reaches the expressive breakpoint (60.dp). On those taller rows
// the leading icon ends up hugging the top edge, so nudge it down a little to
// sit with the headline text instead of the ceiling.
private val SettingRowTallThreshold = SettingRowTopSpace * 2 + 60.dp
private val SettingRowTallIconTopPadding = 2.dp

/**
 * Rows sit inside a [GroupedCardItem], which already draws the rounded container.
 * Square row shapes keep the card corners visible as they are, and the card clips
 * the ripple, so nothing draws a second rounded corner over it.
 */
@Composable
private fun flatListItemShapes() =
    ListItemDefaults.shapes(
        shape = RectangleShape,
        selectedShape = RectangleShape,
        pressedShape = RectangleShape,
        focusedShape = RectangleShape,
        hoveredShape = RectangleShape,
        draggedShape = RectangleShape
    )

@Composable
private fun transparentListItemColors(): ListItemColors =
    // Use the colors(...) factory rather than the deprecated copy(): the old
    // copy drops the disabled supporting/overline colors, which leaves the
    // description dark on greyed-out rows.
    ListItemDefaults.colors(containerColor = Color.Transparent)

/**
 * The leading icon of a list item. On rows tall enough for M3 to top-align the
 * content, a small top inset keeps the icon from sitting flush against the
 * ceiling, aligning it with the headline instead.
 */
@Composable
private fun SettingRowLeadingIcon(
    icon: Painter,
    tallRow: Boolean
) {
    Icon(
        painter = icon,
        contentDescription = null,
        modifier = Modifier
            .padding(top = if (tallRow) SettingRowTallIconTopPadding else 0.dp)
            .size(SettingRowIconSize)
    )
}

@Composable
fun AppSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
        thumbContent = if (checked) {
            {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(SwitchDefaults.IconSize)
                )
            }
        } else {
            null
        },
        colors = SwitchDefaults.colors(
            checkedIconColor = MaterialTheme.colorScheme.primary
        )
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingSwitchRow(
    icon: Painter,
    title: String,
    description: String = "",
    descriptionContent: (@Composable () -> Unit)? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    var tallRow by remember { mutableStateOf(false) }
    val tallThresholdPx = with(LocalDensity.current) { SettingRowTallThreshold.roundToPx() }
    ListItem(
        // The row is the toggle target, so the switch itself stays a visual only.
        modifier = modifier
            .onSizeChanged { tallRow = it.height >= tallThresholdPx }
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            ),
        enabled = enabled,
        leadingContent = {
            SettingRowLeadingIcon(icon = icon, tallRow = tallRow)
        },
        trailingContent = {
            AppSwitch(
                checked = checked,
                onCheckedChange = null,
                enabled = enabled
            )
        },
        supportingContent = when {
            descriptionContent != null -> descriptionContent
            description.isNotEmpty() -> {
                {
                    Text(
                        text = description,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }
            }
            else -> null
        },
        shapes = flatListItemShapes(),
        colors = transparentListItemColors(),
        contentPadding = SettingRowContentPadding,
        content = {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    )
}

@Composable
fun SettingSwitchRow(
    icon: ImageVector,
    title: String,
    description: String = "",
    descriptionContent: (@Composable () -> Unit)? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    SettingSwitchRow(
        icon = rememberVectorPainter(icon),
        title = title,
        description = description,
        descriptionContent = descriptionContent,
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingActionRow(
    icon: Painter,
    title: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingIcon: Painter? = null
) {
    var tallRow by remember { mutableStateOf(false) }
    val tallThresholdPx = with(LocalDensity.current) { SettingRowTallThreshold.roundToPx() }
    ListItem(
        onClick = onClick,
        modifier = modifier.onSizeChanged { tallRow = it.height >= tallThresholdPx },
        leadingContent = {
            SettingRowLeadingIcon(icon = icon, tallRow = tallRow)
        },
        trailingContent = if (trailingIcon != null) {
            {
                Icon(
                    painter = trailingIcon,
                    contentDescription = null,
                    modifier = Modifier.size(SettingRowIconSize)
                )
            }
        } else {
            null
        },
        supportingContent = if (description.isNotEmpty()) {
            {
                Text(
                    text = description,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        } else {
            null
        },
        shapes = flatListItemShapes(),
        colors = transparentListItemColors(),
        contentPadding = SettingRowContentPadding,
        content = {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    )
}

@Composable
fun SettingActionRow(
    icon: ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    trailingIcon: ImageVector? = null
) {
    SettingActionRow(
        icon = rememberVectorPainter(icon),
        title = title,
        description = description,
        onClick = onClick,
        modifier = modifier,
        trailingIcon = trailingIcon?.let { rememberVectorPainter(it) }
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingHardwareTargetRow(
    hardwareTarget: String,
    isOnnx: Boolean = false,
    onHardwareTargetChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val targets = remember(isOnnx) {
        if (isOnnx) {
            listOf(
                SingSettings.TARGET_NPU,
                SingSettings.TARGET_GPU,
                SingSettings.TARGET_CPU
            )
        } else {
            listOf(
                SingSettings.TARGET_NPU,
                SingSettings.TARGET_GPU,
                SingSettings.TARGET_NNAPI,
                SingSettings.TARGET_CPU
            )
        }
    }
    val effectiveTarget = if (hardwareTarget in targets) hardwareTarget else SingSettings.TARGET_NPU
    val checkedTextColor = MaterialTheme.colorScheme.onPrimary

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = SettingRowLeadingSpace,
                end = SettingRowLeadingSpace,
                top = SettingRowTopSpace,
                bottom = SettingRowTopSpace
            )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = SingIcons.cpuSparkle,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(SettingRowIconSize)
            )

            Spacer(modifier = Modifier.width(SettingRowBetweenSpace))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(id = R.string.setting_hardware_target_title),
                    color = TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = when (effectiveTarget) {
                        SingSettings.TARGET_NPU -> stringResource(id = R.string.hardware_target_npu_desc)
                        SingSettings.TARGET_GPU -> stringResource(id = R.string.hardware_target_gpu_desc)
                        SingSettings.TARGET_NNAPI -> stringResource(id = R.string.hardware_target_nnapi_desc)
                        SingSettings.TARGET_CPU -> stringResource(id = R.string.hardware_target_cpu_desc)
                        else -> stringResource(id = R.string.setting_hardware_target_desc)
                    },
                    color = TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)
        ) {
            targets.forEachIndexed { index, target ->
                androidx.compose.runtime.key(target) {
                    val isSelected = (effectiveTarget == target)
                    ToggleButton(
                        checked = isSelected,
                        onCheckedChange = { onHardwareTargetChange(target) },
                        modifier = Modifier.weight(1f),
                        shapes = when (index) {
                            0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                            targets.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                            else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                        },
                        colors = ToggleButtonDefaults.colors(
                            containerColor = SurfaceContainerHigh,
                            contentColor = TextSecondary,
                            checkedContainerColor = Primary,
                            checkedContentColor = checkedTextColor
                        )
                    ) {
                        Text(
                            text = target,
                            fontSize = 12.sp,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (isSelected) checkedTextColor else TextSecondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SettingSliderRow(
    icon: Painter,
    title: String,
    value: Int,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Int) -> Unit,
    description: String,
    modifier: Modifier = Modifier,
    badgeText: String = stringResource(id = R.string.setting_thread_count_badge_format, value)
) {
    val isMaterialYou = LocalIsMaterialYou.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(
                start = SettingRowLeadingSpace,
                end = SettingRowLeadingSpace,
                top = SettingRowTopSpace,
                bottom = SettingRowTopSpace
            )
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painter = icon,
                contentDescription = null,
                tint = TextSecondary,
                modifier = Modifier.size(SettingRowIconSize)
            )

            Spacer(modifier = Modifier.width(SettingRowBetweenSpace))

            Text(
                text = title,
                color = TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )

            Text(
                text = badgeText,
                color = if (isMaterialYou) Primary else TextSecondary,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.End
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Slider(
            value = value.toFloat(),
            onValueChange = { onValueChange(kotlin.math.round(it).toInt()) },
            valueRange = valueRange,
            steps = (valueRange.endInclusive - valueRange.start - 1).toInt(),
            colors = SliderDefaults.colors(
                thumbColor = Primary,
                activeTrackColor = Primary,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Text(
            text = description,
            color = TextSecondary,
            fontSize = 12.sp,
            lineHeight = 16.sp
        )
    }
}
