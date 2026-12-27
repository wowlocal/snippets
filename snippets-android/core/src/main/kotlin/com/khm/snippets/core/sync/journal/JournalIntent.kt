package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.sync.journal.SyncJournal.Seen
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

// The desired/offered life of one record, and what of it is published. The operations are
// documented where they are public, in `SyncJournal`.

internal fun JournalDraft.reconcileIntent(
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    deviceId: String,
    now: Double,
    userInitiatedDeletionIds: Set<UUID>,
) {
    // An arrival is one only while the library holds exactly that. If the user has changed or
    // deleted it, or it never got there, then the same text later is something the user did.
    if (arrivals.any { (id, arrival) -> current[id]?.let { samePayload(arrival, it) } != true }) {
        arrivals = arrivals.filter { (id, arrival) -> current[id]?.let { samePayload(arrival, it) } == true }
    }
    // Each record is decided on its own, so the order of the ids does not matter.
    val known = entries.keys.toHashSet()
    val step = { id: UUID -> reconcileRecord(id, current[id], confirmed.envelope(id), deviceId, now, id in userInitiatedDeletionIds) }
    for (id in current.keys) step(id)
    for (id in confirmed.envelopes.keys) if (id !in current) step(id)
    for (id in known) if (id !in current && confirmed.envelope(id) == null) step(id)
    fun visited(id: UUID) = id in current || id in known || confirmed.envelope(id) != null
    for ((sourceId, dependency) in dependencies) {
        if (!visited(sourceId)) step(sourceId)
        // A copy that is a source itself is visited twice at most, and the second time changes nothing.
        for (requirement in dependency.requirements.values) if (!visited(requirement.copyId)) step(requirement.copyId)
    }
}

/**
 * An arrival that was in the library and is something else now, or gone, was edited or deleted
 * by the user, who saw it. The base does not know that version yet, so the entry keeps it
 * ([Entry.seen]). One that never got there is not in [lastSeen]; the user has changed something
 * older then, and has not seen it.
 */
internal fun JournalDraft.noteChangedArrivals(
    current: Map<UUID, SyncEnvelope>,
    lastSeen: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    deviceId: String,
    now: Double,
) {
    fun isIn(library: Map<UUID, SyncEnvelope>, arrival: SyncEnvelope) = library[arrival.id]?.let { samePayload(arrival, it) } == true
    for ((id, arrival) in arrivals) {
        if (isIn(current, arrival) || !isIn(lastSeen, arrival)) continue
        val known = confirmed.envelope(id)
        val seen = Seen(arrival, known?.let { hashOrNull(it) ?: continue })
        put(
            id,
            entries[id]?.let { it.with(desired = arrival, generation = nextGeneration(it.generation), seen = seen) }
                ?: Entry(arrival, offered = null, generation = 1, seen = seen),
        )
        arrivals = arrivals - id
        reconcileRecord(id, current[id], known, deviceId, now, isUserInitiatedDeletion = false)
    }
}

private fun JournalDraft.reconcileRecord(
    id: UUID,
    local: SyncEnvelope?,
    confirmed: SyncEnvelope?,
    deviceId: String,
    now: Double,
    isUserInitiatedDeletion: Boolean,
) {
    val previous = entries[id]?.let { entry ->
        // The base has moved: it knows as much, or more.
        if (entry.seen != null && entry.knownVersion(confirmed) !== entry.seen.version) entry.with(seen = null) else entry
    }
    // The base became durable and the process died before the journal was acknowledged:
    // the base is enough proof to finish the acknowledgement now.
    val offered = previous?.offered?.takeUnless { sameVersion(it.envelope, confirmed) }

    var desired = desiredState(id, local, previous, offered, confirmed, deviceId, now)
    if (desired == null) {
        remove(id)
        return
    }

    // The delete action was the user's review. Its tombstone names every live version the
    // action may be removing; one of them recreated later matches none of these.
    if (desired.deleted && isUserInitiatedDeletion && !desired.carriesUserInitiatedDeletion) {
        val removed = listOfNotNull(
            previous?.desired, offered?.envelope, confirmed, previous?.reviewedLocalAncestor, previous?.seen?.version,
            dependencyExistenceProof(id),
        )
        val hashes = removed.filterNot { it.deleted }.mapNotNull(::hashOrNull).toSortedSet()
        if (hashes.isNotEmpty()) {
            desired = desired.withExtension(
                SyncEnvelope.USER_INITIATED_DELETION_EXTENSION_KEY,
                JsonValue.Array(hashes.take(SyncEnvelope.MAXIMUM_USER_DELETION_ANCESTORS).map { JsonValue.Text(it) }),
            )
        }
    }

    if (offered == null && sameVersion(desired, confirmed) && !isLaterThanFrozenCopy(desired)) {
        remove(id)
        return
    }
    put(
        id,
        when {
            previous == null -> Entry(desired, offered, generation = 1)
            sameVersion(desired, previous.desired) -> previous.with(offered = offered)
            else -> previous.with(desired, offered, nextGeneration(previous.generation))
        },
    )
}

