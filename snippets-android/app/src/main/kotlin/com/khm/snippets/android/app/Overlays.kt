package com.khm.snippets.android.app

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Lets content from outside the app (a link, a shared text, a document) wait its turn
 * (screens-system.md §2, §3): open sheets and dialogs are dismissed for it, a step that is
 * working finishes first.
 */
class Overlays {
    private val working = MutableStateFlow(0)
    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Every screen that can show a sheet or a dialog collects this and closes it. */
    val dismissals: SharedFlow<Unit> = requests.asSharedFlow()

    /** Runs [block] as a step that nothing from outside may interrupt. */
    suspend fun <T> whileWorking(block: suspend () -> T): T {
        working.update { it + 1 }
        try {
            return block()
        } finally {
            working.update { it - 1 }
        }
    }

    suspend fun awaitIdle() {
        working.first { it == 0 }
    }

    fun dismissAll() {
        requests.tryEmit(Unit)
    }
}
