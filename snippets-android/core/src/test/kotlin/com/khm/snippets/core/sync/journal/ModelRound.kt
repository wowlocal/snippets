package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.state.SimulatedCrash
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

// A small stand-in for the engine, so that the journal can be tested in the order of calls
// it is made for, before `core.sync.engine` exists.

/** A backend with a change feed and per-record compare-and-swap. */
internal class ModelBackend {
    class Stored(val envelope: SyncEnvelope, val version: SyncRecordVersion, val sequence: Int)

    private val records = LinkedHashMap<UUID, Stored>()
    var sequence = 0
        private set

    val envelopes: Map<UUID, SyncEnvelope> get() = records.mapValues { it.value.envelope }
    val live: Map<UUID, SyncEnvelope> get() = envelopes.filterValues { !it.deleted }

    operator fun get(id: UUID): Stored? = records[id]

    /** Stores [envelope] when [expected] is the current version, or returns what is there. */
    fun submit(envelope: SyncEnvelope, expected: SyncRecordVersion?): Stored? {
        val existing = records[envelope.id]
        if (existing?.version != expected) return existing ?: Stored(envelope, version("gone"), 0)
        write(envelope)
        return null
    }

    /** An unconditional write, by a client outside the model. */
    fun write(envelope: SyncEnvelope): SyncRecordVersion {
        sequence += 1
        records[envelope.id] = Stored(envelope, version("memory-$sequence"), sequence)
        return records.getValue(envelope.id).version
    }

    fun since(position: Int): List<Stored> = records.values.filter { it.sequence > position }.sortedBy { it.sequence }
}

/** What goes wrong in one round. */
internal class RoundFaults(
    /** Die at the n-th durable step (journal, base or library write), counted from 1 … */
    val crashAt: Int? = null,
    /** … after it took effect, or just before. */
    val crashAfter: Boolean = false,
    /** The backend commits and the reply never arrives. */
    val loseReply: Boolean = false,
    /** Accept only the first n records and refuse the rest for now. */
    val acceptAtMost: Int = Int.MAX_VALUE,
    /** Runs while the submit is awaited: the user goes on typing. */
    val whileAwaiting: () -> Unit = {},
)

/**
 * One device: a library, and `SyncEngine.performRound` reduced to what touches the journal,
 * the base and the library, in the engine's order. Journal and base exist twice, durable
 * and in memory, and only the durable ones survive a [SimulatedCrash]; the journal goes
 * through its codec on the way.
 */
internal class ModelDevice(val name: String, var backend: ModelBackend, private val seal: (Int) -> String = { "$name-$it" }) {

    /** The primary library: complete live envelopes. */
    val library = HashMap<UUID, SyncEnvelope>()

    /** The projection sidecar: the envelopes the library had when it was last read or written by sync. */
    private val sidecar = HashMap<UUID, SyncEnvelope>()

    /**
     * Reads the library as the projection does. A record the sidecar does not know (an
     * edit, an Undo, a restored file) gets a clock above what the journal and base know.
     */
    private fun read(): Map<UUID, SyncEnvelope> {
        val knowledge = journal.projectionKnowledge(base)
        for ((id, envelope) in library) {
            val known = knowledge.envelope(id) ?: continue
            if (sidecar[id] === envelope || sameVersion(envelope, known) || envelope.hlc > known.hlc) continue
            library[id] = envelope.copy(hlc = Hlc.of(known.hlc.wallMs + 1, 0, name), origin = name)
        }
        sidecar.clear()
        sidecar.putAll(library)
        return HashMap(library)
    }

    /** The vault's receipts: copy id to the hash of the installed copy. */
    val receipts = HashMap<UUID, String>()

    var journal: SyncJournal = SyncJournal.EMPTY
        private set
    var base: SyncBase = SyncBase(journalEstablished = true)
        private set
    private var durableJournal = SyncJournalCodec.encode(journal)
    private var durableBase = base

