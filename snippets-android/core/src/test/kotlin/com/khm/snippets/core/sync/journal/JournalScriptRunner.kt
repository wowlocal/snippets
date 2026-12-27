package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/** One step of a replayed script, as the Swift tool prints it: `<error or ->|<readable>|<digest or dump>`. */
internal data class JournalStep(val error: String, val readable: Boolean, val state: String) {
    override fun toString(): String = "$error|${if (readable) 1 else 0}|$state"

    companion object {
        fun parse(text: String): JournalStep {
            val (error, readable, state) = text.split("|", limit = 3)
            return JournalStep(error, readable == "1", state)
        }
    }
}

/**
 * The Kotlin half of the differential: `Driver` in
 * `tools/swift-interop/checks/journal-differential`, operation for operation.
 */
internal class JournalScriptRunner(private val pool: List<SyncEnvelope>) {

    var journal: SyncJournal = SyncJournal.EMPTY
        private set
    private var base = SyncBase.EMPTY
    private val current = HashMap<UUID, SyncEnvelope>()
    private var offered = emptyList<SyncEnvelope>()
    private var accepted = emptySet<UUID>()
    private var reviewed: SyncBase? = null

    fun step(op: JsonObject, dump: Boolean = false): JournalStep {
        val name = op.getValue("op").jsonPrimitive.content
        val error = try {
            run(name, op)
            "-"
        } catch (_: MergeFailure.MalformedContentConflict) {
            "malformedContentConflict"
        }
        val state = dump()
        return JournalStep(error, isReadable(), if (dump) state else digest(state))
    }

    private fun isReadable(): Boolean = try {
        SyncJournalCodec.decode(SyncJournalCodec.encode(journal)) == journal
    } catch (_: SyncJournalCodec.EncodeFailure) {
        false
    }

    /**
     * Whether [op] makes the journal look for restored conflict pairs and there are two
     * copies of one source without an edge. Swift then orders only one of them.
     */
    fun findsSeveralCopiesOfOneSource(op: JsonObject): Boolean {
        val library = when (op.getValue("op").jsonPrimitive.content) {
            "deps", "account", "library", "rekey" -> current
            "reviewed" -> current + (reviewed?.envelopes ?: return false)
            else -> return false
        }
        val sources = library.values.filter { !it.deleted && ConflictCopies.hasValidConflictCopyIdentity(it) }
            .map { ConflictCopies.conflictCopyProvenance(it)!!.sourceId }.filter { journal.dependency(it) == null }
        return sources.size != sources.toSet().size
    }

    /**
     * Whether [op] can make Swift take something it never saw for something deleted: a
     * conflict copy that was published or fetched before it reached the library, or, in a
     * recovered library, any absent member of an edge.
     */
    fun meetsAnUnseenRecord(op: JsonObject): Boolean {
        val name = op.getValue("op").jsonPrimitive.content
        val recovers = name == "library" || name == "reviewed" && reviewed?.preRecoveryConfirmedEnvelopes == null
        return journal.conflictDependencies.any { (sourceId, edge) ->
            recovers && sourceId !in current || edge.requirements.values.any { requirement ->
                requirement.copyId !in current && journal.entry(requirement.copyId) == null &&
                    (recovers || !requirement.hasReachedLibrary)
            }
        }
    }

    /**
     * Whether [op] recovers a library that lacks or has something else than what the journal
     * still wants to send: an unanswered offer, a frozen conflict copy, or a member of an edge.
     * Swift takes the first two for the ancestor of an older copy, and the third for deleted.
     */
    fun recoversAnOlderLibrary(op: JsonObject): Boolean {
        val isReview = op.getValue("op").jsonPrimitive.content == "reviewed"
        val library = when {
            isReview -> reviewed?.takeIf { it.preRecoveryConfirmedEnvelopes == null }?.envelopes ?: return false
            op.getValue("op").jsonPrimitive.content == "library" -> current
            else -> return false
        }
        val hasOtherOffer = isReview && journal.entries.any { (id, entry) ->
            val offered = entry.offered?.envelope
            offered != null && library[id]?.let { !samePayload(offered, it) } == true
        }
        val hasOtherCopy = journal.conflictDependencies.values.any { edge ->
            edge.requirements.values.any { it.carrierValue == null && library[it.copyId]?.let { copy -> !sameVersion(it.snapshot, copy) } == true }
        }
        val lacksMember = isReview && journal.entries.any { (id, entry) ->
            !entry.reviewedLocalSnapshotKnown && id !in current && (journal.dependency(id) != null || id in journal.copyOwners)
        }
        return hasOtherOffer || hasOtherCopy || lacksMember
    }

