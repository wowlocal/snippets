package com.khm.snippets.android.feature.library

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * Calls [onKeyboardLeft] when the keyboard of the focused search goes, by the back gesture for one.
 *
 * A keyboard that is already up when the search gets the focus is the one of the screen before, the
 * editor for one. The system may take it away and bring it back for the search, and that must not
 * end the search. It is the search's own once it has stayed for a moment or has come back.
 */
@Composable
fun SearchKeyboardEffect(hasKeyboard: Boolean, searchHasFocus: Boolean, onKeyboardLeft: () -> Unit) {
    val keyboardLeft by rememberUpdatedState(onKeyboardLeft)
    var hadFocus by remember { mutableStateOf(false) }
    var isOwn by remember { mutableStateOf(false) }
    LaunchedEffect(hasKeyboard, searchHasFocus) {
        val hasJustGotFocus = searchHasFocus && !hadFocus
        val wasOwn = isOwn
        hadFocus = searchHasFocus
        isOwn = false
        when {
            !searchHasFocus -> Unit
            !hasKeyboard -> if (wasOwn) keyboardLeft()
            else -> {
                if (hasJustGotFocus) delay(INHERITED_KEYBOARD_MILLIS)
                isOwn = true
            }
        }
    }
}

private const val INHERITED_KEYBOARD_MILLIS = 500L
