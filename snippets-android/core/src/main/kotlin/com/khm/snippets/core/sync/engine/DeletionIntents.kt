package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * Deletions the user asked for, until the journal holds them. They are not on disk: losing
 * them only costs a deletion its mark, and then another device may ask before it follows.
 *
 * Thread-safe.
 */
internal class DeletionIntents(private val events: SyncEngineEvents) {

    private val ids = HashSet<UUID>()

    val noted: Set<UUID> get() = synchronized(ids) { ids.toSet() }

    fun note(added: Set<UUID>) {
        synchronized(ids) { ids.addAll(added) }
    }

    fun cancel(removed: Set<UUID>) {
        synchronized(ids) { ids.removeAll(removed) }
    }

    /**
     * Forgets those of [seen], the ones the reconcile of [current] knew, that [journal] now
     * holds with their mark or has no deletion for. One whose record the journal still keeps
     * alive waits for the round that can delete it.
     */
    fun consume(seen: Set<UUID>, current: Map<UUID, SyncEnvelope>, journal: SyncJournal) {
        val consumed = synchronized(ids) {
            seen.filterTo(HashSet()) { id ->
                val desired = journal.entry(id)?.desired
                id in ids && (id in current || desired == null || desired.carriesUserInitiatedDeletion)
            }.also { ids.removeAll(it) }
        }
        if (consumed.isNotEmpty()) events.userDeletionIntentsConsumed(consumed)
    }
}
