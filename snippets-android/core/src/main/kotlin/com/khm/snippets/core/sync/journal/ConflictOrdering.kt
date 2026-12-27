package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictCarrierResolution
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictDependency
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictPrerequisiteRecovery
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictRequirement
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

// The copy-before-source graph. The operations are documented where they are public, in
// `SyncJournal`; everything here throws `MalformedContentConflict` on a contradiction.

private fun malformed(): Nothing = throw MergeFailure.MalformedContentConflict()

/** Adds a conflict member, or checks that the one already there is the same. */
private fun unite(members: MutableMap<String, JsonValue>, key: String, value: JsonValue) {
    val existing = SwiftSemantics.get(members, key)
    if (existing == null) members[key] = value else if (!SwiftSemantics.valuesEqual(existing, value)) malformed()
}

private fun hasProvenance(envelope: SyncEnvelope, sourceId: UUID, requirement: ConflictRequirement): Boolean =
    ConflictCopies.matchesConflictCopyProvenance(envelope, sourceId, requirement.fingerprint)

// Staging

internal fun JournalDraft.stage(source: SyncEnvelope, conflictCopies: List<SyncEnvelope>) {
    val additions = LinkedHashMap<String, ConflictRequirement>()
    for (variant in ConflictCopies.secureContentConflictVariants(source)) {
        val value = SwiftSemantics.get(source.x, variant.extensionKey) ?: malformed()
        additions[variant.fingerprint] = ConflictRequirement(variant.copyId, variant.fingerprint, carrierValue = value)
    }
    for (copy in conflictCopies) {
        val provenance = ConflictCopies.conflictCopyProvenance(copy) ?: malformed()
        // A tombstone could never be accepted as the copy; Swift does not check.
        if (provenance.sourceId != source.id || copy.deleted || !ConflictCopies.hasValidConflictCopyIdentity(copy)) malformed()
        // The carrier stays when both describe one body. Swift forgets it, and the journal
        // cannot be read back until the next reconcile finds the carrier again.
        val carrier = additions[provenance.fingerprint]?.carrierValue
        additions[provenance.fingerprint] = ConflictRequirement(copy.id, provenance.fingerprint, carrier, snapshot = frozenCopy(copy))
    }
    if (additions.isEmpty()) return

    val existing = dependencies[source.id]
    val requirements = LinkedHashMap<String, ConflictRequirement>(existing?.requirements ?: emptyMap())
    var startsNewEpoch = false
    for ((fingerprint, addition) in additions) {
        val known = requirements[fingerprint]
        if (known == null) {
            requirements[fingerprint] = addition
            startsNewEpoch = true
            continue
        }
        if (known.copyId != addition.copyId) malformed()
        var carrier = known.carrierValue
        if (addition.carrierValue != null) {
            if (carrier == null) {
                // The removed carrier is back, so the source has to be cleaned again.
                carrier = addition.carrierValue
                startsNewEpoch = true
            } else if (!SwiftSemantics.valuesEqual(carrier, addition.carrierValue)) {
                malformed()
            }
        } else if (carrier != null) {
            malformed()
        }
        requirements[fingerprint] = known.with(carrierValue = carrier, snapshot = known.snapshot ?: addition.snapshot)
    }

    put(
        source.id,
        ConflictDependency(
            sourceSnapshot = recoverySource(source, existing, additions.values),
            requirements = requirements,
            // An offer orders only the copies that existed when it was made.
            sourceOffered = existing?.sourceOffered.takeUnless { startsNewEpoch },
        ),
    )
}

/**
 * [copy] as it is frozen and sent: without the losing versions of a conflict of its own that its
 * own edge has. That one holds the text, publishes it as a record, and until then [copy] is kept
 * back ([pendingEnvelopes]). A losing version that no edge has stays where it is.
 *
 * Swift freezes the copy with them. A device whose vault is locked then waits with a first version
 * of its own, and later puts that over whatever the copy has become since.
 */
