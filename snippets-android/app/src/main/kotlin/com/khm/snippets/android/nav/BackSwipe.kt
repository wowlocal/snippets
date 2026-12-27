package com.khm.snippets.android.nav

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntryDecorator
import androidx.navigationevent.NavigationEvent
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion

/**
 * The way back while a finger draws it (DESIGN.md §9): the screen goes with the finger to the other
 * side and uncovers the one below, which comes along more slowly and out of the dark.
 *
 * Linear, because the finger sets the pace: with any easing the screen would run ahead of it or
 * stay behind. Both parts have the same length, or one would be over before the finger is there.
 */
internal fun backSwipe(@NavigationEvent.SwipeEdge edge: Int, reducedMotion: Boolean): ContentTransform {
    if (reducedMotion) return fadeIn(tween(Motion.REDUCED_FADE)) togetherWith fadeOut(tween(Motion.REDUCED_FADE))
    val side = if (edge == NavigationEvent.EDGE_RIGHT) -1 else 1
    val enter = slideInHorizontally(tween(Motion.DURATION_MEDIUM_2, easing = LinearEasing)) { width -> -side * width / BELOW_SHARE } +
        fadeIn(tween(Motion.DURATION_MEDIUM_2, easing = LinearEasing), initialAlpha = BELOW_ALPHA)
    val exit = slideOutHorizontally(tween(Motion.DURATION_MEDIUM_2, easing = LinearEasing)) { width -> side * width }
    return enter togetherWith exit
}

/**
 * An edge for each screen, so that two of the same colour are told apart while one slides over the
 * other. It lies outside the screen: nothing of it shows while the screen is at rest. In two panes
 * it would lie on the pane beside it, and there is none.
 */
internal fun <T : Any> screenEdgeDecorator(isTwoPane: Boolean): NavEntryDecorator<T> = NavEntryDecorator { entry ->
    val line = MaterialTheme.colorScheme.outlineVariant
    Box(
        Modifier.drawBehind {
            if (isTwoPane) return@drawBehind
            val lineWidth = Dimens.borderThin.toPx()
            val shade = EDGE_SHADE.toPx()
            val dark = Color.Black.copy(alpha = EDGE_ALPHA)
            drawRect(Brush.horizontalGradient(listOf(Color.Transparent, dark), startX = -shade, endX = 0f), Offset(-shade, 0f), Size(shade, size.height))
            drawRect(
                Brush.horizontalGradient(listOf(dark, Color.Transparent), startX = size.width, endX = size.width + shade),
                Offset(size.width, 0f), Size(shade, size.height),
            )
            drawRect(line, Offset(-lineWidth, 0f), Size(lineWidth, size.height))
            drawRect(line, Offset(size.width, 0f), Size(lineWidth, size.height))
        },
        propagateMinConstraints = true,
    ) { entry.Content() }
}

/** The screen below begins a quarter of the width away. */
private const val BELOW_SHARE = 4
private const val BELOW_ALPHA = 0.5f
private const val EDGE_ALPHA = 0.18f
private val EDGE_SHADE = 16.dp
