package com.khm.snippets.android.feature.library

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.util.lerp
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsTheme
import kotlinx.coroutines.flow.collectLatest
import kotlin.math.roundToInt

/**
 * How much of the title row and of the tag row shows above the list. The title row leaves with the
 * list and comes back on the first movement down, and it makes room while the search is open. The
 * tag row opens and closes. The search bar between them always stays.
 *
 * The list begins where this area ends, so each change of its height would push the rows. While
 * the list is scrolled it is scrolled by the same amount in the same frame: the rows stand still
 * and the area covers or uncovers them. At its start the rows follow, or the first would be hidden.
 */
@Stable
internal class LibraryTopState(private val list: LazyListState, startTitle: Float = 1f) {
    /** The part of the title row that shows, 0 to 1. */
    var title by mutableFloatStateOf(startTitle)
        private set

    /** The part of the tag row that shows, 0 to 1. */
    var tags by mutableFloatStateOf(0f)
        private set

    /** The title row goes with the list: nothing else decides about it. */
    private var followsList by mutableStateOf(false)
    private var isSettled = false
    private var wasOpen = false

    /** A finger is on the list. */
    private var isHeld = false

    /** The list moves on after a finger or a wheel, until it rests. */
    private var isCoasting = false
    private var staysAway = false

    /** Where the title row is going, for a move that takes over from an unfinished one. */
    private var goal = startTitle
    private var titleHeight = 0
    private var tagsHeight = 0

    val titlePx: Int get() = (titleHeight * title).roundToInt()
    val tagsPx: Int get() = (tagsHeight * tags).roundToInt()

    /** From the layout, before it asks for [titlePx] and [tagsPx]. */
    fun onMeasured(titleHeight: Int, tagsHeight: Int) {
        this.titleHeight = titleHeight
        this.tagsHeight = tagsHeight
    }

    /** The search closes because the user began to scroll: no title row under the moving finger. */
    fun keepTitleAway() {
        staysAway = true
    }

    /** Before the library is there nobody has seen another state: this one is just there. */
    fun place(searchOpen: Boolean, showsTags: Boolean, isReady: Boolean) {
        if (isSettled) return
        val isAtStart = list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0
        if (searchOpen) title = 0f else if (isAtStart) title = 1f
        tags = if (showsTags) 1f else 0f
        goal = title
        wasOpen = searchOpen
        isSettled = isReady
    }

    /** Moves to the state for these values, and then lets the title row follow the list. */
    suspend fun moveTo(searchOpen: Boolean, showsTags: Boolean, hasRows: Boolean, spec: AnimationSpec<Float>) {
        if (!isSettled) return
        goal = when {
            searchOpen -> 0f
            !hasRows -> 1f
            wasOpen -> if (staysAway) 0f else 1f
            followsList -> title
            else -> goal
        }
        wasOpen = searchOpen
        staysAway = false
        followsList = false
        animateTo(goal, if (showsTags) 1f else 0f, spec)
        followsList = hasRows && !searchOpen
    }

    /** After a scroll the title row shows or it does not; at the start of the list it always does. */
    suspend fun restWithTheList(spec: AnimationSpec<Float>) {
        snapshotFlow { Triple(followsList, list.isScrollInProgress, list.canScrollBackward) }.collectLatest { (follows, scrolls, isScrolled) ->
            if (!scrolls) {
                if (follows) animateTo(if (!isScrolled || title >= 0.5f) 1f else 0f, tags, spec)
                // Between a drag and its fling the list rests too; the fling cancels this before the frame.
                withFrameNanos { }
                isCoasting = false
            }
        }
    }

    private suspend fun animateTo(titleTarget: Float, tagsTarget: Float, spec: AnimationSpec<Float>) {
        val titleStart = title
        val tagsStart = tags
        if (titleStart == titleTarget && tagsStart == tagsTarget) return
        animate(0f, 1f, animationSpec = spec) { part, _ ->
            val before = titlePx + tagsPx
            title = lerp(titleStart, titleTarget, part)
            tags = lerp(tagsStart, tagsTarget, part)
            val change = titlePx + tagsPx - before
            if (change != 0 && list.canScrollBackward) list.dispatchRawDelta(change.toFloat())
        }
    }

    /**
     * Only a finger, a wheel and the fling after them move the title row. A scroll that brings something
     * into view, for the keyboard focus or a screen reader, belongs to the list: a title row that took a
     * short one and then came back would leave the row where it was. Compose calls those scrolls user
     * input as well, so the pointer itself is watched ([watchPointer]).
     */
    val connection = object : NestedScrollConnection {
        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
            if (!isHeld && !isCoasting) return Offset.Zero
            if (!followsList || titleHeight == 0 || available.y == 0f) return Offset.Zero
            // A list that has no more to show does not need the room.
            if (available.y < 0f && !list.canScrollForward) return Offset.Zero
            val before = title
            title = (before + available.y / titleHeight).coerceIn(0f, 1f)
            return Offset(0f, (title - before) * titleHeight)
        }
    }

    /** Sees each pointer event before the list does and takes none. */
    suspend fun watchPointer(scope: PointerInputScope) = scope.awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val wasHeld = isHeld
            isHeld = event.changes.any { it.pressed }
            when (event.type) {
                PointerEventType.Press -> isCoasting = false
                PointerEventType.Move, PointerEventType.Enter, PointerEventType.Exit -> Unit
                PointerEventType.Release -> if (wasHeld && !isHeld) isCoasting = list.isScrollInProgress
                // A wheel or a trackpad.
                else -> isCoasting = true
            }
        }
    }

    companion object {
        fun saver(list: LazyListState): Saver<LibraryTopState, Float> = Saver(save = { it.title }, restore = { LibraryTopState(list, it) })
    }
}

/** The state of the top area above [list], moving with these values. Reduced motion: without the way. */
@Composable
internal fun rememberLibraryTopState(
    list: LazyListState,
    searchOpen: Boolean,
    showsTags: Boolean,
    hasRows: Boolean,
    isReady: Boolean,
): LibraryTopState {
    val top = rememberSaveable(list, saver = LibraryTopState.saver(list)) { LibraryTopState(list) }
    val reducedMotion = SnippetsTheme.reducedMotion
    val spec: AnimationSpec<Float> = remember(reducedMotion) {
        if (reducedMotion) snap() else tween(Motion.DURATION_MEDIUM_2, easing = Motion.EasingEmphasizedDecelerate)
    }
    // Here and not in an effect: the first frame with rows is already the right one.
    top.place(searchOpen, showsTags, isReady)
    LaunchedEffect(top, isReady, searchOpen, showsTags, hasRows, spec) { top.moveTo(searchOpen, showsTags, hasRows, spec) }
    LaunchedEffect(top, spec) { top.restWithTheList(spec) }
    return top
}
