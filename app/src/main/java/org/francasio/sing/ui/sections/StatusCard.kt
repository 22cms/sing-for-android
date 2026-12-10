package org.francasio.sing.ui.sections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.ui.components.GroupedSection
import org.francasio.sing.ui.components.expressiveRowShape
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.*
import org.francasio.sing.util.ModelLoader

@Composable
fun StatusCard(
    isModuleLoaded: Boolean,
    isModuleVersionMismatch: Boolean = false,
    appVersion: String = "",
    moduleVersion: String = "",
    xposedManagerInfo: String,
    selectedModelId: String,
    currentModel: ModelLoader.ModelInfo?,
    threadCount: Int,
    onNavigateToModelSelection: (scrollToSelected: Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val isMaterialYou = LocalIsMaterialYou.current
    val isDarkTheme = LocalIsDarkTheme.current

    GroupedSection(title = null, modifier = modifier) {
        item {
            // The module state is the main message of the home page, so the row
            // takes the accent color, like the primary action of a page. A
            // version mismatch tints the whole row yellow instead of blue.
            val isLoaded = isModuleLoaded && !isModuleVersionMismatch
            val isMismatch = isModuleVersionMismatch

            val rowContainer = when {
                isMismatch -> if (isMaterialYou) {
                    DefaultYellowError.copy(alpha = if (isDarkTheme) 0.22f else 0.38f)
                } else {
                    Color.Transparent
                }
                isLoaded -> if (isMaterialYou) {
                    if (isDarkTheme) {
                        MaterialTheme.colorScheme.onPrimary.darken(0.5f)
                    } else {
                        MaterialTheme.colorScheme.onPrimary.lighten(0.3f)
                    }
                } else {
                    Color.Transparent
                }
                else -> Color.Transparent
            }
            val rowTitleColor = when {
                isMismatch -> if (isDarkTheme) DefaultYellowError else Color(0xFF8A5A00)
                isLoaded -> if (isMaterialYou) {
                    readableOn(rowContainer, MaterialTheme.colorScheme.onPrimaryContainer)
                } else TextPrimary
                else -> TextPrimary
            }
            val rowSubtitleColor = when {
                isLoaded && isMaterialYou -> {
                    readableOn(rowContainer, MaterialTheme.colorScheme.onSecondaryContainer)
                }
                else -> TextSecondary
            }
            // The badge and its glyph never share a color, so the icon stays visible.
            val badgeContainer = when {
                isMismatch -> DefaultYellowError
                isLoaded -> if (isMaterialYou) MaterialTheme.colorScheme.primaryContainer else Primary
                else -> TextSecondary.copy(alpha = 0.15f)
            }
            val badgeIconColor = when {
                isMismatch -> Color(0xFF3E2723)
                isLoaded -> if (isMaterialYou) MaterialTheme.colorScheme.onPrimaryContainer else Color.White
                else -> TextSecondary
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(rowContainer)
                    .padding(horizontal = 18.dp, vertical = 16.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(badgeContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = if (isModuleVersionMismatch) SingIcons.warningSign
                            else if (isModuleLoaded) SingIcons.checkmarkCircle else SingIcons.xmarkCircle,
                            contentDescription = null,
                            tint = badgeIconColor,
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(id = if (isModuleVersionMismatch) R.string.module_version_mismatch
                            else if (isModuleLoaded) R.string.status_loaded else R.string.status_not_loaded),
                            color = rowTitleColor,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (isModuleLoaded) {
                            Text(
                                text = if (isModuleVersionMismatch) {
                                    stringResource(id = R.string.module_version_label, appVersion, moduleVersion)
                                } else {
                                    xposedManagerInfo.ifEmpty { "Active Service" }
                                },
                                color = rowSubtitleColor,
                                fontSize = 12.5.sp
                            )
                        }
                    }
                }

                if (isModuleVersionMismatch) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(id = R.string.tip_version_mismatch),
                        color = TextSecondary,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                } else if (!isModuleLoaded) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(id = R.string.tip_not_loaded),
                        color = TextSecondary,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp
                    )
                }
            }
        }
        item {
            val modelSummary = when {
                selectedModelId.isEmpty() -> stringResource(id = R.string.status_no_model_selected)
                currentModel != null -> "${currentModel.modelDisplayName}\n${currentModel.displayName}"
                else -> selectedModelId
            }

            val interactionSource = remember { MutableInteractionSource() }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .expressiveRowShape(interactionSource)
                    .clickable(
                        interactionSource = interactionSource,
                        indication = ripple()
                    ) { onNavigateToModelSelection(true) }
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(SurfaceContainerHigh),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = SingIcons.neuralNetwork,
                        contentDescription = null,
                        tint = TextPrimary,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(id = R.string.label_neural_model),
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = modelSummary,
                        color = TextSecondary,
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = TextSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/** Darkens a color, like the accent card of xsigner-compose does. */
private fun androidx.compose.ui.graphics.Color.darken(factor: Float): androidx.compose.ui.graphics.Color =
    copy(red = red * (1f - factor), green = green * (1f - factor), blue = blue * (1f - factor))

/** Lightens a color, like the accent card of xsigner-compose does. */
private fun androidx.compose.ui.graphics.Color.lighten(factor: Float): androidx.compose.ui.graphics.Color =
    copy(
        red = red + ((1f - red) * factor),
        green = green + ((1f - green) * factor),
        blue = blue + ((1f - blue) * factor)
    )

/**
 * Keeps [preferred] when it has enough contrast against [background], otherwise
 * falls back to plain white/black so the text stays readable on hand-tinted
 * containers that do not belong to a Material "container/on-container" pair.
 */
private fun readableOn(background: Color, preferred: Color): Color {
    val backgroundLuminance = background.luminance()
    val preferredLuminance = preferred.luminance()
    val contrast =
        (maxOf(backgroundLuminance, preferredLuminance) + 0.05f) /
            (minOf(backgroundLuminance, preferredLuminance) + 0.05f)
    if (contrast >= 3f) return preferred
    return if (backgroundLuminance > 0.5f) Color(0xFF1C1C1E) else Color.White
}
