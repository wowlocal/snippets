package com.khm.snippets.android.ui.components

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.android.awaitFrame

/**
 * Scrolls the element into view when one of [keys] changes to something: what an operation has to
 * say must not stay below the edge of the screen. Its first appearance scrolls nothing.
 */
@Composable
fun Modifier.bringIntoViewWhen(vararg keys: Any?): Modifier {
    val requester = remember { BringIntoViewRequester() }
    var known by remember { mutableStateOf(keys.toList()) }
    LaunchedEffect(*keys) {
        val now = keys.toList()
        if (now != known && now.any { it != null && it != false }) {
            // Its new content must be laid out before it can be scrolled to.
            awaitFrame()
            requester.bringIntoView()
        }
        known = now
    }
    return bringIntoViewRequester(requester)
}
