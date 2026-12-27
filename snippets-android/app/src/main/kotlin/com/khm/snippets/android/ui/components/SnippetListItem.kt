package com.khm.snippets.android.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.khm.snippets.android.R
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.SnippetRowAction
import com.khm.snippets.android.ui.model.SnippetRowLayout
import com.khm.snippets.android.ui.model.SnippetRowUi
import com.khm.snippets.android.ui.model.rowMenuActions
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Test tag of the swipe background, with `.edit` or `.pin` while that side is revealed. */
const val SWIPE_BACKGROUND_TAG = "library.row.swipe"

/** What a swipe of a row does when the finger leaves it. */
internal enum class RowSwipe { None, Edit, TogglePin }

/**
 * The action of a swipe let go at [offset] with [velocity], both positive towards the end: a fast one goes
 * where it was going, a slow one counts when it came [threshold] of the way. Back towards the start is no action.
 */
internal fun rowSwipeAt(offset: Float, velocity: Float, threshold: Float, fast: Float): RowSwipe = when {
    offset > 0f && (velocity >= fast || velocity > -fast && offset >= threshold) -> RowSwipe.Edit
    offset < 0f && (velocity <= -fast || velocity < fast && offset <= -threshold) -> RowSwipe.TogglePin
    else -> RowSwipe.None
}

/**
 * The row's swipe container (components.md §1.4): right commits Edit, left commits Pin or Unpin,
 * and the row always returns. Delete is never reachable by a swipe.
 *
 * The action commits past 40 % of the row width, in the moment the finger leaves the row, which returns meanwhile:
 * `SwipeToDismissBox` reports only when the row has reached the far side, and the editor would wait for that.
 * Crossing that point arms the action (icon scales, haptic), moving back disarms it. Swipes are off while touch
 * exploration is on; pass `enabled = false` in two-pane layouts.
 *
 * @param pinned Chooses the left action's label, `Pin` or `Unpin`.
 */
@Composable
fun SnippetRowSwipeBox(
    pinned: Boolean,
    onEdit: () -> Unit,
    onTogglePin: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val haptics = rememberSnippetsHaptics()
    val touchExploration = rememberTouchExplorationEnabled()
    val reducedMotion = SnippetsTheme.reducedMotion
    val fast = with(LocalDensity.current) { FAST_SWIPE.toPx() }
    val scope = rememberCoroutineScope()
    val currentOnEdit by rememberUpdatedState(onEdit)
    val currentOnTogglePin by rememberUpdatedState(onTogglePin)

    // Not saveable: a row that comes back never restores a half-finished swipe.
    var offset by remember { mutableFloatStateOf(0f) }
    var widthPx by remember { mutableIntStateOf(0) }
    var isHeld by remember { mutableStateOf(false) }
    var wayBack by remember { mutableStateOf<Job?>(null) }
    val side by remember { derivedStateOf { rowSwipeAt(offset, 0f, threshold = 0f, fast = Float.MAX_VALUE) } }
    val isArmed by remember {
        derivedStateOf { widthPx > 0 && rowSwipeAt(offset, 0f, widthPx * Dimens.rowSwipeThresholdFraction, Float.MAX_VALUE) != RowSwipe.None }
    }
    LaunchedEffect(Unit) {
        snapshotFlow { isArmed }.drop(1).collect { armed ->
            // On its way back the row crosses the point too.
            if (isHeld) haptics.perform(if (armed) SnippetsHaptic.SwipeArmed else SnippetsHaptic.SwipeDisarmed)
        }
    }
    Box(
        modifier = modifier
            .onSizeChanged { widthPx = it.width }
            .draggable(
                state = rememberDraggableState { delta -> offset = (offset + delta).coerceIn(-widthPx.toFloat(), widthPx.toFloat()) },
                orientation = Orientation.Horizontal,
                enabled = enabled && !touchExploration,
                reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
                onDragStarted = {
                    wayBack?.cancel()
                    isHeld = true
                },
                onDragStopped = { velocity ->
                    isHeld = false
                    val swipe = rowSwipeAt(offset, velocity, widthPx * Dimens.rowSwipeThresholdFraction, fast)
                    // Not in the scope of the drag: that ends with the row's gestures, and the row would stay where it is.
                    wayBack = scope.launch {
                        animate(offset, 0f, animationSpec = if (reducedMotion) snap() else spring(stiffness = Spring.StiffnessMedium)) { value, _ -> offset = value }
                    }
                    when (swipe) {
                        RowSwipe.Edit -> currentOnEdit()
                        RowSwipe.TogglePin -> currentOnTogglePin()
                        RowSwipe.None -> Unit
                    }
                },
            ),
        propagateMinConstraints = true,
    ) {
        Box(Modifier.matchParentSize()) {
            when (side) {
                RowSwipe.Edit -> SwipeBackground(
                    icon = SnippetsIcon.Edit,
                    label = stringResource(R.string.action_edit),
                    container = MaterialTheme.colorScheme.primaryContainer,
                    content = MaterialTheme.colorScheme.onPrimaryContainer,
                    atStart = true,
                    armed = isArmed,
                    scaleWhenArmed = !reducedMotion,
                    tag = "$SWIPE_BACKGROUND_TAG.edit",
                )
                RowSwipe.TogglePin -> SwipeBackground(
                    icon = SnippetsIcon.PushPin,
                    label = stringResource(if (pinned) R.string.action_unpin else R.string.action_pin),
                    container = MaterialTheme.colorScheme.secondaryContainer,
                    content = MaterialTheme.colorScheme.onSecondaryContainer,
                    atStart = false,
                    armed = isArmed,
                    scaleWhenArmed = !reducedMotion,
                    tag = "$SWIPE_BACKGROUND_TAG.pin",
                )
                RowSwipe.None -> Unit
            }
        }
        Box(Modifier.offset { IntOffset(offset.roundToInt(), 0) }, propagateMinConstraints = true) { content() }
    }
}