    /**
     * Whether [op] meets a restored conflict pair whose copy the backend has in another live
     * version. Swift orders the pair again, and sends this device's version before the source.
     */
    fun meetsAPreservedCopy(op: JsonObject): Boolean = op.getValue("op").jsonPrimitive.content == "deps" && current.values.any { copy ->
        if (copy.deleted || !ConflictCopies.hasValidConflictCopyIdentity(copy)) return@any false
        val source = current[ConflictCopies.conflictCopyProvenance(copy)!!.sourceId]
        val known = base.envelope(copy.id)
        source != null && !source.deleted && journal.dependency(source.id) == null && known != null && !known.deleted &&
            !sameVersion(copy, known) && !sameVersion(copy, journal.entry(copy.id)?.desired)
    }

    /**
     * Whether the last operation counted a later version of a conflict copy, already
     * confirmed, as the preservation of its frozen first version. Swift sends the first one
     * again, over the later one.
     */
    fun acceptedALaterCopy(before: SyncJournal): Boolean = journal.conflictDependencies.any { (id, edge) ->
        edge.requirements.values.any { requirement ->
            requirement.isAccepted && before.dependency(id)?.requirements?.get(requirement.fingerprint)?.isAccepted != true &&
                !sameVersion(requirement.snapshot, base.envelope(requirement.copyId))
        }
    }

    /**
     * Whether [op] reads the library while the copies of an edge have arrived and its source, which
     * was never offered, is known to nobody. Kotlin drops the edge; Swift keeps it for good, and a
     * deletion of the copy waits behind it.
     */
    fun meetsAnEdgeWithoutSource(op: JsonObject): Boolean =
        op.getValue("op").jsonPrimitive.content == "intent" && journal.conflictDependencies.any { (id, edge) ->
            edge.copiesAccepted && edge.sourceOffered == null && id !in current && journal.entry(id) == null && base.envelope(id) == null
        }

    /**
     * Whether the source of an edge is deleted, confirmed and without an offer. Kotlin
     * publishes the tombstone again; Swift the snapshot from before the deletion, or nothing.
     */
    val releasesConfirmedTombstone: Boolean
        get() = journal.conflictDependencies.any { (id, edge) ->
            edge.copiesAccepted && edge.sourceOffered == null && journal.entry(id) == null && base.envelope(id)?.deleted == true
        }

    /**
     * Whether the base has the source offer of an edge that still waits for its receipt.
     * Kotlin repeats exactly that offer. Swift goes on to the desired state, or without
     * one back to the frozen snapshot, and may have no offer for either.
     */
    val waitsForSourceReceipt: Boolean
        get() = journal.conflictDependencies.any { (id, edge) ->
            edge.copiesAccepted && edge.sourceOffered != null && sameVersion(edge.sourceOffered?.envelope, base.envelope(id))
        }

    private fun pending(): List<SyncEnvelope> = journal.pending(base).onEach {
        check(journal.dependency(it.id) == null || !ConflictCopies.hasUnresolvedContentConflict(it)) { "an edge publishes an unresolved source" }
    }