    /** Delete actions waiting for a durable tombstone. Lost with the process. */
    val deletionIntents = HashSet<UUID>()

    /** Every submit, in order: what was sent, and whether the backend took it. */
    val submissions = ArrayList<Pair<SyncEnvelope, Boolean>>()

    /** Called after an edge became durable, with its source and the ids of its copies. */
    var onStaged: (UUID, Set<UUID>) -> Unit = { _, _ -> }
    var beforeSubmit: (List<SyncEnvelope>) -> Unit = {}

    /**
     * Called with a remote value that from now on counts as this device's own change, so
     * that a deletion of it elsewhere loses: the survivor of a sealed conflict while it
     * carries the losing body, everything applied by a round that died before the base
     * recorded it, and what a round got accepted and died before it learned so. All are
     * how the merge and the engine work; the journal has no say.
     */
    var onAdopted: (SyncEnvelope) -> Unit = {}
    private var unrecorded: List<SyncEnvelope> = emptyList()

    /** Called when a first or full fetch died between library and base: its values have no ancestor then. */
    var onAncestryLost: () -> Unit = {}
    private var isApplying = false

    /** What a failure report shows of the rounds. */
    var trace: (String) -> Unit = {}

    private var nowMs = 1_000_000L
    private var sealings = 0
    private var steps = 0
    private var faults = RoundFaults()

    fun now(): Double {
        nowMs += 7
        return AppleTime.fromUnixMillis(nowMs)
    }

    private fun durably(write: () -> Unit) {
        steps += 1
        if (faults.crashAt == steps && !faults.crashAfter) throw SimulatedCrash()
        write()
        if (faults.crashAt == steps) throw SimulatedCrash()
    }

    private fun persist(candidate: SyncJournal) {
        if (candidate == journal) return
        val bytes = SyncJournalCodec.encode(candidate)
        durably { durableJournal = bytes }
        journal = candidate
        receipts.keys.retainAll(journal.activeConflictPrerequisiteCopyIds)
    }

    private fun persist(candidate: SyncBase) {
        if (candidate == base) return
        durably { durableBase = candidate }
        base = candidate
    }

    fun restart() {
        unrecorded.filterNot { it.deleted }.forEach(onAdopted)
        if (isApplying && base.cursor == null) onAncestryLost()
        isApplying = false
        unrecorded = emptyList()
        journal = SyncJournalCodec.decode(durableJournal)
        base = durableBase
        deletionIntents.clear()
        faults = RoundFaults()
    }

    /** One round. A crash is restarted from; returns whether the round came to its end. */
    fun sync(with: RoundFaults = RoundFaults()): Boolean {
        faults = with
        steps = 0
        return try {
            perform()
            true
        } catch (_: SimulatedCrash) {
            restart()
            false
        } finally {
            faults = RoundFaults()
        }
    }

    private fun reread(from: SyncJournal, accepted: Set<UUID> = emptySet(), deletions: Set<UUID> = emptySet()): SyncJournal =
        read().let { from.reconcileDependencies(it, base, accepted).reconcile(it, base, name, now(), deletions) }

