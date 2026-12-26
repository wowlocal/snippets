package com.khm.snippets.android.app

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Text that is on screen and not in the library yet. Every open editor's `UnsavedText` registers how it saves;
 * leaving the foreground saves all of them before the library is flushed, whichever of the two
 * the system tells first. Main thread.
 */
class PendingEdits {
    private val savers = CopyOnWriteArrayList<suspend () -> Unit>()

    fun register(save: suspend () -> Unit): AutoCloseable {
        savers += save
        return AutoCloseable { savers -= save }
    }

    suspend fun saveAll() {
        for (save in savers) save()
    }
}
