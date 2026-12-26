package com.khm.snippets.core.sync.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether anything of sync is at work (`isQuiescent` in `SyncCoordinator.swift`). An engine counts
 * from before it opens its files until its last round has returned, not until sync is switched off.
 *
 * Swift asks on the main actor and goes on there, so the answer stays true. Here whoever needs
 * sync to be quiet has to hold it off meanwhile.
 *
 * Thread-safe.
 */
internal class SyncActivity {
    private val lock = Any()
    private var workers = 0
    private val isHeldOff = MutableStateFlow(false)

    /** Counts until the result is closed. Waits while sync is held off. */
    suspend fun begin(): AutoCloseable {
        while (true) {
            synchronized(lock) {
                if (!isHeldOff.value) {
                    workers += 1
                    return once { synchronized(lock) { workers -= 1 } }
                }
            }
            isHeldOff.first { !it }
        }
    }

    /** `null` while anything is at work, or somebody else holds sync off. */
    fun holdOff(): AutoCloseable? = synchronized(lock) {
        if (workers > 0 || isHeldOff.value) return null
        isHeldOff.value = true
        once { synchronized(lock) { isHeldOff.value = false } }
    }

    private fun once(end: () -> Unit): AutoCloseable {
        val isClosed = AtomicBoolean()
        return AutoCloseable { if (!isClosed.getAndSet(true)) end() }
    }
}