    private fun perform() {
        if (base.requiresNonDestructiveLibraryMerge) mergeReviewedLibrary()
        installOwedCopies()

        val deletions = deletionIntents.toSet()
        persist(reread(journal.rebaseIdenticalSourceOffers(base).recoverAcceptedPrerequisiteOffers(base), deletions = deletions))
        deletionIntents.removeAll(deletions)

        val resolutions = journal.carrierResolutions(read())
        if (resolutions.isNotEmpty()) {
            persist(journal.beginCarrierResolutions(resolutions))
            durably {
                for (resolution in resolutions) {
                    val latest = library[resolution.sourceId] ?: continue
                    ConflictCopies.resolvingContentConflicts(latest, resolution.expected)?.let { library[it.id] = it }
                }
            }
            persist(reread(journal))
        }

        // Push.
        val fullResync = base.cursor == null
        val offeredThisRound = HashMap<UUID, SyncEnvelope>()
        val refused = HashSet<UUID>()
        val conflicts = ArrayList<ModelBackend.Stored>()
        val pending = journal.pending(base)
        if (pending.isNotEmpty()) {
            persist(journal.markOffered(pending, base))
            pending.associateByTo(offeredThisRound) { it.id }
            beforeSubmit(pending)
            val accepted = LinkedHashMap<UUID, SyncBase.Confirmation>()
            for ((index, envelope) in pending.withIndex()) {
                val offer = checkNotNull(journal.offeredSnapshot(envelope)) { "a pending envelope lost its offer" }
                if (index >= faults.acceptAtMost) {
                    refused.add(envelope.id)
                    continue
                }
                val existing = backend.submit(envelope, offer.recordVersion)
                submissions.add(envelope to (existing == null))
                trace("  submits ${brief(envelope)}: ${if (existing == null) "accepted" else "conflict with ${brief(existing.envelope)}"}")
                if (existing == null) {
                    accepted[envelope.id] = SyncBase.Confirmation(envelope, backend[envelope.id]!!.version)
                } else {
                    refused.add(envelope.id)
                    if (existing.sequence > 0) conflicts.add(existing)
                }
            }
            unrecorded = accepted.values.map { it.envelope }
            if (faults.loseReply) throw SimulatedCrash()
            if (accepted.isNotEmpty()) {
                persist(base.recordingConfirmed(accepted.values))
                unrecorded = emptyList()
                persist(journal.acknowledge(accepted.keys, base))
                faults.whileAwaiting()
                persist(reread(journal, accepted.keys))
            } else {
                faults.whileAwaiting()
            }
        }

        // Fetch: only the last generation of an id counts.
        val position = base.cursor?.rawValue?.toInt() ?: 0
        val incoming = LinkedHashMap<UUID, ModelBackend.Stored>()
        for (stored in conflicts + backend.since(position)) incoming.apply { remove(stored.envelope.id) }[stored.envelope.id] = stored
        val cursor = SyncCursor(backend.sequence.toString())
        persist(reread(journal))
        if (incoming.isEmpty()) {
            if (!fullResync) persist(journal.reject(refused))
            persist(base.adoptingCursor(cursor, null))
            return
        }
        apply(incoming, offeredThisRound)

        persist(base.recordingConfirmed(incoming.values.map { SyncBase.Confirmation(it.envelope, it.version) }))
        isApplying = false
        // Until the journal has seen a new copy in the library, its deletion is not believed.
        unrecorded = unrecorded.filter(ConflictCopies::hasValidConflictCopyIdentity)
        val resolved = journal.acknowledge(incoming.keys, base).reject(if (fullResync) refused.intersect(incoming.keys) else refused)
        persist(reread(resolved))
        unrecorded = emptyList()
        persist(base.adoptingCursor(cursor, null))
    }