private fun JournalDraft.desiredState(
    id: UUID,
    local: SyncEnvelope?,
    previous: Entry?,
    offered: Offered?,
    confirmed: SyncEnvelope?,
    deviceId: String,
    now: Double,
): SyncEnvelope? {
    // A live value in the library is what the user wants, also when it is byte for byte
    // an older one: that is what Undo produces. The engine applies protocol replays
    // through the library's own compare-and-swap, never through this path.
    // What arrived a moment ago is no new version either, also above a deletion known before.
    if (local != null) return arrivals[id] ?: restampedIfNeeded(local, previous?.desired, offered?.envelope, confirmed, deviceId, now)

    // One deletion is one event: no new clock for every round it waits.
    if (previous != null && previous.desired.deleted) return previous.desired

    if (dependencies[id] == null) {
        val protected = listOfNotNull(previous?.desired, offered?.envelope, confirmed)
            .filter(ConflictCopies::hasUnresolvedContentConflict)
            .maxByOrNull { it.hlc }
        if (protected != null) return protected
    }

    // Never seen in the library, so it was not deleted there either: a round died between
    // staging and applying. The copy arrives with the fetch that follows its acceptance.
    if (previous == null && requirementFor(id)?.hasReachedLibrary == false) return null

    val reviewedOrOwned = previous?.desired?.takeIf {
        previous.reviewedLocalExistence || previous.seen != null || dependencies[id] != null || ownerOf(id) != null
    }
    val existenceProof = newestLive(offered?.envelope, confirmed, reviewedOrOwned, dependencyExistenceProof(id))
    if (existenceProof != null) {
        // What proves the record may exist remotely need not be its latest form: the
        // tombstone is made from that, so a promotion or a new vault id is not undone.
        val source = newestLive(previous?.desired, existenceProof) ?: existenceProof
        val evidence = listOfNotNull(previous?.desired, offered?.envelope, confirmed)
        return source.tombstoned(clockAfter(evidence.map { it.hlc }, deviceId, now), deviceId)
    }

    // An offered tombstone is still wanted until it is confirmed or rejected. Otherwise
    // the record never left this device and there is nothing to delete.
    return offered?.envelope?.takeIf { it.deleted }
}

/** A live local value as it must be published: above every version already known. */
private fun restampedIfNeeded(
    local: SyncEnvelope,
    previousDesired: SyncEnvelope?,
    offered: SyncEnvelope?,
    confirmed: SyncEnvelope?,
    deviceId: String,
    now: Double,
): SyncEnvelope {
    // `local` is known here, so none of these is "nil equals nil".
    if (sameVersion(local, previousDesired) || sameVersion(local, offered) || sameVersion(local, confirmed)) return local

    // The library files store no clock, so a value restamped earlier comes back with its
    // old one. Returning the restamped version keeps this a fixed point.
    if (previousDesired != null && local.hlc <= previousDesired.hlc && samePayload(local, previousDesired)) return previousDesired

    val evidence = listOfNotNull(previousDesired?.hlc, offered?.hlc, confirmed?.hlc)
    val highest = evidence.maxOrNull()
    if (highest == null || local.hlc > highest) return local
    return SyncEnvelope(
        id = local.id, hlc = clockAfter(evidence + local.hlc, deviceId, now), origin = deviceId,
        secure = local.secure, deleted = local.deleted, fields = local.fields, x = local.x,
        schemaVersion = local.schemaVersion,
    )
}

/** Whether they are the same record in everything but clock and origin. */
internal fun samePayload(first: SyncEnvelope, second: SyncEnvelope): Boolean =
    first.schemaVersion == second.schemaVersion && first.id == second.id && first.secure == second.secure &&
        first.deleted == second.deleted && first.fields == second.fields && SwiftSemantics.dictionariesEqual(first.x, second.x)

/**
 * A live version that an edge proves this device tried to publish under [id]. A frozen
 * copy alone proves nothing: it may never have reached the library or the backend, and
 * taking it as proof would invent a deletion after a crash.
 */
internal fun JournalDraft.dependencyExistenceProof(id: UUID): SyncEnvelope? {
    dependencies[id]?.sourceOffered?.let { return it.envelope }
    val requirement = requirementFor(id) ?: return null
    return requirement.offered?.envelope ?: requirement.snapshot?.takeIf {
        // One that cannot be sent waits for the user, and deleting it settles the matter too.
        requirement.isAccepted || requirement.isTooLargeToSend && requirement.hasReachedLibrary
    }
}

