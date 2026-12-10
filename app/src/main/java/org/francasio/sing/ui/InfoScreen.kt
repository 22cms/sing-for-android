package org.francasio.sing.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.heightIn
import org.francasio.sing.ui.components.PageSurface

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.ui.components.CollapsingTopBarDefaults
import org.francasio.sing.ui.components.CollapsingTopBarContentSpacer
import org.francasio.sing.ui.components.rememberCollapsingTopBarLayout
import org.francasio.sing.ui.components.ExpressiveCollapsingTopBar
import org.francasio.sing.ui.components.GroupedCardItem
import org.francasio.sing.ui.components.NavigationIcon
import org.francasio.sing.ui.components.SectionHeader
import org.francasio.sing.ui.components.SettingActionRow
import org.francasio.sing.ui.components.SettingSwitchRow
import org.francasio.sing.ui.components.rememberCollapsingProgress
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.theme.Accent1_100
import org.francasio.sing.ui.theme.Accent1_700
import org.francasio.sing.ui.theme.BackgroundDark
import org.francasio.sing.ui.theme.CardDark
import org.francasio.sing.ui.theme.DividerDark
import org.francasio.sing.ui.theme.LocalIsDarkTheme
import org.francasio.sing.ui.theme.LocalIsMaterialYou
import org.francasio.sing.ui.theme.Neutral1_800
import org.francasio.sing.ui.theme.Primary
import org.francasio.sing.ui.theme.SurfaceContainerHigh
import org.francasio.sing.ui.theme.TextPrimary
import org.francasio.sing.ui.theme.TextSecondary
import org.francasio.sing.util.DeviceHelper

