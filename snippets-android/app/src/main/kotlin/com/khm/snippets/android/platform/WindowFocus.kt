package com.khm.snippets.android.platform

import android.app.Activity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether a window of the app has the focus: only then does Android answer a clipboard read. Every
 * activity that may read reports to it. Main thread only.
 */
class WindowFocus {
    private var holder: Activity? = null
    private val focus = MutableStateFlow(false)

    val isFocused: StateFlow<Boolean> = focus.asStateFlow()

    /** From `onWindowFocusChanged`; also `false` from `onDestroy`, which a closed window may owe. */
    fun changed(activity: Activity, hasFocus: Boolean) {
        // One activity gets the focus before the other one hears that it lost it.
        if (!hasFocus && holder !== activity) return
        holder = activity.takeIf { hasFocus }
        focus.value = hasFocus
    }

    /** Waits for the focus, which comes back a moment after a system prompt closes. False when it does not. */
    suspend fun await(limitMillis: Long = PATIENCE_MILLIS): Boolean = withTimeoutOrNull(limitMillis) { focus.first { it } } == true

    private companion object {
        const val PATIENCE_MILLIS = 3_000L
    }
}