/** Whether [envelope] is a version of a frozen copy that must be published again after it. */
private fun JournalDraft.isLaterThanFrozenCopy(envelope: SyncEnvelope): Boolean {
    val snapshot = requirementFor(envelope.id)?.snapshot ?: return false
    return !sameVersion(snapshot, envelope)
}

internal fun nextGeneration(after: Long): Long = if (after == Long.MAX_VALUE) after else after + 1

// Publishing

private fun SyncJournal.requirement(owner: SyncJournal.CopyOwner): SyncJournal.ConflictRequirement =
    conflictDependencies.getValue(owner.sourceId).requirements.getValue(owner.fingerprint)

internal fun SyncJournal.pendingEnvelopes(confirmed: SyncBase): List<SyncEnvelope> {
    val pending = HashMap<UUID, SyncEnvelope>()
    for ((sourceId, dependency) in conflictDependencies) {
        if (dependency.copiesAccepted) sourceRelease(sourceId, dependency, confirmed)?.let { pending[sourceId] = it }
    }
    // After the sources: for a record that is both, the frozen copy goes first.
    for (dependency in conflictDependencies.values) {
        if (dependency.copiesAccepted) continue
        for (requirement in dependency.requirements.values) {
            val offered = requirement.offered
            if (offered != null && !sameVersion(offered.envelope, confirmed.envelope(requirement.copyId))) {
                pending[requirement.copyId] = offered.envelope
            } else if (!requirement.isAccepted && requirement.snapshot != null && !requirement.isTooLargeToSend &&
                !waitsForItsOwnConflict(requirement.copyId)
            ) {
                pending[requirement.copyId] = requirement.snapshot
            }
        }
    }
    for ((id, entry) in entries) {
        // The edge alone publishes its ids, also when it has nothing to publish now: a
        // deletion of the copy must not get out before the source is settled. Except for a copy
        // whose first version cannot be sent: what the user made of it takes its place.
        if (id in conflictDependencies || copyOwners[id]?.let(::requirement)?.isTooLargeToSend == false) continue
        val known = confirmed.envelope(id)
        if (entry.offered != null && !sameVersion(entry.offered.envelope, known)) {
            pending[id] = entry.offered.envelope
        } else if (!sameVersion(entry.desired, known)) {
            pending[id] = entry.desired
        }
    }
    return pending.values.sortedWith(SyncJournal.byId)
}

/**
 * Whether a sealed losing version that was taken out of the frozen copy [id] is not on the backend yet.
 * It goes first, as in every conflict. Plain copies of one another keep Swift's order.
 */
private fun SyncJournal.waitsForItsOwnConflict(id: UUID): Boolean =
    conflictDependencies[id]?.requirements?.values.orEmpty().any { it.carrierValue != null && !it.isAccepted }

/** What to publish as the source once every copy is accepted, or `null` while its carriers are still there. */
private fun SyncJournal.sourceRelease(
    sourceId: UUID,
    dependency: SyncJournal.ConflictDependency,
    confirmed: SyncBase,
): SyncEnvelope? {
    // Also when the base already has it: then the edge is still there because the acceptance
    // was not recorded in time, and only another one can end it. Swift goes on to a newer
    // edit here, and later publishes the old offer over that edit, or finds the edit
    // without an offer and stops.
    dependency.sourceOffered?.let { return it.envelope }

    // A member still left in the desired source is a newer format, or a carrier that has
    // just come back. Falling back to an older source would strip it for a round.
    val desired = entries[sourceId]?.desired
    if (desired != null) return desired.takeUnless(ConflictCopies::hasUnresolvedContentConflict)

    // Below, the source equals what is confirmed and is published again on purpose: only
    // an acceptance after the copies proves the order.
    val known = confirmed.envelope(sourceId)
    // Deleted and confirmed, and the reply to that deletion was lost. The frozen snapshot
    // is from before it: Swift brings the record back from there, or with a carrier still in
    // place publishes nothing, and then the edge holds back every later change of its copies.
    if (known != null && known.deleted) return known
    val release = if (dependency.sourceSnapshot.deleted || dependency.requirements.values.all { it.carrierValue == null }) {
        dependency.sourceSnapshot
    } else {
        known
    }
    // An opaque newer member holds the source here too. Swift returns the snapshot with it,
    // and the engine then stops because no offer can be recorded.
    return release?.takeUnless(ConflictCopies::hasUnresolvedContentConflict)
}