    private fun apply(incoming: Map<UUID, ModelBackend.Stored>, offeredThisRound: Map<UUID, SyncEnvelope>) {
        journal.validateDependencyOccupants(incoming.mapValues { it.value.envelope })
        val library = read()
        val reserved = library.values + journal.entries.values.map { it.desired } + base.envelopes.values
        for (copy in reserved.filter(ConflictCopies::hasValidConflictCopyIdentity)) {
            val remote = incoming[copy.id]?.envelope ?: continue
            if (!remote.deleted && !ConflictCopies.isMatchingPlainConflictCopy(remote, copy)) throw MergeFailure.MalformedContentConflict()
        }

        val local = HashMap(library)
        for (id in incoming.keys) journal.entry(id)?.let { local[id] = it.desired }
        val merged = LinkedHashMap<UUID, SyncEnvelope>()
        var staged = journal
        val edges = HashMap<UUID, Set<UUID>>()
        for ((id, stored) in incoming) {
            val remote = stored.envelope
            val ancestor = journal.mergeAncestor(remote, base, offeredThisRound[id])
            val outcome = EnvelopeMerge.merge(ancestor, local[id], remote)
            val survivor = outcome.survivor ?: continue
            trace(
                "  merges ${brief(ancestor)} / ${brief(local[id])} / ${brief(remote)} -> ${brief(survivor)}" +
                    outcome.conflictCopies.joinToString("") { " + copy ${brief(it)}" },
            )
            merged[id] = survivor
            local[id] = survivor
            val variants = ConflictCopies.secureContentConflictVariants(survivor)
            if (variants.isNotEmpty() || outcome.conflictCopies.isNotEmpty()) {
                staged = staged.stageConflictDependency(survivor, outcome.conflictCopies)
                edges[id] = (variants.map { it.copyId } + outcome.conflictCopies.map { it.id }).toSet()
            }
            for (copy in outcome.conflictCopies) {
                val fetched = incoming[copy.id]?.envelope
                val existing = local[copy.id]
                for (occupant in listOfNotNull(fetched ?: existing)) {
                    if (!ConflictCopies.isMatchingPlainConflictCopy(occupant, copy)) throw MergeFailure.MalformedContentConflict()
                }
                val kept = when {
                    fetched != null -> EnvelopeMerge.merge(copy, existing ?: copy, fetched).also { check(it.conflictCopies.isEmpty()) }.survivor!!
                    else -> existing ?: copy
                }
                merged[copy.id] = kept
                local[copy.id] = kept
            }
        }
        persist(staged)
        for ((source, copies) in edges) onStaged(source, copies)

        // Seal the copies carriers stand for, and freeze exactly those bytes first.
        val variants = merged.values.filter { !it.deleted }.flatMap(ConflictCopies::secureContentConflictVariants)
        var copies = variants.map { sealedCopy(it, seal(++sealings)) }
        if (copies.isNotEmpty()) {
            persist(journal.recordConflictCopyEvidence(copies).holdPostPrerequisiteCopyIntents(library.values))
            copies = journal.frozenConflictCopyEvidence(copies)
        }
        val held = journal.heldConflictCopyIntents(variants.map { it.sourceId }.toSet())
        unrecorded = merged.values.filter { !it.deleted }
        for (envelope in unrecorded) if (ConflictCopies.hasUnresolvedContentConflict(envelope)) onAdopted(envelope)
        isApplying = true
        durably {
            install(copies, held)
            for (envelope in merged.values) if (envelope.deleted) this.library.remove(envelope.id) else this.library[envelope.id] = envelope
            sidecar.clear()
            sidecar.putAll(this.library)
        }
        persist(journal.holdPostPrerequisiteCopyIntents(merged.values))
    }

    /** One library transaction: every copy that is not there yet, then what the user has done to it since. */
    private fun install(copies: List<SyncEnvelope>, held: Map<UUID, SyncEnvelope>) {
        for (copy in copies) {
            if (copy.id !in library && receipts[copy.id] != copy.envelopeHash()) library[copy.id] = copy
            receipts[copy.id] = copy.envelopeHash()
            val later = held[copy.id] ?: continue
            if (later.deleted) library.remove(copy.id) else library[copy.id] = later
        }
    }

    private fun installOwedCopies() {
        val sources = journal.carrierSourcesAwaitingMaterialization
        if (sources.isNotEmpty()) {
            val copies = sources.flatMap(ConflictCopies::secureContentConflictVariants).map { sealedCopy(it, seal(++sealings)) }
            persist(journal.recordConflictCopyEvidence(copies))
        }
        if (!journal.hasFrozenConflictPrerequisitesAwaitingPrimaryCheck) return
        persist(journal.reconcileInstalledConflictPrerequisiteAbsence(read(), receipts, base, name, now()))
        val owed = journal.conflictPrerequisiteRecovery({ it !in library }, receipts)
        if (!owed.isEmpty) durably { install(owed.evidence, owed.heldIntents) }
    }

    // Resets