private data class ThirdPartyProject(
    val name: String,
    val authors: String,
    val description: String
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun InfoScreen(
    materialYou: Boolean,
    onToggleMaterialYou: (Boolean) -> Unit,
    onVersionClick: () -> Unit,
    onOpenFlags: () -> Unit = {},
    showBack: Boolean = true,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()
    val headerLayout = rememberCollapsingTopBarLayout(stringResource(R.string.title_info))
    val progress = rememberCollapsingProgress(
        scrollState = scrollState,
        collapseRange = headerLayout.collapseRange
    )

    val appVersion = DeviceHelper.getAppVersion(context)

    val isMaterialYou = LocalIsMaterialYou.current
    val isDarkTheme = LocalIsDarkTheme.current

    val thirdPartyProjects = buildList {
        add(
            ThirdPartyProject(
                name = "ONNX Runtime & QNN Execution Provider",
                authors = "Microsoft Corporation & Qualcomm Technologies",
                description = "Neural network inference with Qualcomm Hexagon HTP NPU hardware acceleration and multithreaded CPU fallback."
            )
        )
        add(
            ThirdPartyProject(
                name = "Alibaba MNN",
                authors = "Alibaba Group",
                description = "Lightweight deep learning engine for cross-platform GPU, NNAPI, and multi-core CPU execution."
            )
        )
        add(
            ThirdPartyProject(
                name = "Rubber Band",
                authors = "Breakfast Quay",
                description = "Time-stretching and pitch-shifting library used by the vocal pitch shift control."
            )
        )
        add(
            ThirdPartyProject(
                name = "SF Symbols",
                authors = "Apple Inc.",
                description = "Iconography and glyph styling inspired by Apple system design language."
            )
        )
        add(
            ThirdPartyProject(
                name = "MDX-Net & Ultimate Vocal Remover",
                authors = "KimberleyJSN & UVR Development Team",
                description = "Vocal and instrumental stem separation model weights."
            )
        )
        add(
            ThirdPartyProject(
                name = "KISS FFT",
                authors = "Mark Borgerding (mborgerding)",
                description = "Fast Fourier Transform (FFT) library that tries to Keep It Simple, Stupid"
            )
        )
        add(
            ThirdPartyProject(
                name = "SpeexDSP",
                authors = "Xiph.Org Foundation",
                description = "DSP library derived from the Speex codec"
            )
        )
        add(
            ThirdPartyProject(
                name = "XSigner-Compose",
                authors = "Grimmthejow",
                description = "Jetpack Compose application for signing Android APKs. The floating Navigation Bar is based on this project"
            )
        )
    }

    PageSurface {
        // Scrollable content
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .heightIn(min = LocalConfiguration.current.screenHeightDp.dp + headerLayout.collapseRange * 2)
                .padding(bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
            ) {
                CollapsingTopBarContentSpacer(headerLayout)

            // 1. App Identity
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = if (isMaterialYou) {
                        Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(
                                if (isDarkTheme) Neutral1_800
                                else androidx.compose.material3.MaterialTheme.colorScheme.primaryContainer
                            )
                    } else {
                        Modifier
                            .size(72.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.verticalGradient(
                                    colors = if (isDarkTheme) {
                                        listOf(Color(0xFFF2F2F7), Color(0xFFDCDCE2))
                                    } else {
                                        listOf(Color(0xFF222123), Color(0xFF101011))
                                    }
                                )
                            )
                    },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = SingIcons.sing,
                        contentDescription = null,
                        tint = if (isMaterialYou) {
                            if (isDarkTheme) Accent1_100
                            else androidx.compose.material3.MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            if (isDarkTheme) Color(0xFF1C1C1E) else Color.White
                        },
                        modifier = Modifier.size(52.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = stringResource(id = R.string.app_name),
                    color = TextPrimary,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold
                )

                Spacer(modifier = Modifier.height(4.dp))

                Text(
                    text = stringResource(id = R.string.info_app_subtitle),
                    color = TextSecondary,
                    fontSize = 12.5.sp,
                    lineHeight = 16.sp
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(if (isDarkTheme) SurfaceContainerHigh else CardDark)
                        .combinedClickable(
                            onClick = onVersionClick,
                            onLongClick = onOpenFlags
                        )
                        .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = appVersion,
                        color = TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.width(3.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = TextSecondary,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 2. Theming Section
            SectionHeader(
                title = stringResource(id = R.string.info_theming_title),
                modifier = Modifier.padding(bottom = 8.dp)
            )

            GroupedCardItem(index = 0, total = 1) {
                SettingSwitchRow(
                    icon = SingIcons.palette,
                    title = stringResource(id = R.string.info_material_you_title),
                    description = stringResource(id = R.string.info_material_you_desc),
                    checked = materialYou,
                    onCheckedChange = onToggleMaterialYou
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 3. Source Code / GitHub
            GroupedCardItem(index = 0, total = 1) {
                SettingActionRow(
                    icon = SingIcons.code,
                    title = stringResource(id = R.string.info_github_title),
                    description = stringResource(id = R.string.info_github_desc),
                    trailingIcon = rememberVectorPainter(Icons.AutoMirrored.Filled.ExitToApp),
                    onClick = {
                        try {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/22cms/sing-for-android"))
                            context.startActivity(intent)
                        } catch (_: Throwable) {}
                    }
                )
            }

            Spacer(modifier = Modifier.height(20.dp))

            // 4. Third-Party Projects Card
            SectionHeader(
                title = stringResource(id = R.string.info_third_party_title),
                modifier = Modifier.padding(bottom = 8.dp)
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = CardDark),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    thirdPartyProjects.forEachIndexed { index, project ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 14.dp)
                        ) {
                            Text(
                                text = project.name,
                                color = TextPrimary,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = project.authors,
                                color = Primary,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = project.description,
                                color = TextSecondary,
                                fontSize = 12.sp,
                                lineHeight = 16.sp
                            )
                        }
                        if (index < thirdPartyProjects.lastIndex) {
                            HorizontalDivider(
                                color = DividerDark.copy(alpha = 0.5f),
                                modifier = Modifier.padding(horizontal = 16.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            Spacer(modifier = Modifier.navigationBarsPadding())
        }
    }

        // Top Bar
        ExpressiveCollapsingTopBar(
            progress = progress,
            title = stringResource(id = R.string.title_info),
            maxContentWidth = CollapsingTopBarDefaults.DefaultMaxContentWidth,
            navigationIcon = if (showBack) {
                NavigationIcon.Back(onBack = onBack)
            } else {
                NavigationIcon.None
            }
        )
    }
}