internal fun JournalDraft.frozenCopy(copy: SyncEnvelope): SyncEnvelope {
    if (!ConflictCopies.hasUnresolvedContentConflict(copy)) return copy
    val held = dependencies[copy.id]?.requirements?.values?.mapTo(HashSet()) { it.carrierKey } ?: return copy
    return if (copy.x.keys.none { it in held }) copy else copy.copy(x = copy.x - held)
}

/**
 * Takes the losing versions out of copies that were frozen with them: by an earlier build, or
 * when their own edge was not there yet. Not once the copy was offered: those bytes may be on the
 * backend, and are sent again exactly.
 */
private fun JournalDraft.cleanFrozenCopies() {
    for ((sourceId, dependency) in dependencies.toList()) {
        val requirements = dependency.requirements.mapValues { (_, requirement) ->
            if (requirement.snapshot == null || requirement.offered != null || requirement.isAccepted) requirement
            else frozenCopy(requirement.snapshot).let { if (it === requirement.snapshot) requirement else requirement.with(snapshot = it) }
        }
        if (requirements.any { (key, value) -> value !== dependency.requirements[key] }) put(sourceId, dependency.with(requirements = requirements))
    }
}

/**
 * The newer of the two sources with every conflict member of both. A later conflict may
 * omit a carrier that has no copy yet, and a crash right after staging must still find
 * it here. Members of an unknown version are never dropped.
 */
private fun recoverySource(
    source: SyncEnvelope,
    existing: ConflictDependency?,
    additions: Collection<ConflictRequirement>,
): SyncEnvelope {
    val known = existing?.sourceSnapshot ?: source
    val (newer, older) = if (known.hlc > source.hlc) known to source else source to known
    val members = LinkedHashMap(newer.x)
    for ((key, value) in older.x) if (ConflictCopies.isContentConflictExtension(key)) unite(members, key, value)
    for (requirement in (existing?.requirements?.values ?: emptyList()) + additions) {
        requirement.carrierValue?.let { unite(members, requirement.carrierKey, it) }
    }
    val union = newer.copy(x = members)
    ConflictCopies.validateContentConflictMembers(union)
    return union
}

// Reconciling with the library

internal fun JournalDraft.reconcileEdges(
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
    acceptedSourceIds: Set<UUID>,
    discoverSecureCarriers: Boolean,
) {
    // Before acceptances are looked at: a carrier that appeared during the submit starts
    // an epoch the accepted source knows nothing of.
    if (discoverSecureCarriers) {
        for (source in current.values) {
            if (source.x.isNotEmpty() && ConflictCopies.secureContentConflictVariants(source).isNotEmpty()) stage(source, emptyList())
        }
    }
    stageRestoredCopies(current) { copy, source ->
        // Already the desired state, so the journal knows this pair; and a pair confirmed
        // as it stands was published in order before.
        val isKnown = entries[copy.id]?.let { sameVersion(it.desired, copy) } ?: false
        // The backend has another live version of the copy, so the losing body is safe there
        // (see `refreshed`), and this one is an ordinary change. Swift orders the pair again.
        val known = confirmed.envelope(copy.id)?.takeIf { !it.deleted && confirmed.recordVersion(copy.id) != null }
        isKnown || source.deleted || known != null && (
            !sameVersion(copy, known) ||
                confirmed.recordVersion(source.id) != null && sameVersion(source, confirmed.envelope(source.id))
            )
    }
    for (sourceId in dependencies.keys.toList()) {
        put(sourceId, refreshed(sourceId, dependencies.getValue(sourceId), current, confirmed))
    }
    // After it: what the backend has is recognised by its bytes.
    cleanFrozenCopies()
    for (sourceId in acceptedSourceIds) removeIfFinished(sourceId, confirmed)
}

/**
 * Stages every live copy whose source has no edge yet. All copies of one source are staged
 * together: Swift checks for an edge before each copy, so its first one shuts out the rest.
 */