    private fun run(name: String, op: JsonObject) {
        fun envelope(key: String) = pool[op.getValue(key).jsonPrimitive.int]
        fun envelopes(key: String) = op.getValue(key).jsonArray.map { pool[it.jsonPrimitive.int] }
        fun ids(key: String) = op[key]?.jsonArray?.map { UUID.fromString(it.jsonPrimitive.content) } ?: emptyList()
        fun flag(key: String) = op[key]?.jsonPrimitive?.boolean ?: false
        fun text(key: String) = op[key]?.jsonPrimitive?.content
        fun selected(values: List<SyncEnvelope>): List<SyncEnvelope> {
            val mask = op.getValue("mask").jsonPrimitive.int
            return values.filterIndexed { index, _ -> mask shr (index % 16) and 1 == 1 }
        }
        val device = text("device") ?: ""
        val now = AppleTime.fromUnixSeconds((op["now"]?.jsonPrimitive?.int ?: 0) / 1000.0)
        val before = journal

        journal = when (name) {
            "put" -> before.also { current[envelope("e").id] = envelope("e") }
            "drop" -> before.also { current.remove(ids("ids")[0]) }
            "fetch" -> before.also { base = base.recordingConfirmed(envelope("e"), text("version")?.let(::version)) }
            "deps" -> {
                val receipts = if (flag("accepted")) accepted else emptySet()
                if (flag("accepted")) accepted = emptySet()
                before.reconcileDependencies(current, base, receipts, discoverSecureCarriers = !flag("blind"))
            }
            "intent" -> before.reconcile(current, base, device, now, ids("ids").toSet())
            "offer" -> {
                offered = selected(pending())
                before.markOffered(offered, base)
            }
            "accept" -> before.also {
                val chosen = selected(offered)
                base = base.recordingConfirmed(chosen.mapIndexed { index, e -> SyncBase.Confirmation(e, version("${text("version")}-$index")) })
                accepted = accepted + chosen.map { it.id }
            }
            "ack" -> before.acknowledge(accepted, base)
            "ackIDs" -> before.acknowledge(ids("ids"), base)
            "reject" -> before.reject(offered.map { it.id }.filter { it !in accepted })
            "stage" -> before.stageConflictDependency(envelope("e"), envelopes("copies"))
            "evidence" -> before.recordConflictCopyEvidence(envelopes("copies"))
            "hold" -> before.holdPostPrerequisiteCopyIntents(current.values)
            "clean" -> {
                val resolutions = before.carrierResolutions(current)
                before.beginCarrierResolutions(resolutions).also {
                    if (flag("apply")) for (resolution in resolutions) current[resolution.sourceId] = resolution.resolvedEnvelope
                }
            }
            "rebase" -> before.rebaseIdenticalSourceOffers(base)
            "recover" -> before.recoverAcceptedPrerequisiteOffers(base)
            "absence" -> {
                val hashes = before.conflictDependencies.values.flatMap { it.requirements.values }.mapNotNull { it.snapshot }
                    .associate { it.id to if (flag("stale")) "0".repeat(64) else it.envelopeHash() }
                before.reconcileInstalledConflictPrerequisiteAbsence(current, hashes, base, device, now)
            }
            "account" -> before.prepareForAccountChange(current, base, device, now).also { base = SyncBase.EMPTY }
            "library" -> before.prepareForNonDestructiveLibraryRecovery(current, base, device, now).also { base = SyncBase.EMPTY }
            "rekey" -> before.prepareForTransportRekey(current, base).withReviewFactsOf(before).also { base = SyncBase(recordVersions = base.recordVersions) }
            "review" -> before.also {
                reviewed = SyncBase(
                    envelopes = HashMap(current), journalEstablished = true, requiresNonDestructiveLibraryMerge = true,
                    nonDestructiveMergeMode = SyncBase.NonDestructiveMergeMode.REVIEWED_LOCAL_SNAPSHOT,
                    preRecoveryConfirmedEnvelopes = if (flag("prior")) base.envelopes else null, nonDestructiveReviewId = ids("ids")[0],
                )
                base = SyncBase.EMPTY
            }
            "reviewed" -> reviewed?.let { before.reconcileAfterReviewedLocalSnapshot(current, it, device, now) } ?: before
            "mark" -> before.markReviewedLocalSnapshot(current.values)
            "replace" -> before.replaceReviewedLocalSnapshot(current.values)
            "forget" -> before.forgetSecureIntent(ids("ids").toSet())
            "reload" -> try {
                SyncJournalCodec.decode(SyncJournalCodec.encode(before))
            } catch (_: SyncJournalCodec.EncodeFailure) {
                before
            }
            else -> error("unknown operation $name")
        }
    }

    /**
     * A rekey here also keeps what the base had confirmed, as review facts of the entries
     * (of an edge's records too, which have an entry only for that), and Swift forgets it. They are taken off, so that the rest of the script stays
     * comparable; `SyncJournalTest` holds the difference.
     */
    private fun SyncJournal.withReviewFactsOf(before: SyncJournal): SyncJournal = SyncJournal(
        entries.filter { (id, entry) -> before.entry(id) != null || entry.offered != null }.mapValues { (id, entry) ->
            val old = before.entry(id)
            SyncJournal.Entry(
                entry.desired, entry.offered, entry.generation, old?.reviewedLocalAncestor,
                old?.reviewedLocalSnapshotKnown ?: false, old?.preReviewMergeAncestor, old?.preReviewOffer,
            )
        },
        conflictDependencies, reviewedRecoveryFingerprint, arrivals.values,
    )

