package com.khm.snippets.android.feature.library

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * One chance for the search field to get the focus and the keyboard: right after the app was
 * opened from the launcher (screens-library-editor.md §2.11). The library takes it as soon as its
 * rows and the focus of the window are there. Whatever comes in between ends it for good: a link,
 * a dialog, another screen, leaving the app. Main thread only.
 *
 * @param isWanted This start is a fresh one from the launcher.
 */
@Stable
class LaunchSearch(isWanted: Boolean) {
    var isPending: Boolean by mutableStateOf(isWanted)
        private set

    fun drop() {
        isPending = false
    }
}