private inline fun JournalDraft.stageRestoredCopies(
    current: Map<UUID, SyncEnvelope>,
    confirmedSources: SyncBase? = null,
    skip: (copy: SyncEnvelope, source: SyncEnvelope) -> Boolean,
) {
    val found = LinkedHashMap<UUID, Pair<SyncEnvelope, ArrayList<SyncEnvelope>>>()
    for (copy in current.values) {
        if (copy.deleted || copy.x.isEmpty() || !ConflictCopies.hasValidConflictCopyIdentity(copy)) continue
        val sourceId = ConflictCopies.conflictCopyProvenance(copy)?.sourceId ?: continue
        if (dependencies.containsKey(sourceId)) continue
        val source = current[sourceId] ?: confirmedSources?.envelope(sourceId) ?: continue
        if (!skip(copy, source)) found.getOrPut(sourceId) { Pair(source, ArrayList()) }.second.add(copy)
    }
    for ((source, copies) in found.values) stage(source, copies)
}

private fun refreshed(
    sourceId: UUID,
    dependency: ConflictDependency,
    current: Map<UUID, SyncEnvelope>,
    confirmed: SyncBase,
): ConflictDependency {
    val localSource = current[sourceId]
    val liveSource = localSource?.takeUnless { it.deleted }
    var snapshot = dependency.sourceSnapshot
    var sourceOffered = dependency.sourceOffered
    val offerIsConfirmed = sourceOffered != null && confirmed.recordVersion(sourceId) != null &&
        sameVersion(sourceOffered.envelope, confirmed.envelope(sourceId))

    val requirements = dependency.requirements.mapValues { (_, stored) ->
        var requirement = stored
        for (occupant in arrayOf(current[stored.copyId], confirmed.envelope(stored.copyId))) {
            if (occupant != null && !occupant.deleted && !hasProvenance(occupant, sourceId, stored)) malformed()
        }
        if (!stored.hasReachedLibrary && current[stored.copyId]?.deleted == false) {
            requirement = requirement.with(hasReachedLibrary = true, isMissingFromRecovery = false)
        }

        // The exact frozen copy in the durable base is the preservation itself. This also
        // heals a crash between the base and the journal.
        //
        // So is any other live version of the copy: its id is made from the losing version, so
        // somebody published that one before, and what came after was done by someone who saw
        // it. Swift sends the frozen version once more, over the later one, and then the later
        // one again. Others take the first of the two for an edit, and two devices that do this
        // to each other lose the later body. The same goes for a deletion, unless the copy is in
        // this library: then the user has taken it back, and the frozen version still goes out.
        val known = confirmed.envelope(requirement.copyId)
        if (!requirement.isAccepted && requirement.snapshot != null && known != null &&
            (
                sameVersion(requirement.snapshot, known) ||
                    requirement.offered == null && (!known.deleted || current[requirement.copyId]?.deleted != false)
                )
        ) {
            confirmed.recordVersion(requirement.copyId)?.let {
                requirement = requirement.with(offered = null, acceptedRecordVersion = it)
            }
        }

        // Once the copy is accepted, a carrier that is gone from the library was cleaned
        // up. The snapshot follows at once: Swift leaves the member there while a source
        // offer is out, and its own reader then refuses the journal.
        val carrier = requirement.carrierValue
        if (carrier != null && requirement.isAccepted && liveSource != null) {
            val present = SwiftSemantics.get(liveSource.x, requirement.carrierKey)
            if (present == null) {
                snapshot = snapshot.copy(x = snapshot.x - requirement.carrierKey)
                requirement = requirement.with(carrierValue = null)
            } else if (!SwiftSemantics.valuesEqual(present, carrier)) {
                malformed()
            }
        }

        // A removed carrier can come back with a restored file. Reached only for a library
        // without secure support; `stage` has handled it otherwise.
        if (requirement.carrierValue == null && localSource != null) {
            val returned = SwiftSemantics.get(localSource.x, requirement.carrierKey)
            if (returned != null && carriesVariant(localSource, requirement)) {
                requirement = requirement.with(carrierValue = returned)
                if (!snapshot.deleted) snapshot = snapshot.withExtension(requirement.carrierKey, returned)
                if (offerIsConfirmed) sourceOffered = null
            }
        }

        // The source was deleted, confirmed, and is back with its carrier: the tombstone
        // must not count as the cleaned source.
        if (requirement.carrierValue != null && liveSource != null && offerIsConfirmed && sourceOffered?.envelope?.deleted == true) {
            sourceOffered = null
        }
        requirement
    }

    // Follow the user's edits of the source until an offer freezes it, but only from a
    // version that still has every carrier in use.
    if (sourceOffered == null && localSource != null && requirements.values.all {
            it.carrierValue == null ||
                SwiftSemantics.optionalValuesEqual(SwiftSemantics.get(localSource.x, it.carrierKey), it.carrierValue)
        }
    ) {
        val members = LinkedHashMap(localSource.x)
        for ((key, value) in snapshot.x) {
            if (ConflictCopies.isContentConflictExtension(key) && !ConflictCopies.isContentConflictV1Extension(key)) {
                unite(members, key, value)
            }
        }
        snapshot = if (members.size == localSource.x.size) localSource else localSource.copy(x = members)
        ConflictCopies.validateContentConflictMembers(snapshot)
    }
    return dependency.with(snapshot, requirements, sourceOffered)
}

