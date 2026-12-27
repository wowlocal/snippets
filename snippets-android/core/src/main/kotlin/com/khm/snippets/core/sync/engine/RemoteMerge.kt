package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.hashOrNull
import com.khm.snippets.core.sync.journal.isOfVault
import com.khm.snippets.core.sync.journal.sameExceptSeal
import com.khm.snippets.core.sync.journal.sameVersion
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * The three-way merge of one fetched batch with the library (the middle of
 * `SyncEngine.performRound`). Pure; it runs before the deletion guard, so the guard judges
 * what would be applied and not what arrived.
 */
internal class RemoteMerge private constructor(
    /** What the library has to take, sorted by id: every fetched record merged, and the conflict copies they made. */
    val merged: List<SyncEnvelope>,
    /** The edges to stage before any of this reaches the library. */
    val stages: List<Stage>,
    /** The ancestor each fetched record was merged against. */
    val ancestors: Map<UUID, SyncEnvelope>,
    /** Those of [merged] that are exactly what was fetched. */
    val arrivals: Set<UUID>,
    /** Fetched records that were not merged, because the result could not be sent. They wait like one that cannot be read. */
    val held: Map<UUID, SyncHoldReason>,
) {
    /** A survivor and the copies of the losing bodies it replaced, or carries sealed. */
    class Stage(
        val source: SyncEnvelope,
        val copies: List<SyncEnvelope>,
        /** What this device had, and goes on having when it cannot file [source]. */
        private val replaced: SyncEnvelope?,
    ) {
        /**
         * The edge to write down before the library changes, or `null` for none.
         *
         * An edge holds the record back until every losing version in it was sealed as a copy.
         * So it may only have those that this device can seal. If it cannot file [source], both
         * sides of the merge stay where they are, here and on the backend, and the next round
         * merges them again; nothing has to be kept. The exception is a losing version that
         * [fetched] itself carries, of the vault of this device, which is only locked: whoever
         * takes it off next may not have published its copy.
         */
        fun edge(isApplicable: Boolean, vaultKeyId: String?, fetched: SyncEnvelope?): SyncJournal.Edge? {
            if (isApplicable) return SyncJournal.Edge(source, copies)
            val losing = source.x.filterKeys(ConflictCopies::isContentConflictV1Extension)
            val kept = losing.filter { (key, value) -> fetched?.x?.containsKey(key) == true && isOfVault(value, vaultKeyId) }
            return when {
                kept.isNotEmpty() -> SyncJournal.Edge(source.copy(x = source.x - (losing.keys - kept.keys)), copies)
                copies.isNotEmpty() && replaced != null -> SyncJournal.Edge(replaced, copies)
                else -> null
            }
        }
    }

    companion object {

        /**
         * @param incoming the last readable generation of each fetched record, in feed order.
         * @param offeredThisRound what this round submitted, by id.
         * @throws SafetyStop when conflict data is malformed, or something unrelated is on the
         *   reserved id of a conflict copy. Nothing may be applied then.
         */
        fun of(
            incoming: List<SyncEnvelope>,
            library: Map<UUID, SyncEnvelope>,
            journal: SyncJournal,
            confirmed: SyncBase,
            offeredThisRound: Map<UUID, SyncEnvelope>,
            deviceId: String,
            supportsSecureCopies: Boolean,
        ): RemoteMerge {
            val fetched = incoming.associateBy { it.id }
            checkReservedIds(fetched, library, journal, confirmed)

            // The library holds live records only. Deletions, and a clock that was raised
            // above an older value, are in the journal.
            val local = HashMap(library)
            for (id in fetched.keys) journal.entry(id)?.let { local[id] = it.desired }

            // What is fetched comes without the losing versions that are preserved. An offer that an
            // earlier version of this app made with one inside is recognised only in the same form.
            fun offered(id: UUID) = offeredThisRound[id]?.let { graph(SyncHaltCode.CONFLICT_MALFORMED) { withoutPreserved(it, journal, confirmed, fetched.keys) } }

            val merged = HashMap<UUID, SyncEnvelope>()
            val ancestors = HashMap<UUID, SyncEnvelope>()
            val pristineCopies = HashMap<UUID, SyncEnvelope>()
            val stages = ArrayList<Stage>()
            val held = HashMap<UUID, SyncHoldReason>()
            for (remote in sourcesFirst(incoming, fetched)) {
                // No device of this protocol sends it, but a file in a plain-text library may have grown by hand.
                if (graph(SyncHaltCode.CONFLICT_MALFORMED) { ConflictCopies.exceedsWireBudget(remote) }) {
                    held[remote.id] = SyncHoldReason.RECORD_TOO_LARGE
                    continue
                }
                // A copy made just now is the ancestor of whatever this record has become
                // elsewhere, not a rival of it.
                val here = local[remote.id]
                val known = here?.takeIf { isDeletedKnowingly(it, remote, journal.entry(remote.id), deviceId) }
                    ?: journal.mergeAncestor(remote, confirmed, offered(remote.id), here) ?: pristineCopies[remote.id]
                // Another device has sealed the same copy for itself. Nobody has changed anything, so
                // the deletion the user made here stands. (Swift takes the other seal for an edit.)
                val ancestor = if (sameExceptSeal(known, remote)) remote else known
                ancestor?.let { ancestors[remote.id] = it }
                val outcome = graph(SyncHaltCode.CONFLICT_MALFORMED) {
                    if (isUntouched(here, ancestor, remote) || sameExceptSeal(here, remote)) {
                        ConflictCopies.validateContentConflictExtensions(remote)
                        EnvelopeMerge.Outcome(remote, emptyList())
                    } else {
                        val isDeletion = remote.deleted || here?.deleted == true
                        if (isDeletion) mergeDeletion(ancestor, here, remote, journal, confirmed, fetched.keys) else mergeOfAnySize(ancestor, here, remote)
                    }
                }
                val survivor = outcome?.survivor?.let { if (isWaitingCopyWithOtherDates(here, it, ancestor, remote, journal)) here else it }
                if (survivor == null || preservesForNothing(outcome, remote)) {
                    held[remote.id] = if (isTooLargeToSend(here)) SyncHoldReason.RECORD_TOO_LARGE else SyncHoldReason.CONFLICT_TOO_LARGE
                    continue
                }
                merged[survivor.id] = survivor
                local[survivor.id] = survivor

                val copies = ArrayList<SyncEnvelope>()
                for (copy in outcome.conflictCopies) {
                    val arrived = fetched[copy.id]
                    // Merged on its own turn, which comes after its source's.
                    if (arrived != null) pristineCopies[copy.id] = copy
                    // The same losing version was filed before, and its copy has been deleted
                    // since: here, or on another device. (Swift makes it again, or stops when
                    // the deletion arrives with this batch.)
                    if (arrived?.deleted == true) continue
                    val isDeletedHere = (journal.entry(copy.id)?.desired ?: confirmed.envelope(copy.id))?.deleted == true
                    if (arrived == null && isDeletedHere && copy.id !in library) continue

                    copies.add(copy)
                    val occupant = arrived ?: local[copy.id]?.takeUnless { it.deleted }
                    if (occupant != null && !ConflictCopies.isMatchingPlainConflictCopy(occupant, copy)) {
                        throw SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.CONFLICT_COPY_COLLISION)
                    }
                    when {
                        arrived != null -> Unit
                        // The user may have changed it already. That is not undone.
                        occupant != null -> merged[copy.id] = occupant
                        else -> {
                            merged[copy.id] = copy
                            local[copy.id] = copy
                        }
                    }
                }
                val carriesSealed = supportsSecureCopies &&
                    graph(SyncHaltCode.CONFLICT_MALFORMED) { ConflictCopies.secureContentConflictVariants(survivor) }.isNotEmpty()
                if (copies.isNotEmpty() || carriesSealed) stages.add(Stage(survivor, copies, here))
            }
            val arrivals = fetched.values.filter { sameVersion(it, merged[it.id]) }.mapTo(HashSet()) { it.id }
            return RemoteMerge(merged.values.sortedWith(byId), stages, ancestors, arrivals, held)
        }

        /** `null` when the losing version of the merge fits into no record. */
        private fun mergeOfAnySize(ancestor: SyncEnvelope?, here: SyncEnvelope?, remote: SyncEnvelope): EnvelopeMerge.Outcome? = try {
            EnvelopeMerge.mergeOfAnySize(ancestor, here, remote)
        } catch (_: MergeFailure.ConflictTooLarge) {
            null
        }

        /**
         * Whether [survivor] is [here] with a date of its unchanged [ancestor]: the earlier
         * creation, or the later change.
         *
         * What became of a conflict copy since waits for the source, and meanwhile its first
         * version can come by in every round. The dates of a snippet that has gone into the vault
         * are rounded differently there, so the library never keeps the merged ones: each time it
         * was written again and got a new clock.
         */
        private fun isWaitingCopyWithOtherDates(
            here: SyncEnvelope?,
            survivor: SyncEnvelope,
            ancestor: SyncEnvelope?,
            remote: SyncEnvelope,
            journal: SyncJournal,
        ): Boolean {
            val dated = here?.fields ?: return false
            val fields = survivor.fields ?: return false
            if (remote.id !in journal.copyOwners || !sameVersion(ancestor, remote)) return false
            if (fields.createdAt == dated.createdAt && fields.updatedAt == dated.updatedAt) return false
            val withDatesHere = SyncEnvelope(
                survivor.id, survivor.hlc, survivor.origin, survivor.secure, survivor.deleted,
                fields.copy(createdAt = dated.createdAt, updatedAt = dated.updatedAt), survivor.x, survivor.schemaVersion,
            )
            return sameVersion(withDatesHere, here)
        }

        /**
         * Whether the merge splits off a version of [remote] for the sake of a survivor that is
         * too large to go out. The backend would go on having that version in its place, and
         * every later one as well, each with a copy beside it. So nothing is merged until this
         * device's side is smaller. A survivor without a losing version is only filed here.
         */
        private fun preservesForNothing(outcome: EnvelopeMerge.Outcome, remote: SyncEnvelope): Boolean {
            val survivor = outcome.survivor ?: return false
            val splits = outcome.conflictCopies.isNotEmpty() ||
                survivor.x.keys.any { ConflictCopies.isContentConflictV1Extension(it) && it !in remote.x }
            return splits && isTooLargeToSend(survivor)
        }

        /** Whether [envelope] is over the wire budget also after its losing versions got records of their own. */
        fun isTooLargeToSend(envelope: SyncEnvelope?): Boolean =
            envelope != null && ConflictCopies.exceedsWireBudget(ConflictCopies.withoutSecureVariants(envelope))

        /**
         * An id derived from a losing version belongs to its copy for good, also after the edge
         * is gone. A live record there without the same provenance would otherwise inherit it in
         * the merge.
         */
        private fun checkReservedIds(
            fetched: Map<UUID, SyncEnvelope>,
            library: Map<UUID, SyncEnvelope>,
            journal: SyncJournal,
            confirmed: SyncBase,
        ) = graph(SyncHaltCode.CONFLICT_COPY_COLLISION) {
            journal.validateDependencyOccupants(fetched)
            for (remote in fetched.values) {
                if (remote.deleted) continue
                for (known in arrayOf(library[remote.id], journal.entry(remote.id)?.desired, confirmed.envelope(remote.id))) {
                    if (known != null && ConflictCopies.hasValidConflictCopyIdentity(known) &&
                        !ConflictCopies.isMatchingPlainConflictCopy(remote, known)
                    ) {
                        throw MergeFailure.MalformedContentConflict()
                    }
                }
            }
        }

        /**
         * Whether [remote] simply replaces what is [here]: a newer version of a record nobody
         * touched on this device.
         *
         * Swift merges here too, and the merge takes the later `updatedAt` of the two. After an
         * edit on a device whose clock is behind, that is the older version's, so the result is
         * a version nobody made. It is sent as this device's change, and wins over a deletion
         * the user makes meanwhile. The clocks do not matter: the backend took the version in
         * exchange for the one that is here, so it came later. A version that lost a member of `x` is still merged: an
         * older build may not have known it.
         */
        private fun isUntouched(here: SyncEnvelope?, ancestor: SyncEnvelope?, remote: SyncEnvelope): Boolean {
            if (here == null || here.deleted || remote.deleted || !sameVersion(here, ancestor)) return false
            return here.x.keys.all { it in remote.x || (!remote.secure && it in VAULT_MEMBERS) }
        }

        /**
         * Whether [remote] is the deletion of exactly the version that is [here], as the user
         * who deleted it left it on record.
         *
         * This device may not know that the other one ever saw that version: it was sent, the
         * reply got lost, and the deletion came before the next round. Swift takes it for an
         * unsent edit then, and brings the snippet back.
         *
         * Not so for a deletion of this device itself: being unknown to the journal it is an
         * old one, and the snippet is here because the user has taken it back since. Nor for a
         * library that was recovered from a copy, whose records count as they are.
         */
        private fun isDeletedKnowingly(here: SyncEnvelope, remote: SyncEnvelope, entry: SyncJournal.Entry?, deviceId: String): Boolean {
            if (!remote.deleted || here.deleted || remote.origin == deviceId || entry?.reviewedLocalSnapshotKnown == true) return false
            if (ConflictCopies.hasUnresolvedContentConflict(here)) return false
            val named = remote.userInitiatedDeletionAncestorHashes
            return named.isNotEmpty() && hashOrNull(here) in named
        }

        /**
         * The merge when one side is deleted. A deletion must not take the only copy of a losing
         * version with it, and the merge refuses one that would. A losing version that is
         * preserved does not count, on any side. (Swift stops for good when the user deletes a
         * record that had such a one attached again.)
         */
        private fun mergeDeletion(
            ancestor: SyncEnvelope?,
            here: SyncEnvelope?,
            remote: SyncEnvelope,
            journal: SyncJournal,
            confirmed: SyncBase,
            fetched: Set<UUID>,
        ): EnvelopeMerge.Outcome {
            fun SyncEnvelope.settled() = withoutPreserved(this, journal, confirmed, fetched)
            return EnvelopeMerge.mergeOfAnySize(ancestor?.settled(), here?.settled(), remote.settled())
        }

        /**
         * [envelope] without the losing versions the backend has as records of their own.
         *
         * No device of this app publishes a record with a losing version inside. Shipping Swift
         * devices do, also long after its copy was made, and attach it again to a version somebody
         * else has cleaned. Taken seriously, each time costs a round of cleaning and publishing,
         * which the next Swift round answers in the same way.
         *
         * @param fetched the ids of what came with it: also a copy that this device cannot file
         *   yet is on the backend.
         */
        @Throws(MergeFailure::class)
        fun withoutPreserved(
            envelope: SyncEnvelope,
            journal: SyncJournal,
            confirmed: SyncBase,
            fetched: Set<UUID> = emptySet(),
        ): SyncEnvelope {
            if (envelope.deleted) return envelope
            val preserved = ConflictCopies.secureContentConflictVariants(envelope).filter { variant ->
                variant.copyId in fetched || confirmed.envelope(variant.copyId) != null ||
                    journal.dependency(envelope.id)?.requirements?.get(variant.fingerprint)?.isAccepted == true
            }
            return if (preserved.isEmpty()) envelope else envelope.copy(x = envelope.x - preserved.mapTo(HashSet()) { it.extensionKey })
        }

        private val VAULT_MEMBERS = setOf(SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY)

        /** [incoming] in its order, except that a conflict copy comes after the record it is a copy of. */
        private fun sourcesFirst(incoming: List<SyncEnvelope>, fetched: Map<UUID, SyncEnvelope>): List<SyncEnvelope> {
            val ordered = LinkedHashMap<UUID, SyncEnvelope>()
            fun add(envelope: SyncEnvelope) {
                if (envelope.id in ordered) return
                // Ends: a copy's id is a hash of its source's, so no chain leads back to its start.
                if (ConflictCopies.hasValidConflictCopyIdentity(envelope)) {
                    ConflictCopies.conflictCopyProvenance(envelope)?.let { fetched[it.sourceId] }?.let(::add)
                }
                ordered[envelope.id] = envelope
            }
            incoming.forEach(::add)
            return ordered.values.toList()
        }

        val byId: Comparator<SyncEnvelope> = Comparator { first, second -> ConflictCopies.idOrder.compare(first.id, second.id) }
    }
}