    private fun dump(): String {
        val lines = ArrayList<String>()
        // Swift keeps one older ancestor, and an unresolved offer replaces the confirmed one.
        for ((id, entry) in journal.entries.toSortedMap(ConflictCopies.idOrder)) {
            lines += "E $id g${entry.generation} d${short(entry.desired)} o${text(entry.offered)} " +
                "r${if (entry.reviewedLocalSnapshotKnown) 1 else 0}:${short(entry.reviewedLocalAncestor)} p${short(entry.preReviewOffer ?: entry.preReviewMergeAncestor)}"
        }
        for ((id, dependency) in journal.conflictDependencies.toSortedMap(ConflictCopies.idOrder)) {
            lines += "D $id s${short(dependency.sourceSnapshot)} o${text(dependency.sourceOffered)}"
            for ((fingerprint, requirement) in dependency.requirements.toSortedMap()) {
                val carrier = requirement.carrierValue?.let { SyncEnvelope.sha256Hex(CanonicalJson.encode(it)).take(8) } ?: "-"
                lines += "R ${fingerprint.take(12)} ${requirement.copyId} c$carrier s${short(requirement.snapshot)} " +
                    "o${text(requirement.offered)} a${text(requirement.acceptedRecordVersion)}"
            }
        }
        lines += "F ${journal.reviewedRecoveryFingerprint ?: "-"}"
        for (envelope in pending()) lines += "P ${envelope.id} ${short(envelope)} ${text(journal.offeredSnapshot(envelope))}"
        // Swift also counts the source of a losing version that waits to be sealed.
        val unapplied = journal.conflictDependencies.filter { (id, edge) ->
            id !in journal.entries && id !in journal.copyOwners && edge.sourceOffered == null && edge.requirements.values.any { it.snapshot == null }
        }.mapValues { it.value.sourceSnapshot }
        val knowledge = (journal.projectionKnowledge(base).envelopes + unapplied).toSortedMap(ConflictCopies.idOrder)
        for ((id, envelope) in knowledge) lines += "K $id ${short(envelope)}"
        for (resolution in journal.carrierResolutions(current)) {
            lines += "C ${resolution.sourceId} ${resolution.expected.size} ${short(resolution.resolvedEnvelope)}"
        }
        for (source in journal.carrierSourcesAwaitingMaterialization) lines += "A ${source.id} ${short(source)}"
        val recovery = journal.conflictPrerequisiteRecovery({ it !in current })
        for (source in recovery.sources) lines += "N ${source.id} ${short(source)}"
        for (copy in recovery.evidence) {
            lines += "n ${copy.id} ${short(copy)} ${short(recovery.heldIntents[copy.id])} ${copy.id in recovery.expectedAbsentIds}"
        }
        for ((id, envelope) in journal.heldConflictCopyIntents(current.keys).toSortedMap(ConflictCopies.idOrder)) lines += "H $id ${short(envelope)}"
        val occupantsValid = try {
            journal.validateDependencyOccupants(current)
            true
        } catch (_: MergeFailure) {
            false
        }
        lines += "W ${journal.hasFrozenConflictPrerequisitesAwaitingPrimaryCheck} " +
            "${journal.activeConflictPrerequisiteCopyIds.size} $occupantsValid"
        return lines.joinToString("\n")
    }

    private fun version(text: String) = SyncRecordVersion(text.toByteArray())
    private fun short(envelope: SyncEnvelope?): String = envelope?.envelopeHash()?.take(12) ?: "-"
    private fun text(version: SyncRecordVersion?): String = version?.let { String(it.data) } ?: "-"
    private fun text(offered: SyncJournal.Offered?): String =
        offered?.let { "${it.generation}:${short(it.envelope)}:${text(it.recordVersion)}" } ?: "-"

    companion object {
        fun digest(state: String): String = SyncEnvelope.sha256Hex(state.toByteArray()).take(16)
    }
}
