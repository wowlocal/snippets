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

/** For a target whose screen is still entering, or a list that has not laid out its rows: tries again for some frames. */
suspend fun FocusRequester.requestFocusOnceAttached(): Boolean {
    repeat(ENTERING_FRAMES) {
        awaitFrame()
        if (requestFocusIfAttached()) return true
    }
    return false
}

private const val ENTERING_FRAMES = 30