internal fun JournalDraft.offer(envelopes: Collection<SyncEnvelope>, confirmed: SyncBase) {
    for (envelope in envelopes) {
        val id = envelope.id
        val version = confirmed.recordVersion(id)

        val owner = ownerOf(id)
        val requirement = owner?.let(::requirement)
        val owed = requirement?.takeIf { it.offered == null && it.snapshot != null && sameVersion(it.snapshot, envelope) }
        if (owner != null && owed != null && !owed.isAccepted) {
            put(owner, owed.with(offered = Offered(envelope, 1, version)))
            continue
        }

        val dependency = dependencies[id]
        // A frozen copy that goes out again is still the copy, and has its offer. As the source of its own
        // conflict it could not end that while a carrier is left, and would be sent for ever.
        if (requirement != null && !requirement.isAccepted && sameVersion(requirement.offered?.envelope, envelope) &&
            dependency?.requirements?.values.orEmpty().any { it.carrierValue != null }
        ) {
            continue
        }

        if (dependency != null && dependency.copiesAccepted && dependency.sourceOffered == null &&
            !ConflictCopies.hasUnresolvedContentConflict(envelope)
        ) {
            put(id, dependency.with(sourceOffered = Offered(envelope, entries[id]?.generation ?: 1, version)))
            continue
        }

        if (owner != null && owed != null) {
            put(owner, owed.with(offered = Offered(envelope, 1, version)))
            continue
        }

        val entry = entries[id] ?: continue
        if (entry.offered == null && sameVersion(entry.desired, envelope)) {
            put(id, entry.with(offered = Offered(envelope, entry.generation, version)))
        }
    }
}

internal fun SyncJournal.offerOf(envelope: SyncEnvelope): Offered? {
    val id = envelope.id
    fun Offered?.of(envelope: SyncEnvelope) = this?.takeIf { sameVersion(it.envelope, envelope) }
    return copyOwners[id]?.let(::requirement)?.offered.of(envelope)
        ?: conflictDependencies[id]?.sourceOffered.of(envelope)
        ?: entries[id]?.offered.of(envelope)
}

internal fun JournalDraft.acknowledgeOffers(ids: Collection<UUID>, confirmed: SyncBase) {
    for (id in ids) {
        val known = confirmed.envelope(id)
        // A dependency's source offer stays until the edge goes: after a restart it is the
        // only proof that the confirmed source was written after its copies.
        val owner = ownerOf(id)
        val requirement = owner?.let(::requirement)
        if (owner != null && requirement?.offered != null && sameVersion(requirement.offered.envelope, known)) {
            val accepted = confirmed.recordVersion(id) ?: requirement.acceptedRecordVersion
            put(owner, requirement.with(offered = null, acceptedRecordVersion = accepted))
        }
        val entry = entries[id] ?: continue
        if (entry.offered == null || !sameVersion(entry.offered.envelope, known)) continue
        if (sameVersion(entry.desired, known)) remove(id) else put(id, entry.with(offered = null))
    }
}

internal fun JournalDraft.rejectOffers(ids: Collection<UUID>) {
    for (id in ids) {
        dependencies[id]?.let { if (it.sourceOffered != null) put(id, it.with(sourceOffered = null)) }
        ownerOf(id)?.let { owner ->
            val requirement = requirement(owner)
            if (requirement.offered != null) put(owner, requirement.with(offered = null))
        }
        entries[id]?.let { put(id, it.with(offered = null)) }
    }
}

internal fun JournalDraft.expectArrivals(envelopes: Collection<SyncEnvelope>) {
    // A deletion leaves nothing behind that could be taken for an edit.
    val expected = envelopes.filter { !it.deleted }.associateBy { it.id }
    val remaining = arrivals - envelopes.mapTo(HashSet()) { it.id }
    if (expected.isNotEmpty() || remaining.size != arrivals.size) arrivals = remaining + expected
}

internal fun JournalDraft.settleArrivals(ids: Set<UUID>) {
    if (arrivals.keys.any { it in ids }) arrivals = arrivals - ids
}

// Projection

internal fun SyncJournal.knowledge(confirmed: SyncBase): SyncBase {
    if (isEmpty) return confirmed
    // In rising order of authority; the last value of an id wins. Only a record that is
    // both a copy and a source has more than one of the dependency values.
    val overlay = ArrayList<SyncEnvelope>(entries.size + arrivals.size)
    overlay.addAll(arrivals.values)
    for (entry in entries.values) overlay.add(entry.offered?.envelope ?: entry.desired)
    val edges = conflictDependencies.values
    for (edge in edges) {
        val isInLibrary = edge.requirements.values.none { it.snapshot == null }
        if (isInLibrary && edge.sourceSnapshot.id !in entries) overlay.add(edge.sourceSnapshot)
    }
    for (edge in edges) edge.requirements.values.mapNotNullTo(overlay) { it.snapshot }
    for (edge in edges) edge.sourceOffered?.let { overlay.add(it.envelope) }
    for (edge in edges) edge.requirements.values.mapNotNullTo(overlay) { it.offered?.envelope }
    return confirmed.recording(overlay)
}
