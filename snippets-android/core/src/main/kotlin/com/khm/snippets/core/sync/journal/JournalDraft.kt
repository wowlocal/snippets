package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.sync.journal.SyncJournal.ConflictDependency
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictRequirement
import com.khm.snippets.core.sync.journal.SyncJournal.CopyOwner
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * A journal being changed: the working copy inside one operation, never visible outside
 * it. The maps are copied on the first change, so an operation that changes nothing costs
 * nothing and [finish] returns the journal it started from.
 */
internal class JournalDraft(private val original: SyncJournal) {

    private var changedEntries: HashMap<UUID, Entry>? = null
    private var changedDependencies: HashMap<UUID, ConflictDependency>? = null
    private var knownOwners: Map<UUID, CopyOwner>? = null

    var reviewedRecoveryFingerprint: String? = original.reviewedRecoveryFingerprint

    var arrivals: Map<UUID, SyncEnvelope> = original.arrivals

    /** A live view. Take a copy of the keys before changing entries in a loop. */
    val entries: Map<UUID, Entry> get() = changedEntries ?: original.entries

    val dependencies: Map<UUID, ConflictDependency> get() = changedDependencies ?: original.conflictDependencies

    fun put(id: UUID, entry: Entry) {
        if (entries[id] === entry) return
        val target = changedEntries ?: HashMap(original.entries).also { changedEntries = it }
        target[id] = entry
    }

    fun remove(id: UUID) {
        if (!entries.containsKey(id)) return
        val target = changedEntries ?: HashMap(original.entries).also { changedEntries = it }
        target.remove(id)
    }

    /** Replaces every entry by the result of [transform], dropping those it returns `null` for. */
    inline fun transformEntries(transform: (Entry) -> Entry?) {
        for (id in entries.keys.toList()) {
            val changed = transform(entries.getValue(id))
            if (changed == null) remove(id) else put(id, changed)
        }
    }

    fun put(sourceId: UUID, dependency: ConflictDependency) {
        val existing = dependencies[sourceId]
        if (existing === dependency) return
        if (existing == null || existing.requirements.keys != dependency.requirements.keys) knownOwners = null
        val target = changedDependencies ?: HashMap(original.conflictDependencies).also { changedDependencies = it }
        target[sourceId] = dependency
    }

    fun removeDependency(sourceId: UUID) {
        if (!dependencies.containsKey(sourceId)) return
        knownOwners = null
        val target = changedDependencies ?: HashMap(original.conflictDependencies).also { changedDependencies = it }
        target.remove(sourceId)
    }

    fun put(owner: CopyOwner, requirement: ConflictRequirement) {
        val dependency = dependencies.getValue(owner.sourceId)
        put(owner.sourceId, dependency.with(requirements = dependency.requirements + (owner.fingerprint to requirement)))
    }

    /** Which edge reserves [copyId], or `null`. */
    fun ownerOf(copyId: UUID): CopyOwner? {
        if (dependencies.isEmpty()) return null
        val owners = knownOwners
            ?: (if (changedDependencies == null) original.copyOwners else SyncJournal.copyOwners(dependencies))
                .also { knownOwners = it }
        return owners[copyId]
    }

    fun requirement(owner: CopyOwner): ConflictRequirement =
        dependencies.getValue(owner.sourceId).requirements.getValue(owner.fingerprint)

    fun requirementFor(copyId: UUID): ConflictRequirement? = ownerOf(copyId)?.let(::requirement)

    fun finish(): SyncJournal {
        if (changedEntries == null && changedDependencies == null &&
            reviewedRecoveryFingerprint == original.reviewedRecoveryFingerprint && arrivals === original.arrivals
        ) {
            return original
        }
        return SyncJournal.of(entries, dependencies, reviewedRecoveryFingerprint, arrivals)
    }
}