/** From this speed a second on a swipe goes where it was going, however short it is; the value of `SwipeToDismissBox`. */
private val FAST_SWIPE = 125.dp

@Composable
private fun SwipeBackground(
    icon: SnippetsIcon,
    label: String,
    container: Color,
    content: Color,
    atStart: Boolean,
    armed: Boolean,
    scaleWhenArmed: Boolean,
    tag: String,
) {
    val scale by animateFloatAsState(
        targetValue = if (armed && scaleWhenArmed) Motion.SWIPE_ARMED_SCALE else 1f,
        animationSpec = tween(Motion.SWIPE_ARM, easing = Motion.EasingStandard),
        label = "swipeIconScale",
    )
    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(container)
            .padding(horizontal = Dimens.rowSwipeContentInset)
            .testTag(tag),
        horizontalArrangement = if (atStart) Arrangement.Start else Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(
            icon = icon,
            contentDescription = null,
            modifier = Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
            tint = content,
        )
        Spacer(Modifier.width(Spacing.s))
        Text(text = label, color = content, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

/**
 * The row menu (screens-library-editor.md §4). Items that do not apply are absent; Delete is
 * last, in `error`. Place it inside the box it should anchor to.
 *
 * @param offset Position relative to the anchor box, as `DropdownMenu` defines it.
 */
@Composable
fun SnippetRowMenu(
    row: SnippetRowUi,
    layout: SnippetRowLayout,
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onAction: (SnippetRowAction) -> Unit,
    modifier: Modifier = Modifier,
    offset: DpOffset = DpOffset.Zero,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        offset = offset,
    ) {
        rowMenuActions(layout, row.isSecure).forEach { action ->
            SnippetsMenuItem(
                label = rowActionLabel(action, row),
                icon = rowActionIcon(action, row),
                action = action.menuTag,
                onClick = {
                    onDismissRequest()
                    onAction(action)
                },
                destructive = action == SnippetRowAction.Delete,
            )
        }
    }
}

private fun rowActionIcon(action: SnippetRowAction, row: SnippetRowUi): SnippetsIcon = when (action) {
    SnippetRowAction.Copy -> if (row.isSecure) SnippetsIcon.Lock else SnippetsIcon.ContentCopy
    SnippetRowAction.Edit -> SnippetsIcon.Edit
    SnippetRowAction.TogglePin -> SnippetsIcon.PushPin
    SnippetRowAction.ToggleEnabled -> SnippetsIcon.PauseCircle
    SnippetRowAction.ToggleSecure -> if (row.isSecure) SnippetsIcon.LockOpen else SnippetsIcon.Lock
    SnippetRowAction.Duplicate -> SnippetsIcon.FileCopy
    SnippetRowAction.CopyShareLink -> SnippetsIcon.Link
    SnippetRowAction.Delete -> SnippetsIcon.Delete
}

/**
 * A library row with its swipe actions and its row menu: what a library list item is made of.
 *
 * Swipes are on in the single-pane layout only. A long-press, right-click, Menu key or
 * Shift+F10 opens the menu at the touch point (or at the row's start for the keyboard) with the
 * `LongPress` haptic; choosing an item reports it through [onAction].
 *
 * @param onClick The tap: copy in single-pane, select in two-pane, pick in the picker.
 */
@Composable
fun SnippetListItem(
    row: SnippetRowUi,
    onClick: () -> Unit,
    onAction: (SnippetRowAction) -> Unit,
    modifier: Modifier = Modifier,
    layout: SnippetRowLayout = SnippetRowLayout.SinglePane,
    selected: Boolean = false,
    copied: Boolean = false,
    showDivider: Boolean = true,
    showPinned: Boolean = true,
    announceCopied: Boolean = true,
) {
    val haptics = rememberSnippetsHaptics()
    var menuOpen by remember { mutableStateOf(false) }
    var menuAnchor by remember { mutableStateOf<DpOffset?>(null) }
    val hasMenu = layout != SnippetRowLayout.Picker
    Box(modifier = modifier) {
        SnippetRowSwipeBox(
            pinned = row.isPinned,
            onEdit = { onAction(SnippetRowAction.Edit) },
            onTogglePin = { onAction(SnippetRowAction.TogglePin) },
            enabled = layout == SnippetRowLayout.SinglePane,
        ) {
            SnippetRow(
                row = row,
                onClick = onClick,
                onAction = onAction,
                layout = layout,
                selected = selected,
                copied = copied,
                showDivider = showDivider,
                showPinned = showPinned,
                menuOpen = menuOpen,
                onMenuRequest = if (hasMenu) {
                    { touchPoint ->
                        // A touch long-press already produced its haptic in the row.
                        if (touchPoint == null) haptics.perform(SnippetsHaptic.RowMenuOpened)
                        menuAnchor = touchPoint
                        menuOpen = true
                    }
                } else {
                    null
                },
                announceCopied = announceCopied,
            )
        }
        if (hasMenu) {
            val anchor = menuAnchor
            // A zero-size box at the touch point, or at the row's bottom start for the keyboard.
            Box(
                modifier = if (anchor != null) {
                    Modifier.offset(x = anchor.x, y = anchor.y).size(0.dp)
                } else {
                    Modifier.align(Alignment.BottomStart).size(0.dp)
                },
            ) {
                SnippetRowMenu(
                    row = row,
                    layout = layout,
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    onAction = onAction,
                )
            }
        }
    }
}

/**
 * Holds which row shows the `Copied` state. [show] starts (or restarts) the 1500 ms hold; a
 * second copy during the state restarts it.
 */
@Stable
class CopiedRowState internal constructor(private val scope: CoroutineScope) {
    var copiedId: String? by mutableStateOf(null)
        private set

    private var job: Job? = null

    fun show(id: String) {
        job?.cancel()
        copiedId = id
        job = scope.launch {
            delay(Motion.COPIED_HOLD.toLong())
            copiedId = null
        }
    }

    fun isCopied(id: String): Boolean = copiedId == id
}

@Composable
fun rememberCopiedRowState(): CopiedRowState {
    val scope = rememberCoroutineScope()
    return remember(scope) { CopiedRowState(scope) }
}
