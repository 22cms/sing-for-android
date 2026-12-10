package org.francasio.sing.ui

import androidx.compose.foundation.layout.heightIn
import org.francasio.sing.ui.components.PageSurface

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.francasio.sing.R
import org.francasio.sing.ui.components.CollapsingTopBarContentSpacer
import org.francasio.sing.ui.components.CollapsingTopBarDefaults
import org.francasio.sing.ui.components.NavigationIcon
import org.francasio.sing.ui.components.SectionHeader
import org.francasio.sing.ui.components.rememberCollapsingProgress
import org.francasio.sing.ui.components.rememberCollapsingTopBarLayout
import org.francasio.sing.ui.sections.ModelFilterRow
import org.francasio.sing.ui.sections.ModelGroupCard
import org.francasio.sing.ui.sections.SingTopBar
import org.francasio.sing.ui.theme.CardDark
import org.francasio.sing.ui.theme.DividerDark
import org.francasio.sing.ui.theme.Primary
import org.francasio.sing.ui.theme.SurfaceContainerHigh
import org.francasio.sing.ui.theme.SurfaceDark
import org.francasio.sing.ui.theme.TextPrimary
import org.francasio.sing.ui.theme.TextSecondary
import org.francasio.sing.util.ModelLoader

/**
 * Models tab.
 *
 * The catalog is never fetched from here: [ModelLoader] loads and refreshes it
 * on its own background thread, and [ModelLoader.catalogVersion] tells this page
 * when to render a new list. That keeps the tab's first frame independent of the
 * network, and the selected model is always drawn from the cached selection, so
 * it shows up before (or without) a fetched list.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ModelSelectionScreen(
    selectedModelId: String,
    onModelSelect: (String) -> Unit,
    showBack: Boolean = false,
    onBack: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val title = stringResource(id = R.string.title_model_selection)
    val subtitle = stringResource(id = R.string.desc_model_selection)

    val catalogVersion = ModelLoader.catalogVersion
    val modelDefinitions = remember(catalogVersion) { ModelLoader.MODEL_DEFINITIONS }

    val scrollState = rememberScrollState()

    // The model in use is pinned to the top only when this page is opened.
    // Selecting a model must not move it away under the finger; the new order
    // shows up the next time the user comes back to this tab.
    val pinnedModelId = remember { selectedModelId }

    val configuration = LocalConfiguration.current
    val screenWidth = configuration.screenWidthDp.dp
    val minColumnWidth = 340.dp
    val columnSpacing = 14.dp
    val horizontalPadding = 32.dp

    // The title bar keeps its default spacing; the filters simply sit a little
    // higher than the content gap, tucking under the bar's bottom padding.
    val filterOffset = (-12).dp

    val numColumns = remember(screenWidth) {
        val availableWidth = screenWidth - horizontalPadding
        val count = ((availableWidth + columnSpacing) / (minColumnWidth + columnSpacing)).toInt()
        maxOf(1, count)
    }

    val headerLayout = rememberCollapsingTopBarLayout(title, subtitle, maxContentWidth = null)
    val progress = rememberCollapsingProgress(scrollState, headerLayout.collapseRange)

    var selectedStemFilter by remember { mutableStateOf<String?>(null) }
    var backingRetentionOnly by remember { mutableStateOf(false) }
    var selectedFamilyFilter by remember { mutableStateOf<String?>(null) }
    var isInfoExpanded by remember { mutableStateOf(false) }

    // The filter row lives in the scrolling content until its top reaches the
    // pinned title bar; from there on a copy is drawn stuck right below the bar
    // while the original keeps its space but stops drawing and reacting.
    val density = LocalDensity.current
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val stickyFilterTop = statusBarTop + CollapsingTopBarDefaults.PinnedTopBarHeight + filterOffset
    val stickyFilterThresholdPx = with(density) {
        (headerLayout.contentTop - CollapsingTopBarDefaults.PinnedTopBarHeight)
            .coerceAtLeast(0.dp)
            .toPx()
    }
    val isFilterRowStuck by remember(stickyFilterThresholdPx) {
        derivedStateOf { scrollState.value >= stickyFilterThresholdPx }
    }

    val availableFamilies by remember(modelDefinitions) {
        derivedStateOf {
            modelDefinitions.map { it.resolvedFamily }.distinct().filter { it.isNotBlank() }
        }
    }

    val visibleModelDefinitions by remember(modelDefinitions) {
        derivedStateOf {
            modelDefinitions.filter { def ->
                val matchesStem = selectedStemFilter == null || def.targetStem.equals(selectedStemFilter, ignoreCase = true)
                val matchesBacking = !backingRetentionOnly || (def.keepsBackingVocals || def.versions.any { it.keepsBackingVocals })
                val matchesFamily = selectedFamilyFilter == null || def.resolvedFamily.equals(selectedFamilyFilter, ignoreCase = true)
                matchesStem && matchesBacking && matchesFamily
            }.sortedByDescending { def ->
                // The selected model stays at the top of the list, but it is
                // still a normal list entry: filters apply to it like any other.
                def.id == pinnedModelId || def.versions.any { it.id == pinnedModelId }
            }
        }
    }

    val columns = remember(visibleModelDefinitions, numColumns) {
        val cols = List(numColumns) { mutableListOf<ModelLoader.ModelDefinition>() }
        visibleModelDefinitions.forEachIndexed { index, modelDef ->
            cols[index % numColumns].add(modelDef)
        }
        cols
    }

    PageSurface(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .heightIn(min = LocalConfiguration.current.screenHeightDp.dp + headerLayout.collapseRange * 2)
                .padding(bottom = 96.dp)
        ) {
            CollapsingTopBarContentSpacer(headerLayout)

            ModelFilterRow(
                availableFamilies = availableFamilies,
                selectedFamilyFilter = selectedFamilyFilter,
                onFamilyFilterChange = { selectedFamilyFilter = it },
                selectedStemFilter = selectedStemFilter,
                onStemFilterChange = { selectedStemFilter = it },
                backingRetentionOnly = backingRetentionOnly,
                onBackingRetentionChange = { backingRetentionOnly = it },
                enabled = !isFilterRowStuck,
                modifier = Modifier
                    .alpha(if (isFilterRowStuck) 0f else 1f)
                    .offset(y = filterOffset)
            )

            Spacer(modifier = Modifier.height(14.dp))

            if (modelDefinitions.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 72.dp),
                    contentAlignment = Alignment.Center
                ) {
                    LoadingIndicator(color = Primary)
                }
            } else if (visibleModelDefinitions.isEmpty()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = CardDark),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp, horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(id = R.string.filter_no_models),
                            color = TextSecondary,
                            fontSize = 14.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    columns.forEach { columnModels ->
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            columnModels.forEach { modelDef ->
                                ModelGroupCard(
                                    modelDef = modelDef,
                                    selectedModelId = selectedModelId,
                                    selectedStemFilter = selectedStemFilter,
                                    backingRetentionOnly = backingRetentionOnly,
                                    selectedFamilyFilter = selectedFamilyFilter,
                                    onVersionSelect = onModelSelect
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = CardDark),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                val infoArrowRotation by animateFloatAsState(
                    targetValue = if (isInfoExpanded) 180f else 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessMediumLow
                    ),
                    label = "infoArrowRotation"
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateContentSize(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = TextPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(
                            text = stringResource(id = R.string.model_info_title),
                            color = TextPrimary,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    Box(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = stringResource(id = R.string.model_info_desc),
                            color = TextSecondary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            maxLines = if (isInfoExpanded) Int.MAX_VALUE else 4,
                            overflow = TextOverflow.Clip,
                            modifier = Modifier.padding(
                                start = 54.dp,
                                end = 18.dp,
                                bottom = 4.dp
                            )
                        )
                        if (!isInfoExpanded) {
                            // Fade the preview into the card so the cut-off text
                            // reads as "there is more", like the model cards.
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0.55f to Color.Transparent,
                                            1f to CardDark
                                        )
                                    )
                            )
                        }
                    }

                    HorizontalDivider(
                        color = DividerDark.copy(alpha = 0.4f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 10.dp)
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { isInfoExpanded = !isInfoExpanded }
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(
                                id = if (isInfoExpanded) R.string.show_less else R.string.show_more
                            ),
                            color = Primary,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = null,
                            tint = Primary,
                            modifier = Modifier
                                .size(18.dp)
                                .rotate(infoArrowRotation)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            Spacer(modifier = Modifier.navigationBarsPadding())
        }

        SingTopBar(
            progress = progress,
            title = title,
            subtitle = subtitle,
            maxContentWidth = null,
            navigationIcon = if (showBack) {
                NavigationIcon.Back(onBack = onBack)
            } else {
                NavigationIcon.None
            }
        )

        // Drawn after the top bar so the row can tuck under its bottom padding
        // instead of being clipped by it.
        if (isFilterRowStuck) {
            ModelFilterRow(
                availableFamilies = availableFamilies,
                selectedFamilyFilter = selectedFamilyFilter,
                onFamilyFilterChange = { selectedFamilyFilter = it },
                selectedStemFilter = selectedStemFilter,
                onStemFilterChange = { selectedStemFilter = it },
                backingRetentionOnly = backingRetentionOnly,
                onBackingRetentionChange = { backingRetentionOnly = it },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .offset(y = stickyFilterTop)
                    .background(SurfaceDark)
                    .pointerInput(scrollState) {
                        detectVerticalDragGestures { change, dragAmount ->
                            change.consume()
                            scrollState.dispatchRawDelta(-dragAmount)
                        }
                    }
            )
        }
    }
}
