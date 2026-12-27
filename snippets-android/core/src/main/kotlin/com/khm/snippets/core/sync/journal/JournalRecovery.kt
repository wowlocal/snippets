package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictRequirement
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

// Scope resets, reviewed recovery and forgetting a vault. The operations are documented
// where they are public, in `SyncJournal`.

internal fun JournalDraft.resetForAccountChange(
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    deviceId: String,
    now: Double,
    discoverSecureCarriers: Boolean,
) {
    prepareEdgesForReset(current, confirmed, discoverSecureCarriers)
    reconcileIntent(current, confirmed, deviceId, now, emptySet())
    // A reviewed ancestor carried into another account could make a tombstone delete an
    // unrelated record with the same id there.
    transformEntries { Entry(it.desired, offered = null, generation = it.generation) }
    reviewedRecoveryFingerprint = null
    arrivals = emptyMap()
    leaveBackendScope()
    desireEverything(current)
}

internal fun JournalDraft.resetWithinLibrary(
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    deviceId: String,
    now: Double,
    isRemoteCurrent: Boolean,
    discoverSecureCarriers: Boolean,
) {
    val before = HashMap(entries)
    val arriving = arrivals
    val offers = unansweredOffers { id, offer -> id !in arriving && offer.recordVersion == confirmed.recordVersion(id) }
    resetForAccountChange(current, confirmed, deviceId, now, discoverSecureCarriers)
    transformEntries { entry ->
        val id = entry.desired.id
        // A reset that is repeated after a crash finds an empty base, and the facts here.
        val agreed = confirmed.envelope(id)
        val known = arrived(arriving, current[id]) ?: before[id]?.knownVersion(agreed) ?: agreed ?: before[id]?.preReviewMergeAncestor
        // Nor may an earlier review's offer go before the base has another version of the record: the process
        // may have died before the base was emptied. What went out since then with the body both knew says
        // nothing new.
        val earlier = before[id]?.takeIf { agreed == null || sameVersion(agreed, it.preReviewMergeAncestor) }?.preReviewOffer
        val offered = offers[id]?.takeUnless { earlier != null && known != null && EnvelopeMerge.haveSameBody(it, known) } ?: earlier
        entry.withReview(
            ancestor = current[id], known = true,
            preReviewMergeAncestor = known.takeIf { isRemoteCurrent }, preReviewOffer = if (isRemoteCurrent) offered else known ?: offered,
        )
    }
}

internal fun JournalDraft.resetForLibraryRecovery(
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    deviceId: String,
    now: Double,
    discoverSecureCarriers: Boolean,
) {
    prepareEdgesForReset(current, confirmed, discoverSecureCarriers)
    // Nothing is known of the recovered library, so nothing was seen before it. Against an empty
    // base, what was seen above nothing would look like the ancestor of an older copy.
    transformEntries { it.with(seen = null) }
    // Before reconciling: an old offer or acceptance would turn a copy or source missing
    // from the recovered library into a deletion, as it does in Swift.
    arrivals = emptyMap()
    leaveBackendScope { requirement ->
        val copy = current[requirement.copyId]
        requirement.with(
            // A pair that was ordered again froze the copy as it was then, and the one in the recovered
            // library may be older. That is no change to the frozen one, which the backend may have.
            // The copy of a sealed losing version is always frozen as it was first, before any other.
            snapshot = copy?.takeIf { requirement.carrierValue == null } ?: requirement.snapshot,
            hasReachedLibrary = copy != null, isMissingFromRecovery = copy == null,
        )
    }
    // What the recovered library lacks and the journal knows is kept, not deleted; and an
    // empty ancestor leaves no old value whose absence could become a tombstone.
    val recovered = HashMap(current)
    for ((id, entry) in entries) if (id !in recovered) recovered[id] = entry.desired
    reconcileIntent(recovered, SyncBase.EMPTY, deviceId, now, emptySet())
    transformEntries { it.with(offered = null) }
    desireEverything(current)
}

private fun JournalDraft.prepareEdgesForReset(
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    discoverSecureCarriers: Boolean,
) {
    reconcileEdges(current, confirmed, emptySet(), discoverSecureCarriers)
    recoverPlainEdges(current)
    // A copy that exists only as a carrier is finished from the old scope's inbox, which
    // the reset is about to throw away.
    if (dependencies.values.any { edge -> edge.requirements.values.any { it.snapshot == null } }) {
        throw MergeFailure.MalformedContentConflict()
    }
}