internal fun JournalDraft.releaseUnsealable(vaultKeyId: String?) {
    for ((sourceId, dependency) in dependencies.toList()) {
        val unsealable = dependency.requirements.values.filter { requirement ->
            val carrier = requirement.carrierValue
            carrier != null && requirement.snapshot == null && !isOfVault(carrier, vaultKeyId)
        }
        if (unsealable.isEmpty()) continue
        val requirements = dependency.requirements - unsealable.mapTo(HashSet()) { it.fingerprint }
        if (requirements.isEmpty()) {
            removeDependency(sourceId)
        } else {
            val snapshot = dependency.sourceSnapshot
            put(sourceId, dependency.with(snapshot.copy(x = snapshot.x - unsealable.mapTo(HashSet()) { it.carrierKey }), requirements))
        }
        giveBack(sourceId, unsealable)
    }
}

/** The edge of [copyId] has let go of [released]. What was taken out of that copy for it goes along with the copy again. */
private fun JournalDraft.giveBack(copyId: UUID, released: List<ConflictRequirement>) {
    val owner = ownerOf(copyId) ?: return
    val requirement = requirement(owner)
    val snapshot = requirement.snapshot ?: return
    if (requirement.offered != null || requirement.isAccepted) return
    val members = LinkedHashMap(snapshot.x)
    for (each in released) each.carrierValue?.let { unite(members, each.carrierKey, it) }
    put(owner, requirement.with(snapshot = snapshot.copy(x = members)))
}

/** Whether the losing version [carrier] was sealed for the vault [vaultKeyId], so that this device can open it, or will. */
internal fun isOfVault(carrier: JsonValue, vaultKeyId: String?): Boolean {
    if (vaultKeyId == null) return false
    val members = carrier.objectOrNull?.get("x")?.objectOrNull ?: return false
    val kid = SwiftSemantics.get(members, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY)?.textOrNull ?: return false
    return FoundationText.canonicalEquals(kid, vaultKeyId)
}

internal fun JournalDraft.noteCopiesInLibrary(ids: Set<UUID>) {
    if (dependencies.isEmpty()) return
    for (id in ids) {
        val owner = ownerOf(id) ?: continue
        val requirement = requirement(owner)
        if (!requirement.hasReachedLibrary && !requirement.isMissingFromRecovery) put(owner, requirement.with(hasReachedLibrary = true))
    }
}

private fun carriesVariant(source: SyncEnvelope, requirement: ConflictRequirement): Boolean = try {
    ConflictCopies.secureContentConflictVariants(source)
        .any { it.fingerprint == requirement.fingerprint && it.copyId == requirement.copyId }
} catch (_: MergeFailure) {
    false
}

