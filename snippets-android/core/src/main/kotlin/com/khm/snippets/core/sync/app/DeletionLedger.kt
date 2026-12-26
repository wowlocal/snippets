package com.khm.snippets.core.sync.app

import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.StoreSyncDelegate
import com.khm.snippets.core.sync.engine.SyncEngine
import java.util.UUID

/**
 * The deletions the user has asked for and no journal holds yet, for as long as the process
 * lives (`pendingUserDeletionIntents` in `SyncCoordinator.swift`). It outlives every engine: a
 * snippet deleted while sync is off, or while the provider changes, keeps its mark.
 *
 * Told under the store's lock, and read by the bridge under the same lock, so a reading of the
 * library always comes with exactly the deletions that made it. Thread-safe.
 */
class DeletionLedger {
    private val ids = HashSet<UUID>()
    private var engine: SyncEngine? = null

    val pending: Set<UUID> get() = synchronized(ids) { ids.toSet() }

    fun note(deleted: Set<UUID>): Unit = synchronized(ids) {
        ids.addAll(deleted)
        engine?.noteUserDeletions(deleted)
    }

    fun cancel(restored: Set<UUID>): Unit = synchronized(ids) {
        ids.removeAll(restored)
        engine?.cancelUserDeletions(restored)
    }

    /** A journal has them now. */
    fun consumed(taken: Set<UUID>): Unit = synchronized(ids) { ids.removeAll(taken) }

    /** From now on [next] hears of every deletion, beginning with those that are pending. */
    fun attach(next: SyncEngine): Unit = synchronized(ids) {
        engine = next
        next.noteUserDeletions(ids.toSet())
    }

    fun detach(): Unit = synchronized(ids) { engine = null }
}

/**
 * What the store tells sync. The store needs it before there is a coordinator, which sets
 * [onChange] later.
 */
class StoreChangeListener(
    private val ledger: DeletionLedger,
    /** Runs under the store's lock: it must return at once and not call the store. */
    @Volatile var onChange: (ChangeOrigin) -> Unit = {},
) : StoreSyncDelegate {
    override fun libraryDidChange(origin: ChangeOrigin) = onChange(origin)
    override fun userDidDeleteSnippets(ids: Set<UUID>) = ledger.note(ids)
    override fun userDidRestoreSnippets(ids: Set<UUID>) = ledger.cancel(ids)
}
