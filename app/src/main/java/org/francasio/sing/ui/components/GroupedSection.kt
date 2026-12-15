package org.francasio.sing.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

data class GroupedSectionItem(
    val key: Any?,
    val visible: () -> Boolean,
    val content: @Composable () -> Unit
)

class GroupedSectionScope {
    val items = mutableListOf<GroupedSectionItem>()

    fun item(key: Any? = null, content: @Composable () -> Unit) {
        items.add(GroupedSectionItem(key, visible = { true }, content = content))
    }

    /**
     * [visible] = false collapses the row with an expand/shrink animation.
     *
     * It is a lambda, so [GroupedSection] reads it in its own composition.
     * The lambda must read a State object (for example `{ switchState.value }`).
     * A captured plain Boolean never changes: the content lambda below runs only
     * once, so the row would move only after the page is rebuilt.
     */
    fun item(key: Any? = null, visible: () -> Boolean, content: @Composable () -> Unit) {
        items.add(GroupedSectionItem(key, visible = visible, content = content))
    }
}

/**
 * Key of the row the "Random tweak" shortcut opened. The row with this key
 * pulses a few times, so the user can see which tweak was picked.
 */
val LocalSettingsHighlightKey = compositionLocalOf<Any?> { null }

/** Paints a short primary-color pulse behind [content] when [highlighted]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RowHighlight(highlighted: Boolean, content: @Composable () -> Unit) {
    if (!highlighted) {
        content()
        return
    }
    val pulse = remember { Animatable(0f) }
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) {
        pulse.animateTo(1f, tween(durationMillis = 200))
        pulse.animateTo(0.2f, tween(durationMillis = 400))
        pulse.animateTo(1f, tween(durationMillis = 400))
        pulse.animateTo(0f, tween(durationMillis = 900))
    }
    LaunchedEffect(Unit) {
        // Let the page and section enter animations settle before scrolling.
        delay(260)
        bringIntoView.bringIntoView()
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(bringIntoView)
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.22f * pulse.value))
    ) {
        content()
    }
}

@Composable
fun GroupedSection(
    title: String? = null,
    modifier: Modifier = Modifier,
    key: Any? = null,
    content: @Composable GroupedSectionScope.() -> Unit
) {
    key(key) {
        val scope = GroupedSectionScope()
        scope.content()
        val items = scope.items
        val highlightKey = LocalSettingsHighlightKey.current

        // Read every gate here, in this composable, so this section is recomposed
        // (and the rows are built again) as soon as a switch changes.
        val visibleFlags = items.map { it.visible() }

        // Hidden rows must not count for the rounded corners of the group.
        val visibleSlot = HashMap<Int, Int>()
        var slotCount = 0
        items.forEachIndexed { index, _ ->
            if (visibleFlags[index]) visibleSlot[index] = slotCount++
        }

        Column(modifier = modifier.fillMaxWidth()) {
            if (title != null) {
                SectionHeader(title = title)
            }

            items.forEachIndexed { index, itemEntry ->
                key(itemEntry.key ?: index) {
                    AnimatedVisibility(
                        visible = visibleFlags[index],
                        enter = expandVertically(animationSpec = tween(durationMillis = 220)) +
                            fadeIn(animationSpec = tween(durationMillis = 180)),
                        exit = shrinkVertically(animationSpec = tween(durationMillis = 180)) +
                            fadeOut(animationSpec = tween(durationMillis = 120))
                    ) {
                        Column {
                            val slot = visibleSlot[index] ?: 0
                            if (slot > 0) {
                                Spacer(modifier = Modifier.height(2.dp))
                            }
                            GroupedCardItem(index = slot, total = slotCount) {
                                RowHighlight(
                                    highlighted = itemEntry.key != null && itemEntry.key == highlightKey
                                ) {
                                    itemEntry.content()
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