/** Forgets every offer and acceptance of the graph; the frozen copies and sources stay. */
private inline fun JournalDraft.leaveBackendScope(change: (ConflictRequirement) -> ConflictRequirement = { it }) {
    for ((sourceId, edge) in dependencies.toList()) {
        put(
            sourceId,
            edge.with(
                requirements = edge.requirements.mapValues { change(it.value.with(offered = null, acceptedRecordVersion = null)) },
                sourceOffered = null,
            ),
        )
    }
}

private fun JournalDraft.desireEverything(current: Map<UUID, SyncEnvelope>) {
    for ((id, envelope) in current) if (entries[id] == null) put(id, Entry(envelope, offered = null, generation = 1))
}

internal fun JournalDraft.offerConfirmedAgain(confirmed: SyncBase) {
    // What was arriving stays known: it is the same backend, under another key.
    leaveBackendScope()
    // An edge publishes its ids by itself. An ordinary offer left beside it would come
    // out when the edge is done and roll the record back.
    for ((sourceId, edge) in dependencies) {
        entries[sourceId]?.let { put(sourceId, it.with(offered = null)) }
        for (requirement in edge.requirements.values) {
            entries[requirement.copyId]?.let { put(requirement.copyId, it.with(offered = null)) }
        }
    }
    for ((id, envelope) in confirmed.envelopes) {
        if (id in dependencies || ownerOf(id) != null) continue
        val version = confirmed.recordVersion(id)
        val entry = entries[id]
        if (entry == null) {
            put(id, Entry(envelope, Offered(envelope, 1, version), generation = 1))
        } else if (entry.offered == null) {
            put(id, entry.with(offered = Offered(envelope, entry.generation, version)))
        }
    }
    // What an edge owns gets no offer, and still needs an entry for what follows.
    for (id in dependencies.keys + dependencies.values.flatMap { edge -> edge.requirements.values.map { it.copyId } }) {
        if (entries[id] == null) confirmed.envelope(id)?.let { put(id, Entry(it, offered = null, generation = 1)) }
    }
    // The base is about to lose its envelopes, and an offer does not say that the backend had
    // it. Without this, a deletion made elsewhere loses to a record nobody has touched here.
    // (Swift forgets it.)
    transformEntries { entry ->
        val known = entry.knownVersion(confirmed.envelope(entry.desired.id))
        if (known == null || entry.reviewedLocalSnapshotKnown && entry.seen == null) {
            entry
        } else {
            entry.withReview(known.takeUnless { it.deleted }, known = true, preReviewMergeAncestor = known)
        }
    }
}

internal fun JournalDraft.reconcileReview(
    current: Map<UUID, SyncEnvelope>,
    reviewed: SyncBase,
    deviceId: String,
    now: Double,
) {
    // `null` exactly when there is no reviewed fence.
    val fingerprint = reviewed.nonDestructiveReviewFingerprint() ?: return
    if (reviewedRecoveryFingerprint != fingerprint) beginReview(reviewed, fingerprint, deviceId, now)

    // Absent, and not reviewed: it survived in the journal only. The user has not deleted it, so
    // it counts as present. Swift only restores those that reconciling dropped, and deletes what
    // belongs to an unfinished conflict: its texts, which nobody else may have, are gone then.
    val present = HashMap(current)
    for ((id, entry) in entries) if (!entry.reviewedLocalSnapshotKnown && id !in current) present[id] = entry.desired
    reconcileEdges(current, SyncBase.EMPTY, emptySet(), true)
    reconcileIntent(present, SyncBase.EMPTY, deviceId, now, emptySet())
    // An earlier attempt may have written some of those values to the library and died
    // before the journal said so; their presence now proves it.
    markReviewed(current.values, replacing = false)
}

private fun JournalDraft.beginReview(reviewed: SyncBase, fingerprint: String, deviceId: String, now: Double) {
    val prior = reviewed.preRecoveryConfirmedEnvelopes
    val before = HashMap(entries)
    val arriving = arrivals
    // The versions of the earlier base are gone, so one that is out of date cannot be told.
    val offers = unansweredOffers { id, _ -> id !in arriving }

    if (prior != null) {
        resetForAccountChange(reviewed.envelopes, SyncBase(envelopes = prior), deviceId, now, true)
    } else {
        resetForLibraryRecovery(reviewed.envelopes, SyncBase.EMPTY, deviceId, now, true)
    }

    reviewedRecoveryFingerprint = fingerprint
    transformEntries { entry ->
        val id = entry.desired.id
        val ancestor = reviewed.envelope(id)
        // Only an intact library goes on from there. A recovered one may be older than what was seen.
        val agreed = prior?.let { before[id]?.knownVersion(it[id]) ?: it[id] }
        // The same goes for an offer without an answer. If the backend has it, the older copy is no
        // change to it. (Swift takes it for the ancestor, and the text that was sent is lost.)
        val offered = offers[id]
        when {
            ancestor != null -> entry.withReview(
                ancestor, known = true, arrived(arriving, ancestor) ?: agreed,
                offered?.takeIf { prior != null || samePayload(it, ancestor) },
            )
            // Repair reviewed an intact library, so the absence of a record that was known
            // before is a fact. A recovered library leaves it unknown.
            prior != null && (id in before || id in prior) ->
                entry.withReview(null, known = true, agreed, offered)
            else -> entry.withReview(null, known = false)
        }
    }
}

