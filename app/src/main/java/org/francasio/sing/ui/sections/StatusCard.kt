package org.francasio.sing.ui.sections

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.ui.components.GroupedSection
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
            Column(
                modifier = Modifier
                    .fillMaxWidth()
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
                            .background(
                                if (isModuleVersionMismatch) {
                                   if (isMaterialYou) DefaultYellowError else DefaultYellowError.copy(alpha = 0.2f)
                                } else if (isModuleLoaded) {
                                    if (isMaterialYou) {
                                        if (isDarkTheme) Primary else MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        TextPrimary.copy(alpha = 0.15f)
                                    }
                                } else {
                                    TextSecondary.copy(alpha = 0.15f)
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = if (isModuleVersionMismatch) painterResource(id = R.drawable.ic_warning_sign)
                            else if (isModuleLoaded) painterResource(id = R.drawable.ic_checkmark_circle) else painterResource(id = R.drawable.ic_xmark_circle),
                            contentDescription = null,
                            tint = if (isModuleVersionMismatch) {
                                if (isMaterialYou) androidx.compose.ui.graphics.Color(0xFF3E2723) else DefaultYellowError
                            } else if (isModuleLoaded) {
                                if (isMaterialYou) {
                                    if (isDarkTheme) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    TextPrimary
                                }
                            } else {
                                TextSecondary
                            },
                            modifier = Modifier.size(26.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(14.dp))

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(id = if (isModuleVersionMismatch) R.string.module_version_mismatch
                            else if (isModuleLoaded) R.string.status_loaded else R.string.status_not_loaded),
                            color = TextPrimary,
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
                                color = TextSecondary,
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onNavigateToModelSelection(true) }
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
                        painter = painterResource(id = R.drawable.ic_neural_network),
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
