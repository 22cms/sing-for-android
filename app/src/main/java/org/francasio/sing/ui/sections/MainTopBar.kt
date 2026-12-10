package org.francasio.sing.ui.sections

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import org.francasio.sing.ui.components.CollapsingTopBarDefaults
import org.francasio.sing.ui.components.ExpressiveCollapsingTopBar
import org.francasio.sing.ui.components.NavigationIcon

/**
 * The Sing for Android title bar used by every page.
 *
 * [navigationIcon] decides what sits in the leading slot: the branded icon that
 * morphs into a back arrow, a plain back arrow, or nothing at all. Tab pages pass
 * [NavigationIcon.None] when there is nowhere to go back to, and the title then
 * starts at the same inset as a page without a leading control.
 */
@Composable
fun BoxScope.SingTopBar(
    progress: Float,
    title: String,
    navigationIcon: NavigationIcon,
    subtitle: String? = null,
    maxContentWidth: Dp? = CollapsingTopBarDefaults.DefaultMaxContentWidth
) {
    ExpressiveCollapsingTopBar(
        progress = progress,
        title = title,
        subtitle = subtitle,
        maxContentWidth = maxContentWidth,
        navigationIcon = navigationIcon
    )
}
