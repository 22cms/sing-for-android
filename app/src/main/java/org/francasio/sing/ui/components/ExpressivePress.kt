package org.francasio.sing.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Corner radius shared by every inner card in the app. */
val CardCornerRadius = 16.dp

/**
 * Press feedback for a content row.
 *
 * The rounded-shape morph is switched off for now: the corners did not show on
 * the card behind the row, so the rows keep their normal card shape and only
 * the ripple shows a press. The parameters stay so the call sites do not change.
 */
@Composable
@Suppress("UNUSED_PARAMETER")
fun Modifier.expressiveRowShape(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    cornerRadius: Dp = CardCornerRadius
): Modifier = this