private fun JournalDraft.removeIfFinished(sourceId: UUID, confirmed: SyncBase) {
    val dependency = dependencies[sourceId] ?: return
    val offered = dependency.sourceOffered?.envelope ?: return
    val known = confirmed.envelope(sourceId) ?: return
    if (!dependency.copiesAccepted || !sameVersion(offered, known)) return
    if (!offered.deleted && dependency.requirements.values.any { it.carrierValue != null }) return
    if (ConflictCopies.hasUnresolvedContentConflict(known)) return
    if (!isEveryCopyAccountedFor(dependency, confirmed)) return

    // Newer source intent stays and goes on as an ordinary change, and so do the copy
    // edits and deletions that were held.
    val entry = entries[sourceId]
    if (entry != null && entry.offered == null && sameVersion(entry.desired, offered)) remove(sourceId)
    for (requirement in dependency.requirements.values) {
        // Only there for the ancestor (`offerConfirmedAgain`), which the base has again now.
        val copy = entries[requirement.copyId] ?: continue
        if (copy.reviewedLocalSnapshotKnown && copy.offered == null && sameVersion(copy.desired, confirmed.envelope(requirement.copyId))) {
            remove(requirement.copyId)
        }
    }
    removeDependency(sourceId)
}

/** Without the edge, a copy that is confirmed and absent reads as deleted. */
private fun JournalDraft.isEveryCopyAccountedFor(dependency: ConflictDependency, confirmed: SyncBase): Boolean =
    dependency.requirements.values.all {
        it.hasReachedLibrary || it.copyId in entries || confirmed.envelope(it.copyId)?.deleted == true
    }

/**
 * Drops an edge whose copies have all arrived and whose source is nowhere any more: a deletion
 * that was confirmed, and then forgotten with the backend it was confirmed by. Nothing is left to
 * put in order, and what became of a copy since would wait for that source for ever. (In Swift it does.)
 * A losing version the source still carried is the accepted copy.
 */
internal fun JournalDraft.releaseEdgesWithoutSource(current: Map<UUID, SyncEnvelope>, confirmed: SyncBase) {
    for ((sourceId, dependency) in dependencies.toList()) {
        if (sourceId in current || sourceId in entries || confirmed.envelope(sourceId) != null) continue
        if (dependency.sourceOffered != null || !dependency.copiesAccepted) continue
        if (isEveryCopyAccountedFor(dependency, confirmed)) removeDependency(sourceId)
    }
}

/** Orders finished pairs again at a scope boundary, where the proof that they were published in order ends. */
internal fun JournalDraft.recoverPlainEdges(current: Map<UUID, SyncEnvelope>, confirmedSources: SyncBase? = null) =
    stageRestoredCopies(current, confirmedSources) { _, _ -> false }

// Removing carriers

internal fun SyncJournal.resolutions(current: Map<UUID, SyncEnvelope>): List<ConflictCarrierResolution> =
    conflictDependencies.mapNotNull { (sourceId, dependency) ->
        if (!dependency.copiesAccepted || dependency.sourceOffered != null) return@mapNotNull null
        val source = current[sourceId]?.takeUnless { it.deleted } ?: return@mapNotNull null
        val expected = LinkedHashMap<String, JsonValue>()
        for (requirement in dependency.requirements.values) requirement.carrierValue?.let { expected[requirement.carrierKey] = it }
        if (expected.isEmpty()) return@mapNotNull null
        ConflictCopies.resolvingContentConflicts(source, expected)?.let { ConflictCarrierResolution(sourceId, expected, it) }
    }.sortedWith { first, second -> ConflictCopies.idOrder.compare(first.sourceId, second.sourceId) }