/**
 * What this device has sent of each record without an answer, whoever owns it. A review forgets every
 * offer, and [SyncJournal.mergeAncestor] still has to know what may have been replaced by it.
 *
 * @param isOpen whether the backend may have taken an offer after everything else that is known here.
 */
private fun JournalDraft.unansweredOffers(isOpen: (UUID, Offered) -> Boolean): Map<UUID, SyncEnvelope> {
    val offers = HashMap<UUID, SyncEnvelope>()
    fun note(offer: Offered?) {
        if (offer != null && isOpen(offer.envelope.id, offer)) offers.putIfAbsent(offer.envelope.id, offer.envelope)
    }
    for (entry in entries.values) note(entry.offered)
    for (edge in dependencies.values) for (requirement in edge.requirements.values) note(requirement.offered)
    for (edge in dependencies.values) note(edge.sourceOffered)
    return offers
}

/** [local], when it is a fetched version that the base had no time to record. */
private fun arrived(arrivals: Map<UUID, SyncEnvelope>, local: SyncEnvelope?): SyncEnvelope? =
    local?.takeIf { value -> arrivals[value.id]?.let { samePayload(it, value) } == true }

internal fun JournalDraft.markReviewed(envelopes: Collection<SyncEnvelope>, replacing: Boolean) {
    for (envelope in envelopes) {
        if (envelope.deleted) continue
        val entry = entries[envelope.id] ?: continue
        if (replacing) {
            put(envelope.id, entry.withReview(envelope, known = true))
        } else if (!entry.reviewedLocalSnapshotKnown) {
            put(envelope.id, entry.withReview(envelope, known = true, entry.preReviewMergeAncestor, entry.preReviewOffer))
        }
    }
}

internal fun JournalDraft.forgetSecure(forgottenIds: Set<UUID>) {
    transformEntries { entry ->
        if (entry.desired.id in forgottenIds || entry.desired.secure) {
            null
        } else {
            val offered = entry.offered?.takeUnless { it.envelope.secure }
            entry.with(
                desired = withoutSecureCarriers(entry.desired),
                offered = offered?.let {
                    val envelope = withoutSecureCarriers(it.envelope)
                    if (envelope === it.envelope) it else Offered(envelope, it.generation, it.recordVersion)
                },
                seen = entry.seen?.takeUnless { it.version.secure || withoutSecureCarriers(it.version) !== it.version },
            )
        }
    }
    if (arrivals.isNotEmpty()) {
        arrivals = arrivals.filterValues { it.id !in forgottenIds && !it.secure }.mapValues { withoutSecureCarriers(it.value) }
    }
    // Kept, such an edge would recreate what was deliberately forgotten.
    for ((sourceId, edge) in dependencies.toList()) {
        val isSecure = sourceId in forgottenIds || edge.sourceSnapshot.secure || edge.requirements.values.any {
            it.copyId in forgottenIds || it.carrierValue != null || it.snapshot?.secure == true
        }
        if (isSecure) {
            removeDependency(sourceId)
            continue
        }
        // Frozen by an earlier version of this app with one inside. Once offered, the bytes stay.
        val requirements = edge.requirements.mapValues { (_, requirement) ->
            if (requirement.snapshot == null || requirement.offered != null) requirement
            else requirement.with(snapshot = withoutSecureCarriers(requirement.snapshot))
        }
        if (requirements != edge.requirements) put(sourceId, edge.with(requirements = requirements))
    }
}

/** Members of a newer format stay: this build cannot tell what they hold. */
private fun withoutSecureCarriers(envelope: SyncEnvelope): SyncEnvelope {
    if (envelope.x.keys.none(ConflictCopies::isContentConflictV1Extension)) return envelope
    return envelope.copy(x = envelope.x.filterKeys { !ConflictCopies.isContentConflictV1Extension(it) })
}