    /** Another, empty account. */
    fun changeAccount(to: ModelBackend) {
        persist(reread(journal))
        persist(journal.prepareForAccountChange(read(), base, name, now()))
        backend = to
        persist(SyncBase.afterReviewedReset(null, null))
    }

    fun changeTransportKey() {
        persist(reread(journal))
        persist(journal.prepareForTransportRekey(read(), base))
        persist(base.stagingTransportRekey())
    }

    /** The library file was unreadable, and the user accepted [recovered] in its place. */
    fun recoverLibrary(recovered: Map<UUID, SyncEnvelope>, reviewId: UUID) {
        library.clear()
        library.putAll(recovered)
        persist(base.reviewingRecoveredPrimary(recovered, reviewId))
    }

    /** Repair of a distrusted checkpoint, with an intact library. */
    fun repairCheckpoint(reviewId: UUID) {
        val repaired = SyncBase.repairingCheckpoint(base, read(), reviewId)
        val next = journal.reconcileAfterReviewedLocalSnapshot(read(), repaired, name, now())
        persist(repaired)
        persist(next)
    }

    private fun mergeReviewedLibrary() {
        persist(journal.reconcileAfterReviewedLocalSnapshot(read(), base, name, now()))
        val missing = journal.entries.values.map { it.desired }.filter { !it.deleted && it.id !in library }
        if (missing.isNotEmpty()) {
            durably { missing.associateByTo(library) { it.id } }
            persist(journal.markReviewedLocalSnapshot(missing))
        }
        persist(
            read().let { journal.prepareForNonDestructiveLibraryRecovery(it, base, name, now()).markReviewedLocalSnapshot(it.values) },
        )
        persist(SyncBase.afterReviewedReset(null, null))
    }

    // The user

    /** A new version of a record, stamped as the projection does: above the version it replaces. */
    fun write(id: UUID, body: String, secure: Boolean = library[id]?.secure ?: false) {
        val previous = library[id]
        val wall = maxOf(nowMs + 1, (previous?.hlc?.wallMs ?: 0) + 1).also { nowMs = it }
        val kept = (previous?.x ?: emptyMap())
            .filterKeys { it != SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY && it != SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY }
        val title = previous?.fields?.name ?: "Record"
        val keyword = previous?.fields?.keyword ?: ""
        library[id] = if (secure) {
            MergeFixtures.secureEnvelope(
                id, wall, name, sealed = "v1.typed.$body", contentHash = body, vaultKid = SecureConflict.VAULT_KID,
                name = title, keyword = keyword, tags = previous?.fields?.tags ?: emptyList(), x = kept,
            )
        } else {
            MergeFixtures.plainEnvelope(
                id, wall, name, body, name = title, keyword = keyword, tags = previous?.fields?.tags ?: emptyList(), x = kept,
            )
        }
    }

    fun delete(id: UUID, inTheApp: Boolean = true) {
        library.remove(id)
        if (inTheApp) deletionIntents.add(id)
    }

    /** Undo: exactly the bytes that were there. */
    fun restore(envelope: SyncEnvelope) {
        library[envelope.id] = envelope
        deletionIntents.remove(envelope.id)
    }

    /** Whether the journal has nothing left to do. */
    val isSettled: Boolean get() = journal.conflictDependencies.isEmpty() && journal.pending(base).isEmpty()
}

private fun brief(envelope: SyncEnvelope?): String = when {
    envelope == null -> "nothing"
    envelope.deleted -> "${envelope.id.toString().takeLast(4)}:deleted"
    else -> "${envelope.id.toString().takeLast(4)}:${typed(envelope)}" +
        if (ConflictCopies.hasUnresolvedContentConflict(envelope)) "+carrier" else ""
}

/** What the user typed into [envelope]: the body, or the keyed hash that stands for a sealed one. */
internal fun typed(envelope: SyncEnvelope): String =
    if (envelope.secure) envelope.x.getValue(SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY).textOrNull!! else bodyOf(envelope)!!

