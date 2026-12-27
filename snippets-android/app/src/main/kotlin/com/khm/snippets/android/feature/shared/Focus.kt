package com.khm.snippets.android.feature.shared

import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.android.awaitFrame

/**
 * Requests focus when the requester is attached to a composed node; false otherwise. Keyboard
 * shortcuts and effects can arrive while the target is not on screen (another tab, an empty
 * list), and moving focus then must not throw.
 */
fun FocusRequester.requestFocusIfAttached(): Boolean = try {
    requestFocus()
} catch (_: IllegalStateException) {
    false
}

/**
 * Moves the focus of one screen: the last target asked for gets it. A request may have to wait for
 * its target, and what is asked for meanwhile, by a coroutine that a frame may resume earlier, would
 * lose the focus to it again. Main thread only.
 */
class FocusMoves {
    private var latest = 0

    /** A target that is not there leaves an earlier request waiting. */
    fun to(target: FocusRequester): Boolean = target.requestFocusIfAttached().also { if (it) latest += 1 }

    /** For a target whose screen is still entering, or a list that has not laid out its rows: tries again for some frames. */
    suspend fun onceAttached(target: FocusRequester): Boolean {
        latest += 1
        val move = latest
        repeat(ENTERING_FRAMES) {
            awaitFrame()
            if (move != latest) return false
            if (target.requestFocusIfAttached()) return true
        }
        return false
    }
}

private const val ENTERING_FRAMES = 30