internal fun JournalDraft.retireCarriers(resolutions: List<ConflictCarrierResolution>) {
    for (resolution in resolutions) {
        val dependency = dependencies[resolution.sourceId]
        if (dependency == null || dependency.sourceOffered != null) malformed()
        val expected = resolution.expected
        fun matches(envelope: SyncEnvelope, key: String) =
            SwiftSemantics.optionalValuesEqual(SwiftSemantics.get(envelope.x, key), expected[key])
        fun matchesOrLacks(envelope: SyncEnvelope) =
            expected.keys.all { SwiftSemantics.get(envelope.x, it) == null || matches(envelope, it) }

        val removed = HashSet<String>()
        val requirements = dependency.requirements.mapValues { (_, requirement) ->
            val value = requirement.carrierValue
            if (value == null || !SwiftSemantics.optionalValuesEqual(expected[requirement.carrierKey], value)) {
                requirement
            } else {
                // Only an accepted copy may stand without its carrier.
                if (requirement.snapshot == null) malformed()
                removed.add(requirement.carrierKey)
                requirement.with(carrierValue = null)
            }
        }
        if (removed != expected.keys || !removed.all { matches(dependency.sourceSnapshot, it) }) malformed()

        val snapshot = dependency.sourceSnapshot.copy(x = dependency.sourceSnapshot.x - removed)
        ConflictCopies.validateContentConflictMembers(snapshot)
        put(resolution.sourceId, dependency.with(sourceSnapshot = snapshot, requirements = requirements))

        val entry = entries[resolution.sourceId] ?: continue
        if (!matchesOrLacks(entry.desired)) malformed()
        val offered = entry.offered
        val offeredCarrier = offered != null && removed.any { SwiftSemantics.get(offered.envelope.x, it) != null }
        if (offeredCarrier && !matchesOrLacks(offered.envelope)) malformed()
        val hasCarrier = removed.any { SwiftSemantics.get(entry.desired.x, it) != null }
        put(
            resolution.sourceId,
            entry.with(
                desired = if (hasCarrier) entry.desired.copy(x = entry.desired.x - removed) else entry.desired,
                // The edge offers the source from here on; an ordinary offer with the carrier is stale.
                offered = if (offeredCarrier) null else offered,
            ),
        )
    }
}

// Sealed copies

internal fun JournalDraft.freezeEvidence(evidence: List<SyncEnvelope>) {
    for (envelope in evidence) {
        val provenance = ConflictCopies.conflictCopyProvenance(envelope)
        if (envelope.deleted || provenance == null || !ConflictCopies.hasValidConflictCopyIdentity(envelope)) malformed()
        val dependency = dependencies[provenance.sourceId] ?: malformed()
        val requirement = dependency.requirements[provenance.fingerprint] ?: malformed()
        if (requirement.copyId != envelope.id) malformed()
        val variant = ConflictCopies.secureContentConflictVariants(dependency.sourceSnapshot)
            .firstOrNull { it.fingerprint == provenance.fingerprint }
        val vaultKeyId = SwiftSemantics.get(envelope.x, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY)?.textOrNull
        if (vaultKeyId != variant?.vaultKeyId) malformed()
        if (requirement.snapshot == null) {
            val requirements = dependency.requirements + (provenance.fingerprint to requirement.with(snapshot = envelope))
            put(provenance.sourceId, dependency.with(requirements = requirements))
        }
    }
}

internal fun JournalDraft.adoptPublishedCopies(fetched: Map<UUID, SyncEnvelope>) {
    if (dependencies.isEmpty()) return
    for (envelope in fetched.values) {
        val owner = ownerOf(envelope.id) ?: continue
        val requirement = requirement(owner)
        if (requirement.isAccepted || sameVersion(requirement.snapshot, envelope) || !sameExceptSeal(requirement.snapshot, envelope)) continue
        // An offer of the old seal cannot land any more: the backend has this one instead.
        put(owner, requirement.with(snapshot = envelope, offered = null))
    }
}

internal fun JournalDraft.holdLaterCopies(envelopes: Collection<SyncEnvelope>) {
    if (dependencies.isEmpty()) return
    for (envelope in envelopes) {
        val owner = ownerOf(envelope.id) ?: continue
        val requirement = requirement(owner)
        if (!envelope.deleted && !hasProvenance(envelope, owner.sourceId, requirement)) malformed()
        if (requirement.snapshot == null || sameVersion(requirement.snapshot, envelope)) continue
        val previous = entries[envelope.id]
        put(
            envelope.id,
            when {
                previous == null -> Entry(envelope, offered = null, generation = 1)
                sameVersion(previous.desired, envelope) -> previous
                else -> previous.with(desired = envelope, generation = nextGeneration(previous.generation))
            },
        )
    }
}

