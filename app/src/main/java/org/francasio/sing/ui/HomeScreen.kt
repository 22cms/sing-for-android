package org.francasio.sing.ui

import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.francasio.sing.R
import org.francasio.sing.ui.components.CollapsingTopBarContentSpacer
import org.francasio.sing.ui.components.NavigationIcon
import org.francasio.sing.ui.components.PageSurface
import org.francasio.sing.ui.components.rememberCollapsingProgress
import org.francasio.sing.ui.components.rememberCollapsingTopBarLayout
import org.francasio.sing.ui.icons.SingIcons
import org.francasio.sing.ui.sections.QuickActionsRow
import org.francasio.sing.ui.sections.SingTopBar
import org.francasio.sing.ui.sections.StatusCard
import org.francasio.sing.util.ModelLoader

@Composable
fun HomeScreen(
    isModuleLoaded: Boolean = false,
    isModuleVersionMismatch: Boolean = false,
    appVersion: String = "",
    moduleVersion: String = "",
    xposedManagerInfo: String = "",
    selectedModelId: String,
    threadCount: Int,
    openedFromMusic: Boolean = false,
    onOpenModels: () -> Unit = {},
    isBenchmarkEnabled: Boolean = true,
    onOpenBenchmark: () -> Unit = {},
    onRandomTweak: () -> Unit = {},
    onBackFromMusic: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val catalogVersion = ModelLoader.catalogVersion
    val currentModel = remember(catalogVersion, selectedModelId) {
        if (selectedModelId.isEmpty()) null else ModelLoader.findCatalogModel(selectedModelId)
    }

    val scrollState = rememberScrollState()
    val headerLayout = rememberCollapsingTopBarLayout(stringResource(R.string.app_name))
    val progress = rememberCollapsingProgress(scrollState, headerLayout.collapseRange)

    PageSurface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                // Always tall enough that the title bar can collapse, even when
                // the page content fits on the screen.
                .heightIn(min = LocalConfiguration.current.screenHeightDp.dp + headerLayout.collapseRange * 2),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 96.dp)
            ) {
                CollapsingTopBarContentSpacer(headerLayout)

                Spacer(modifier = Modifier.height(22.dp))

                StatusCard(
                    isModuleLoaded = isModuleLoaded,
                    isModuleVersionMismatch = isModuleVersionMismatch,
                    appVersion = appVersion,
                    moduleVersion = moduleVersion,
                    xposedManagerInfo = xposedManagerInfo,
                    selectedModelId = selectedModelId,
                    currentModel = currentModel,
                    threadCount = threadCount,
                    onNavigateToModelSelection = { onOpenModels() }
                )

                Spacer(modifier = Modifier.height(14.dp))

                QuickActionsRow(
                    isBenchmarkEnabled = isBenchmarkEnabled,
                    onRandomTweak = onRandomTweak,
                    onRunBenchmark = onOpenBenchmark
                )

                Spacer(modifier = Modifier.height(24.dp))

                Spacer(modifier = Modifier.navigationBarsPadding())
            }
        }

        SingTopBar(
            progress = progress,
            title = stringResource(id = R.string.app_name),
            navigationIcon = if (openedFromMusic) {
                NavigationIcon.Morphing(
                    icon = SingIcons.sing,
                    onBack = onBackFromMusic
                )
            } else {
                NavigationIcon.Fading(SingIcons.sing)
            }
        )
    }
}