internal fun SyncJournal.owedCopies(
    isPrimaryAbsent: (UUID) -> Boolean,
    installedHashes: Map<UUID, String>,
): ConflictPrerequisiteRecovery {
    val sources = ArrayList<SyncEnvelope>()
    val evidence = ArrayList<SyncEnvelope>()
    val held = HashMap<UUID, SyncEnvelope>()
    val absent = HashSet<UUID>()
    for (dependency in conflictDependencies.values) {
        val owed = dependency.requirements.values.filter { requirement ->
            val snapshot = requirement.snapshot
            val installed = installedHashes[requirement.copyId]
            requirement.carrierValue != null && snapshot != null && !requirement.isAccepted &&
                (installed == null || requirement.isMissingFromRecovery || hashOrNull(snapshot) != installed) &&
                entry(requirement.copyId)?.desired?.deleted != true &&
                isPrimaryAbsent(requirement.copyId)
        }
        if (owed.isEmpty()) continue
        sources.add(SyncJournal.carrying(dependency.sourceSnapshot, owed))
        for (requirement in owed) {
            requirement.snapshot?.let(evidence::add)
            absent.add(requirement.copyId)
            entry(requirement.copyId)?.let { held[requirement.copyId] = it.desired }
        }
    }
    return ConflictPrerequisiteRecovery(sources.sortedWith(SyncJournal.byId), evidence.sortedWith(SyncJournal.byId), held, absent)
}

internal fun JournalDraft.tombstoneDeletedCopies(
    current: Map<UUID, SyncEnvelope>,
    installedHashes: Map<UUID, String>,
    confirmed: SyncBase,
    deviceId: String,
    now: Double,
) {
    for ((sourceId, dependency) in dependencies) {
        for (requirement in dependency.requirements.values) {
            val snapshot = requirement.snapshot ?: continue
            val installed = installedHashes[requirement.copyId] ?: continue
            if (requirement.isAccepted || requirement.isMissingFromRecovery || snapshot.envelopeHash() != installed) continue

            val occupant = current[requirement.copyId]
            if (occupant != null && !occupant.deleted) {
                if (!hasProvenance(occupant, sourceId, requirement)) malformed()
                continue
            }
            val previous = entries[requirement.copyId]
            if (previous != null && previous.desired.deleted) continue
            val known = confirmed.envelope(requirement.copyId)
            if (known != null && !known.deleted && !hasProvenance(known, sourceId, requirement)) malformed()

            val source = newestLive(previous?.desired, known, snapshot) ?: snapshot
            val evidence = listOfNotNull(previous?.desired, previous?.offered?.envelope, known, snapshot).map { it.hlc }
            val tombstone = source.tombstoned(clockAfter(evidence, deviceId, now), deviceId)
            put(
                requirement.copyId,
                previous?.with(desired = tombstone, generation = nextGeneration(previous.generation))
                    ?: Entry(tombstone, offered = null, generation = 1),
            )
        }
    }
}

// Crash repair of offers

internal fun JournalDraft.rebaseSourceOffers(confirmed: SyncBase) {
    for ((sourceId, dependency) in dependencies.toList()) {
        val offered = dependency.sourceOffered ?: continue
        val version = confirmed.recordVersion(sourceId) ?: continue
        if (offered.recordVersion == version || !sameVersion(offered.envelope, confirmed.envelope(sourceId))) continue
        put(sourceId, dependency.with(sourceOffered = Offered(offered.envelope, offered.generation, version)))
    }
}

internal fun JournalDraft.recoverAcceptedCopies(confirmed: SyncBase) {
    for ((sourceId, dependency) in dependencies.toList()) {
        val requirements = dependency.requirements.mapValues { (_, requirement) ->
            val offered = requirement.offered
            val version = confirmed.recordVersion(requirement.copyId)
            if (requirement.isAccepted || offered == null || version == null ||
                !sameVersion(requirement.snapshot, offered.envelope) ||
                !sameVersion(offered.envelope, confirmed.envelope(requirement.copyId))
            ) {
                requirement
            } else {
                requirement.with(offered = null, acceptedRecordVersion = version)
            }
        }
        if (requirements != dependency.requirements) put(sourceId, dependency.with(requirements = requirements))
    }
}
