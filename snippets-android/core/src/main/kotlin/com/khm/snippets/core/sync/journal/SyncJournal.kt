package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.Collections
import java.util.UUID

/**
 * The durable record of outbound intent (`SyncJournal`, stored in a provider's
 * `journal.json`): what this device still has to publish, and what it must never lose or
 * bring back.
 *
 * [SyncBase] says what the backend has confirmed. The journal holds the two states a
 * request and a response cannot reconstruct after a crash:
 *
 * - **desired**: the latest state seen in the local library, an explicit tombstone for a
 *   deletion included;
 * - **offered**: the exact snapshot handed to the transport whose acknowledgement is
 *   still ambiguous.
 *
 * An unresolved offer is never replaced by a newer desired value. It is proved confirmed
 * by the base ([acknowledge]), disproved by an authoritative fetch ([reject]), or
 * submitted again, byte for byte and with the compare-and-swap token it was first sent
 * with. That fence is what makes a create, an edit and a delete safe when the server
 * commits and the process dies before it hears so.
 *
 * ## Conflict copies come before their source
 *
 * When a merge preserves a losing body, that body must exist on the backend as a record
 * of its own before the source may be published without it. [conflictDependencies] holds
 * one edge per source, with one [ConflictRequirement] per losing body. The order is:
 *
 * 1. [stageConflictDependency], durable before the merged records reach the library;
 * 2. for a secure loser, [recordConflictCopyEvidence]: the exact sealed copy, durable
 *    before it is installed ([conflictPrerequisiteRecovery] after a crash);
 * 3. every copy is offered and **accepted**: that exact snapshot, with the version the
 *    backend returned. A later value with the same provenance proves nothing;
 * 4. [carrierResolutions] and [beginCarrierResolutions]: the sealed losing body leaves
 *    the source's `x`;
 * 5. the source is offered and accepted;
 * 6. [reconcileDependencies], given that acceptance and once every copy was seen in the
 *    library, removes the edge.
 *
 * Until step 6 the edge alone decides what is published under the source's id and the
 * copies' ids ([pending]). Edits and deletions the user makes meanwhile are kept as
 * ordinary desired intent and released afterwards.
 *
 * ## A value
 *
 * Immutable; every operation returns a new journal, or this one when nothing changed.
 * The engine changes a candidate, writes it ([SyncJournalFile]) and only then publishes
 * it. The orders that matter:
 *
 * - offers durable **before** any transport call;
 * - the base that records an acceptance durable **before** [acknowledge];
 * - a staged dependency durable **before** the merged records are applied;
 * - the journal durable **before** the library trims its install receipts to
 *   [activeConflictPrerequisiteCopyIds].
 *
 * Every step may be repeated after a crash.
 *
 * ## Failures
 *
 * An operation that finds the dependency graph and the records contradicting each other
 * throws [MergeFailure.MalformedContentConflict] (or [CanonicalJson.Failure] for an
 * envelope that has no canonical form). Nothing has changed then, the journal being a
 * value; the engine stops with `localLibraryQuarantined` and applies nothing.
 *
 * ## Compared with Swift
 *
 * This app reads and writes only [CURRENT_SCHEMA_VERSION], so there is no `schemaVersion`
 * member and no dependency migration. `modifiedAt` is not kept: nothing reads it. Where
 * Swift walks a dictionary in an order that decides the result, the choice here is fixed
 * and stated at the operation.
 *
 * The Swift journal can lose or strand a change in a few histories (a round that dies or
 * misses its compare-and-swap between staging and applying, a repair after an offer that
 * never arrived, a lost reply to a source's release), or bring back a snippet the user has
 * deleted (a round that dies between the library and the base). The differences that close them are
 * stated at [ConflictRequirement.hasReachedLibrary], [mergeAncestor], [pending] and
 * [reconcileDependencies]. None of them changes the bytes of a record; they decide when it
 * is published and whether its absence is a deletion.
 */
class SyncJournal private constructor(
    /** Ordinary intent by record id. Unmodifiable. */
    val entries: Map<UUID, Entry>,
    /** Copy-before-source edges by source id. Unmodifiable. */
    val conflictDependencies: Map<UUID, ConflictDependency>,
    /**
     * The identity of the reviewed snapshot ([SyncBase.nonDestructiveReviewFingerprint])
     * the entries' review facts belong to. Another explicit review replaces all of them.
     */
    val reviewedRecoveryFingerprint: String?,
    /**
     * Fetched versions that are being written to the library exactly as they came, by record
     * id, until the base records them or a [reconcile] finds something else in their place. The
     * library files keep neither a clock nor `x`. If the process dies between the two writes,
     * this is what tells such a record from an edit the user made, and its deletion from one of
     * an older version, and gives a conflict copy its provenance back. Unmodifiable.
     */
    val arrivals: Map<UUID, SyncEnvelope>,
) {

    /** One snapshot as it was handed to the transport. */
    class Offered(
        val envelope: SyncEnvelope,
        /** The desired generation this snapshot came from. A later edit moves [Entry.generation] on and leaves this. */
        val generation: Long,
        /**
         * The backend generation this offer replaces, `null` to create. It belongs to the
         * offered bytes: after a fetched B/V2 is recorded, a crash may leave an older
         * offer A here. Retrying A with V2 would pass compare-and-swap and overwrite B;
         * with its own V1 it conflicts, safely.
         */
        val recordVersion: SyncRecordVersion? = null,
    ) {
        override fun equals(other: Any?): Boolean =
            this === other || (
                other is Offered && generation == other.generation && recordVersion == other.recordVersion &&
                    equalEnvelopes(envelope, other.envelope)
                )

        override fun hashCode(): Int = envelope.hashCode() * 31 + generation.hashCode()

        override fun toString(): String = "Offered($envelope, generation=$generation, recordVersion=$recordVersion)"
    }

    /** The outbound state of one record. */
    class Entry(
        val desired: SyncEnvelope,
        val offered: Offered?,
        /** Counts the versions of [desired], from 1. */
        val generation: Long,
        /**
         * The exact primary value an explicit Repair or Check Again accepted. It says
         * nothing about the backend. It proves that a later absence is a deletion the
         * user made, and stays the merge ancestor until that intent is acknowledged.
         */
        val reviewedLocalAncestor: SyncEnvelope? = null,
        /** Whether an explicit review covered this id. With no [reviewedLocalAncestor] the reviewed state was absence, not "unknown". */
        val reviewedLocalSnapshotKnown: Boolean = reviewedLocalAncestor != null,
        /** What the backend had confirmed before the review, when that was still readable. */
        val preReviewMergeAncestor: SyncEnvelope? = null,
        /** A version the backend may hold, or may never have seen: the offer that was unresolved at the review. */
        val preReviewOffer: SyncEnvelope? = null,
        /** What [desired] was made of, when the base does not have that yet. Not in Swift. */
        val seen: Seen? = null,
    ) {
        /** Whether a review saw this record alive. */
        val reviewedLocalExistence: Boolean get() = reviewedLocalSnapshotKnown && reviewedLocalAncestor != null

        /**
         * The version of the backend this device has seen last, given what is [confirmed]:
         * [Seen.version] until the base has moved. The clocks cannot tell which is the later
         * one, as every device has its own.
         */
        internal fun knownVersion(confirmed: SyncEnvelope?): SyncEnvelope? =
            seen?.takeIf { it.isAbove(confirmed) }?.version ?: confirmed

        internal fun with(
            desired: SyncEnvelope = this.desired,
            offered: Offered? = this.offered,
            generation: Long = this.generation,
            seen: Seen? = this.seen,
        ): Entry =
            if (desired === this.desired && offered === this.offered && generation == this.generation && seen === this.seen) {
                this
            } else {
                Entry(
                    desired, offered, generation, reviewedLocalAncestor, reviewedLocalSnapshotKnown, preReviewMergeAncestor,
                    preReviewOffer, seen,
                )
            }

        internal fun withReview(
            ancestor: SyncEnvelope?,
            known: Boolean,
            preReviewMergeAncestor: SyncEnvelope? = null,
            preReviewOffer: SyncEnvelope? = null,
        ): Entry = Entry(desired, offered, generation, ancestor, known, preReviewMergeAncestor, preReviewOffer)

        override fun equals(other: Any?): Boolean =
            this === other || (
                other is Entry && generation == other.generation &&
                    reviewedLocalSnapshotKnown == other.reviewedLocalSnapshotKnown &&
                    offered == other.offered && seen == other.seen &&
                    equalEnvelopes(desired, other.desired) &&
                    equalEnvelopes(reviewedLocalAncestor, other.reviewedLocalAncestor) &&
                    equalEnvelopes(preReviewMergeAncestor, other.preReviewMergeAncestor) &&
                    equalEnvelopes(preReviewOffer, other.preReviewOffer)
                )

        override fun hashCode(): Int = desired.hashCode() * 31 + generation.hashCode()

        override fun toString(): String = "Entry(desired=$desired, offered=$offered, generation=$generation)"
    }

    /**
     * A fetched [version] that was in the library and that the user has changed or deleted,
     * while the base still had what [confirmedHash] is the envelope hash of (`null`: nothing).
     */
    class Seen(val version: SyncEnvelope, val confirmedHash: String?) {
        /** Whether the base still has what it had then. Nothing is only equal to nothing, not to what has no hash. */
        internal fun isAbove(confirmed: SyncEnvelope?): Boolean =
            if (confirmed == null) confirmedHash == null else confirmedHash != null && confirmedHash == hashOrNull(confirmed)

        override fun equals(other: Any?): Boolean =
            this === other || other is Seen && confirmedHash == other.confirmedHash && equalEnvelopes(version, other.version)

        override fun hashCode(): Int = version.hashCode()
    }

    /**
     * One losing body that must be a backend record of its own before its source may stop
     * carrying it.
     *
     * @throws IllegalArgumentException when neither [snapshot] nor [carrierValue] is
     *   given, or an offer or acceptance without the [snapshot] it is about.
     */
    class ConflictRequirement(
        /** `ConflictCopies.copyId(source, fingerprint)`. Reserved until the edge is gone. */
        val copyId: UUID,
        val fingerprint: String,
        /**
         * For a secure loser: the exact value of the source's member [carrierKey] that
         * still holds the body. `null` for an ordinary copy, which needs no carrier, and
         * once the carrier has been removed from the source.
         */
        val carrierValue: JsonValue? = null,
        /**
         * The copy as it must first be published (C0). Frozen: it stays when the user
         * edits or deletes the copy, so the losing body is preserved before either is.
         * `null` while a secure copy has not been sealed yet.
         */
        val snapshot: SyncEnvelope? = null,
        /** The offer of [snapshot], kept apart from [Entry.offered] so that ordinary intent cannot replace it. */
        val offered: Offered? = null,
        /**
         * The version the backend had when it was known to hold [snapshot], or a later live
         * version of the same copy. It stays when the backend moves on.
         */
        val acceptedRecordVersion: SyncRecordVersion? = null,
        /**
         * Whether the copy was ever seen in the primary library. Until then its absence
         * there is a round that died before it applied the merge, not a deletion.
         */
        val hasReachedLibrary: Boolean = false,
        /**
         * Whether the copy was not in a library file that took the place of a lost one, and has
         * not been in the library since. Then neither the sidecar nor an install receipt, which
         * both remember it from the lost file, proves that the user deleted it. Not in Swift.
         */
        val isMissingFromRecovery: Boolean = false,
    ) {
        init {
            require(snapshot != null || carrierValue != null) { "a requirement holds its losing body or the carrier of it" }
            require(snapshot != null || (offered == null && acceptedRecordVersion == null)) { "only a frozen copy is offered" }
        }

        /** The member of the source's `x` that carries a secure loser: `contentConflict.v1.<fingerprint>`. */
        val carrierKey: String get() = ConflictCopies.CONTENT_CONFLICT_V1_EXTENSION_PREFIX + fingerprint

        /** Whether the losing body is preserved on the backend, so that the source may go out. */
        val isAccepted: Boolean get() = acceptedRecordVersion != null

        /**
         * Whether [snapshot] can never be sent: the longer name and the provenance of a copy can
         * take a text over the wire budget that was just below it. The copy is then in this
         * library only, and the source waits, until the user makes it smaller or deletes it;
         * what the user made of it is published in its place. (Swift stops sync.)
         */
        val isTooLargeToSend: Boolean by lazy { !isAccepted && snapshot != null && ConflictCopies.exceedsWireBudget(snapshot) }

        internal fun with(
            carrierValue: JsonValue? = this.carrierValue,
            snapshot: SyncEnvelope? = this.snapshot,
            offered: Offered? = this.offered,
            acceptedRecordVersion: SyncRecordVersion? = this.acceptedRecordVersion,
            hasReachedLibrary: Boolean = this.hasReachedLibrary,
            isMissingFromRecovery: Boolean = this.isMissingFromRecovery,
        ): ConflictRequirement = ConflictRequirement(
            copyId, fingerprint, carrierValue, snapshot, offered, acceptedRecordVersion, hasReachedLibrary, isMissingFromRecovery,
        )

        override fun equals(other: Any?): Boolean =
            this === other || (
                other is ConflictRequirement && copyId == other.copyId && fingerprint == other.fingerprint &&
                    SwiftSemantics.optionalValuesEqual(carrierValue, other.carrierValue) &&
                    equalEnvelopes(snapshot, other.snapshot) && offered == other.offered &&
                    acceptedRecordVersion == other.acceptedRecordVersion && hasReachedLibrary == other.hasReachedLibrary &&
                    isMissingFromRecovery == other.isMissingFromRecovery
                )

        override fun hashCode(): Int = copyId.hashCode()

        override fun toString(): String =
            "ConflictRequirement(copyId=$copyId, carrier=${carrierValue != null}, snapshot=${snapshot != null}, " +
                "offered=${offered != null}, accepted=$isAccepted, reachedLibrary=$hasReachedLibrary)"
    }

    /** The edge of one source: it waits for every one of [requirements], which are keyed by fingerprint. */
    class ConflictDependency(
        /**
         * The newest source state known, with every secure carrier that is still needed.
         * It is recovery material: a crash between staging and applying leaves the only
         * copy of a sealed losing body here.
         */
        val sourceSnapshot: SyncEnvelope,
        requirements: Map<String, ConflictRequirement>,
        /**
         * The source as first offered after every copy was accepted. Kept apart so that a
         * later edit or deletion can be desired while this one is retried exactly.
         */
        val sourceOffered: Offered? = null,
    ) {
        val requirements: Map<String, ConflictRequirement> = Collections.unmodifiableMap(LinkedHashMap(requirements))

        /** Whether the source may be published: there is a losing body, and every one was accepted. */
        val copiesAccepted: Boolean get() = requirements.isNotEmpty() && requirements.values.all { it.isAccepted }

        internal fun with(
            sourceSnapshot: SyncEnvelope = this.sourceSnapshot,
            requirements: Map<String, ConflictRequirement> = this.requirements,
            sourceOffered: Offered? = this.sourceOffered,
        ): ConflictDependency = ConflictDependency(sourceSnapshot, requirements, sourceOffered)

        override fun equals(other: Any?): Boolean =
            this === other || (
                other is ConflictDependency && equalEnvelopes(sourceSnapshot, other.sourceSnapshot) &&
                    sourceOffered == other.sourceOffered && requirements == other.requirements
                )

        override fun hashCode(): Int = sourceSnapshot.hashCode()

        override fun toString(): String =
            "ConflictDependency(source=${sourceSnapshot.id}, requirements=${requirements.size}, sourceOffered=${sourceOffered != null})"
    }

    /** What [stageConflictDependency] is given for one source. */
    class Edge(val source: SyncEnvelope, val copies: List<SyncEnvelope>)

    /**
     * A conditional cleanup of the primary library: remove exactly these members from the
     * latest version of the source and leave every other member and field alone.
     */
    class ConflictCarrierResolution(
        val sourceId: UUID,
        /** The members to remove, with the value each must still have. */
        val expected: Map<String, JsonValue>,
        /** The source as it will read. A comparison token: never write it over a newer edit. */
        val resolvedEnvelope: SyncEnvelope,
    ) {
        override fun toString(): String = "ConflictCarrierResolution(sourceId=$sourceId, members=${expected.size})"
    }

    /** What the primary library still has to receive after a crash. See [conflictPrerequisiteRecovery]. */
    class ConflictPrerequisiteRecovery(
        /** Carrier-bearing sources, by id. Only for authenticating [evidence]; they are not applied. */
        val sources: List<SyncEnvelope>,
        /** The exact frozen copies to install, by id. */
        val evidence: List<SyncEnvelope>,
        /** Later intent for the same ids, to be applied in the same transaction, after the copies. */
        val heldIntents: Map<UUID, SyncEnvelope>,
        /**
         * The ids that must still be absent from the primary library when the transaction
         * runs. (Swift passes the expected state of each; it is always "absent".)
         */
        val expectedAbsentIds: Set<UUID>,
    ) {
        val isEmpty: Boolean get() = sources.isEmpty()

        override fun toString(): String = "ConflictPrerequisiteRecovery(copies=${evidence.size}, held=${heldIntents.size})"
    }

    /** Which requirement reserves a copy id. */
    internal class CopyOwner(val sourceId: UUID, val fingerprint: String)

    internal val copyOwners: Map<UUID, CopyOwner> by lazy { copyOwners(conflictDependencies) }

    // Reading

    fun entry(id: UUID): Entry? = entries[id]

    fun dependency(sourceId: UUID): ConflictDependency? = conflictDependencies[sourceId]

    /** Whether [copyId] is the copy of an unfinished conflict that was in the primary library. */
    internal fun hasSeenCopyInLibrary(copyId: UUID): Boolean = copyOwners[copyId]?.let {
        conflictDependencies.getValue(it.sourceId).requirements.getValue(it.fingerprint).hasReachedLibrary
    } ?: false

    /** Whether there is nothing in it: no entry, no edge, and no unfinished apply. */
    val isEmpty: Boolean get() = entries.isEmpty() && conflictDependencies.isEmpty() && arrivals.isEmpty()

    /**
     * What to submit now, in ascending order of the id's text.
     *
     * An unresolved offer comes before a newer desired state: skipping it would lose the
     * only ancestor that can tell this device's own echo from an independent remote edit.
     * Ids that belong to a dependency are published by its rules only (class comment). Its
     * source offer is repeated until [reconcileDependencies] is given the acceptance, also
     * when the base has it already, and newer edits of the source wait; a source whose
     * confirmed deletion is all that is left is published once more to get that acceptance.
     * (Swift moves on to the newer edit, and publishes nothing for the deletion.)
     *
     * A copy that is itself the source of another conflict has two owners. Its frozen
     * snapshot goes first; Swift offers one of the two, whichever its dictionary yields.
     * If that other conflict is sealed inside the copy, its losing version goes before both, and
     * the frozen snapshot goes without it. (Swift sends the copy with the losing version in it.)
     * As long as the backend refuses that version, the copy and its source wait as well, like the
     * source of any conflict: sent alone, the copy could replace the only other record that has the
     * text. Nothing else waits, and the engine shows why. Such a version is never too large to send:
     * a record may carry less than a record may be.
     *
     * An envelope here may be larger than any backend takes. The engine keeps those back.
     */
    fun pending(confirmed: SyncBase): List<SyncEnvelope> = pendingEnvelopes(confirmed)

    /**
     * The exact offer behind an envelope of [pending], once [markOffered] recorded it,
     * whoever owns it. The engine sends [Offered.recordVersion], never the base's current
     * one. `null` means the journal does not cover the envelope: it must not be sent.
     */
    fun offeredSnapshot(envelope: SyncEnvelope): Offered? = offerOf(envelope)

    /**
     * [confirmed] overlaid with everything the journal knows, as the ancestor and
     * extension source for projecting the local files. Never backend confirmation.
     *
     * An ambiguous offer is the tentative ancestor, since those bytes may already exist
     * remotely; the newer desired value stays in the journal and the merge takes it as
     * the local side. A dependency's frozen snapshots are included because they are the
     * only durable owner of members the library files cannot store. Not so the source of a
     * losing version that waits to be sealed: a merge with one reaches the library only after
     * that. (Swift takes it for a record of this library, and without a vault then stops.)
     */
    fun projectionKnowledge(confirmed: SyncBase): SyncBase = knowledge(confirmed)

    /**
     * The common ancestor for merging the fetched [remote] with the local state of its
     * record (in Swift inside `SyncEngine.performRound`). `null` means unknown: the merge
     * then keeps both sides of a difference.
     *
     * An echo of an unresolved offer proves that the offer was accepted, so the offer is
     * the ancestor, and a later local edit or deletion is a change to it. A record that is
     * still one of the [arrivals], apart from its clock, is not a local change either. Otherwise it is
     * what [confirmed] holds. A reviewed recovery starts from an empty base; until the
     * record is confirmed again, the entry's review facts stand in for it.
     *
     * Swift keeps one older ancestor for a review and lets an unresolved offer replace
     * the confirmed value there. If that offer never arrived, the merge takes the user's
     * edit for the ancestor and the backend's old value for the change, and the edit is
     * lost. The two are kept apart here. Swift also prefers the review facts to a value
     * confirmed after the review.
     *
     * What the user accepted in a recovered library is an ancestor only of a remote version
     * that is the same. Swift takes it for the ancestor of any: when the library was restored
     * with a body the backend never had, and the user then renamed the snippet, the merge
     * found the body unchanged here and took the older one of the backend.
     *
     * An offer without an answer may have arrived, and what is fetched may have been written
     * on top of it by someone who never saw what it replaced. If this device has that body
     * again, or still, then the offer is the ancestor, and the body is kept in a conflict. It
     * is so after a deletion that was taken back, and for a conflict copy the user has edited:
     * its first version is sent once more, over the edit, and then the edit again. The same goes
     * for the offer that was unresolved at a review. Swift takes the confirmed value, finds the
     * body here unchanged, and replaces it.
     *
     * An edit or a deletion is one of the version the user saw, also when [confirmed] does not
     * have it yet: the process may have died after that version was written to the library. The
     * entry keeps it ([Entry.seen]) until the base has it or something later. Swift takes the
     * change for one of the version before: a deleted snippet comes back on every device, and an
     * edit makes a conflict with what it was made of.
     *
     * @param local what this device has under the id.
     * @param offeredThisRound what this round submitted under the id, in case the journal
     *   has already settled it.
     */
    fun mergeAncestor(
        remote: SyncEnvelope,
        confirmed: SyncBase,
        offeredThisRound: SyncEnvelope? = null,
        local: SyncEnvelope? = entry(remote.id)?.desired,
    ): SyncEnvelope? {
        val entry = entry(remote.id)
        // Both: for a conflict copy the entry may have an offer beside the one of the edge.
        listOf(entry?.offered?.envelope, offeredThisRound).firstOrNull { sameVersion(it, remote) }?.let { return it }
        // Nobody has touched it, whatever its clock says: the library may have made that anew,
        // because the process died before the sidecar was written.
        arrivals[remote.id]?.let { if (entry != null && samePayload(it, entry.desired)) return entry.desired }
        var known = confirmed.envelope(remote.id)
        if (entry != null) known = entry.knownVersion(known)
        var offers = unansweredOffers(remote.id, confirmed.recordVersion(remote.id))
        if (known == null && entry?.reviewedLocalSnapshotKnown == true) {
            if (sameVersion(entry.preReviewOffer, remote)) return entry.preReviewOffer
            offers = offers + listOfNotNull(entry.preReviewOffer)
            known = entry.preReviewMergeAncestor ?: entry.reviewedLocalAncestor?.takeIf { sameVersion(it, remote) }
        }
        if (known == null) return firstVersionOfCopy(remote.id)
        if (local == null || local.deleted || sameVersion(remote, known)) return known
        return offers.firstOrNull { offer ->
            !EnvelopeMerge.haveSameBody(local, offer) && (offer.deleted || EnvelopeMerge.haveSameBody(local, known))
        } ?: known
    }

    /**
     * The sealed conflict copy this device has made under [id] and not published. Every device
     * that meets the conflict makes the same one, so what another has done with its own is a
     * change to it: a deletion too, which would lose to a copy that only looks new here. The
     * same goes for a copy nobody can publish as it was made.
     */
    private fun firstVersionOfCopy(id: UUID): SyncEnvelope? {
        val owner = copyOwners[id] ?: return null
        val edge = conflictDependencies.getValue(owner.sourceId)
        val requirement = edge.requirements.getValue(owner.fingerprint)
        if (requirement.isTooLargeToSend) return requirement.snapshot
        if (requirement.carrierValue == null || requirement.snapshot == null) return null
        val losing = ConflictCopies.secureContentConflictVariants(edge.sourceSnapshot).firstOrNull { it.fingerprint == owner.fingerprint }
        val hash = SwiftSemantics.get(requirement.snapshot.x, SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY)?.textOrNull
        return requirement.snapshot.takeIf { hash != null && hash == losing?.vaultContentHash }
    }

    /**
     * What may have replaced the generation [version] of a record without this device knowing.
     * An offer made for an earlier one cannot have: the backend would have refused it.
     */
    private fun unansweredOffers(id: UUID, version: SyncRecordVersion?): List<SyncEnvelope> = listOfNotNull(
        entries[id]?.offered,
        copyOwners[id]?.let { conflictDependencies.getValue(it.sourceId).requirements.getValue(it.fingerprint).offered },
        conflictDependencies[id]?.sourceOffered,
    ).filter { it.recordVersion == version }.map { it.envelope }

    // Ordinary intent

    /**
     * Folds the current library into the desired state.
     *
     * Absence becomes a deletion only when a live confirmed, offered or reviewed value
     * proves that this device has seen the record. So a fresh install creates no
     * tombstones, and a snippet created and deleted before it was ever offered leaves
     * nothing behind. A record that still carries an unresolved losing body and has no
     * edge yet is kept alive: a tombstone would destroy the only copy of that body. So is
     * a conflict copy that never reached the library: Swift publishes it from the journal,
     * finds it absent, and deletes the losing body everywhere.
     *
     * A local value older than what is already known (a restored file) is stamped above
     * it, once: repeating the call returns the same journal.
     *
     * @param current every live record of the library, keyed by its own id.
     * @param now seconds since 2001, for the clocks of tombstones and restamped records.
     * @param userInitiatedDeletionIds ids whose absence is an explicit delete action in
     *   this app's UI, noted **before** [current] was read. Their tombstones carry the
     *   hashes of the versions the action removed, which lets a peer apply them past its
     *   mass-deletion breaker.
     */
    fun reconcile(
        current: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase,
        deviceId: String,
        now: Double,
        userInitiatedDeletionIds: Set<UUID> = emptySet(),
    ): SyncJournal = change {
        reconcileIntent(current, confirmed, deviceId, now, userInitiatedDeletionIds)
        releaseEdgesWithoutSource(current, confirmed)
    }

    /**
     * Records what the user has made of the [arrivals] since. For every reading of a library
     * that is complete, before anything else is done with it: the next one does not have
     * [lastSeen] any more.
     *
     * @param lastSeen what the library is known to have held before [current]. Something else, or
     *   nothing, in the place of an arrival is a change to that only if it is here.
     */
    fun notingChangedArrivals(
        current: Map<UUID, SyncEnvelope>,
        lastSeen: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase,
        deviceId: String,
        now: Double,
    ): SyncJournal = change { noteChangedArrivals(current, lastSeen, confirmed, deviceId, now) }

    /**
     * Records that [envelopes], taken from [pending], are about to be submitted against
     * [confirmed]'s versions. Must be durable before the transport is called.
     *
     * An existing unresolved offer never changes, and an envelope that is neither the
     * current desired version nor owed by a dependency is ignored. For an id with two
     * owners (see [pending]) the copy still owed comes first.
     */
    fun markOffered(envelopes: Collection<SyncEnvelope>, confirmed: SyncBase = SyncBase.EMPTY): SyncJournal =
        change { offer(envelopes, confirmed) }

    /**
     * Clears the offers of [ids] whose exact snapshot is in [confirmed], which must
     * already be durable. A newer desired value stays pending.
     *
     * It never removes a dependency: an acceptance can arrive while the library changes
     * during the awaited submit, and only [reconcileDependencies], after reading the
     * library again, may decide that the fence is complete.
     */
    fun acknowledge(ids: Collection<UUID>, confirmed: SyncBase): SyncJournal = change { acknowledgeOffers(ids, confirmed) }

    /**
     * An authoritative fetch proved that the offers of [ids] are not what the backend
     * holds. The offers go; the desired state stays and is offered in the next round.
     */
    fun reject(ids: Collection<UUID>): SyncJournal = change { rejectOffers(ids) }

    /**
     * Records the fetched versions a merge is about to write to the library unchanged.
     * Durable before the library is touched. The [arrivals] of an earlier round stay until the
     * base has them: a locked vault can keep a record out of the round that would record it.
     */
    fun expectingArrivals(envelopes: Collection<SyncEnvelope>): SyncJournal = change { expectArrivals(envelopes) }

    /** The base has recorded [ids]. */
    fun settlingArrivals(ids: Set<UUID> = arrivals.keys): SyncJournal = change { settleArrivals(ids) }

    // Conflict dependencies

    /**
     * Checks fetched live records at the reserved copy ids. A record there without the
     * exact provenance is a collision, not a competing version of the copy.
     *
     * @throws MergeFailure.MalformedContentConflict on a collision.
     */
    @Throws(MergeFailure::class)
    fun validateDependencyOccupants(incoming: Map<UUID, SyncEnvelope>) {
        for ((sourceId, dependency) in conflictDependencies) {
            for (requirement in dependency.requirements.values) {
                val occupant = incoming[requirement.copyId] ?: continue
                if (occupant.deleted) continue
                if (!ConflictCopies.hasValidConflictCopyIdentity(occupant) ||
                    !ConflictCopies.matchesConflictCopyProvenance(occupant, sourceId, requirement.fingerprint)
                ) {
                    throw MergeFailure.MalformedContentConflict()
                }
            }
        }
    }

    /**
     * Installs the edge from the losing bodies of one merge to [source]: a requirement
     * for each of [conflictCopies] and for each secure variant [source] carries.
     *
     * Repeating it changes nothing. A new losing body, or a removed carrier that is back,
     * starts another epoch: a source offer made before it proves nothing about it and is
     * dropped. Members of a newer format version are carried along, never erased.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun stageConflictDependency(source: SyncEnvelope, conflictCopies: List<SyncEnvelope> = emptyList()): SyncJournal =
        change { stage(source, conflictCopies) }

    /**
     * Brings the edges up to date with the library as just read, finds conflict pairs
     * that arrived without a merge (a restored file), and removes finished edges.
     *
     * Every read of the library is followed by this, then by [reconcile]. An edge is
     * removed only when its source is in [acceptedSourceIds], meaning this round's submit
     * response accepted the source, and the library still agrees. Equal bytes learned from a
     * fetch are not an acceptance. It also waits until every copy has been in the library
     * (the fetch after its acceptance brings it there), since nothing else tells its
     * absence from a deletion.
     *
     * Several copies of one source that are found without an edge are all made to come
     * first. (Swift picks one of them, in dictionary order, and leaves the rest
     * unordered.)
     *
     * @param discoverSecureCarriers `false` for a library that cannot turn a secure
     *   carrier into a record; such carriers are then left alone.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun reconcileDependencies(
        current: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase,
        acceptedSourceIds: Set<UUID> = emptySet(),
        discoverSecureCarriers: Boolean = true,
    ): SyncJournal = change { reconcileEdges(current, confirmed, acceptedSourceIds, discoverSecureCarriers) }

    /**
     * Records that the copies [ids] have been in the library, although nothing of them is
     * there now: the library remembers them, and this journal was never written in between.
     * From here on their absence is a deletion ([ConflictRequirement.hasReachedLibrary]).
     */
    fun notingCopiesInLibrary(ids: Set<UUID>): SyncJournal = change { noteCopiesInLibrary(ids) }

    /**
     * Drops the losing versions no copy was sealed for and none can be: they belong to another
     * vault than [vaultKeyId], the one of this device, or it has none (`null`).
     *
     * Nothing is lost with them. A merge with a losing version reaches the library, and the
     * base, only after its copy was sealed. So both sides are where they were: one in this
     * library, unless the user has replaced it since, and the other on the backend, which
     * refuses whatever this device would put over it unseen and sends it again. The library
     * itself never has one: it takes none of another vault, cannot be read if it holds one,
     * and forgets them with its vault.
     */
    fun releasingUnsealableVersions(vaultKeyId: String?): SyncJournal = change { releaseUnsealable(vaultKeyId) }

    /**
     * Ordinary copies that never reached the library and have to be put there, sorted by id.
     * Usually a copy comes back with the fetch after its acceptance. Not if it is too large to
     * be sent, nor if another device has moved it into a vault meanwhile that is closed here, or
     * is not there at all: then its edge would never end, with the source sent again every round
     * and every other copy of it held back.
     *
     * @param current the library as [reconcileDependencies] has just seen it.
     */
    fun plainCopiesAwaitingLibrary(current: Map<UUID, SyncEnvelope>, confirmed: SyncBase): List<SyncEnvelope> =
        conflictDependencies.values.flatMap { it.requirements.values }.filter {
            !it.hasReachedLibrary && it.carrierValue == null && it.copyId !in current && it.copyId !in entries
        }.mapNotNull {
            // What is confirmed counts, not what was frozen, which would look like an edit of it.
            if (it.isAccepted) confirmed.envelope(it.copyId) else it.snapshot.takeIf { _ -> it.isTooLargeToSend }
        }.filter { !it.deleted && !it.secure }.sortedWith(byId)

    /**
     * The carriers whose copies are all accepted, to be removed from the library, by
     * source id. Call [beginCarrierResolutions] and write the journal first.
     */
    fun carrierResolutions(current: Map<UUID, SyncEnvelope>): List<ConflictCarrierResolution> = resolutions(current)

    /**
     * Records that the members of [resolutions] are being removed from the library.
     * Durable before the library is touched, or a crash in between could project a
     * removed carrier back from the journal. If the removal does not happen, the next
     * [reconcileDependencies] sees the member and opens the cleanup again. No transport
     * call may come between this and that read.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun beginCarrierResolutions(resolutions: List<ConflictCarrierResolution>): SyncJournal =
        change { retireCarriers(resolutions) }

    /**
     * Freezes the sealed copies prepared from carriers, durable before the library
     * installs them. Evidence is accepted only for an existing requirement, and a copy
     * that is already frozen keeps its bytes: sealing again draws a new nonce, and the
     * first bytes may already have been published. Install what
     * [frozenConflictCopyEvidence] returns.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun recordConflictCopyEvidence(evidence: List<SyncEnvelope>): SyncJournal = change { freezeEvidence(evidence) }

    /**
     * Takes over the seal of another device for copies that are frozen here and not accepted
     * yet, when that device's first version of the same copy is in [fetched]. Otherwise both
     * would go on replacing each other's, and each time it looks like an edit of the copy.
     * (Swift publishes its own over the other.)
     */
    fun adoptingPublishedCopies(fetched: Map<UUID, SyncEnvelope>): SyncJournal = change { adoptPublishedCopies(fetched) }

    /** The frozen bytes for each prepared copy of [evidence], sorted by id. */
    @Throws(MergeFailure::class)
    fun frozenConflictCopyEvidence(evidence: List<SyncEnvelope>): List<SyncEnvelope> = evidence.map { candidate ->
        val provenance = ConflictCopies.conflictCopyProvenance(candidate) ?: throw MergeFailure.MalformedContentConflict()
        dependency(provenance.sourceId)?.requirements?.get(provenance.fingerprint)?.snapshot
            ?.takeIf { it.id == candidate.id }
            ?: throw MergeFailure.MalformedContentConflict()
    }.sortedWith(byId)

    /**
     * Keeps later versions of copies (an edit C1 or a tombstone) as desired intent while
     * the edge publishes the frozen C0 over them. Being equal to today's confirmed value
     * is no reason to drop one: after C0 is accepted it has to be published again.
     * Envelopes at other ids are ignored.
     */
    @Throws(MergeFailure::class)
    fun holdPostPrerequisiteCopyIntents(envelopes: Collection<SyncEnvelope>): SyncJournal = change { holdLaterCopies(envelopes) }

    /** The desired state of every copy that belongs to one of [sourceIds], to be applied over the installed copies. */
    fun heldConflictCopyIntents(sourceIds: Set<UUID>): Map<UUID, SyncEnvelope> {
        val held = HashMap<UUID, SyncEnvelope>()
        for (sourceId in sourceIds) {
            for (requirement in dependency(sourceId)?.requirements?.values ?: continue) {
                held[requirement.copyId] = entry(requirement.copyId)?.desired ?: continue
            }
        }
        return held
    }

    /**
     * Sources with carriers no copy has been sealed for yet, by id, each with only those
     * carriers.
     *
     * The engine has to seal these at the start of every round, not only before a reset as
     * Swift does: when a round dies after staging, or the vault is locked, and the source
     * changes remotely meanwhile, no later merge produces that carrier again, and the edge
     * would hold the source back for good.
     */
    val carrierSourcesAwaitingMaterialization: List<SyncEnvelope>
        get() = conflictDependencies.values.mapNotNull { dependency ->
            val missing = dependency.requirements.values.filter { it.carrierValue != null && it.snapshot == null }
            if (missing.isEmpty()) null else carrying(dependency.sourceSnapshot, missing)
        }.sortedWith(byId)

    /** Whether some frozen secure copy may not have reached the primary library. */
    val hasFrozenConflictPrerequisitesAwaitingPrimaryCheck: Boolean
        get() = conflictDependencies.values.any { dependency ->
            dependency.requirements.values.any { it.carrierValue != null && it.snapshot != null && !it.isAccepted }
        }

    /** The copy ids of every edge. Install receipts of other ids may be dropped once this journal is durable. */
    val activeConflictPrerequisiteCopyIds: Set<UUID> get() = Collections.unmodifiableSet(copyOwners.keys)

    /**
     * The frozen secure copies that never reached the primary library because the process
     * died between the journal and the library write.
     *
     * A copy is owed only while it is not accepted, the library has nothing at its id,
     * no tombstone for it is desired, and there is no install receipt for exactly these
     * bytes. A receipt with an absent record is a deletion the user made
     * ([reconcileInstalledConflictPrerequisiteAbsence]); one for other bytes proves nothing.
     *
     * @param isPrimaryAbsent whether neither library file has a record with this id.
     * @param installedHashes copy id to envelope hash, from the vault's install receipts.
     */
    fun conflictPrerequisiteRecovery(
        isPrimaryAbsent: (UUID) -> Boolean,
        installedHashes: Map<UUID, String> = emptyMap(),
    ): ConflictPrerequisiteRecovery = owedCopies(isPrimaryAbsent, installedHashes)

    /**
     * Turns the absence of an installed copy into a tombstone. The receipt is written
     * with the record, so an exact receipt without a record means the user deleted it.
     * Durable before [conflictPrerequisiteRecovery] is acted on, or a stale edit could be
     * applied over that deletion.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun reconcileInstalledConflictPrerequisiteAbsence(
        current: Map<UUID, SyncEnvelope>,
        installedHashes: Map<UUID, String>,
        confirmed: SyncBase,
        deviceId: String,
        now: Double,
    ): SyncJournal = change { tombstoneDeletedCopies(current, installedHashes, confirmed, deviceId, now) }

    /**
     * Moves a source offer onto a newer confirmed version of byte-identical content. The
     * old version can never pass compare-and-swap again; the bytes are still the ones to
     * publish, and the edge still needs an acceptance of its own.
     */
    fun rebaseIdenticalSourceOffers(confirmed: SyncBase): SyncJournal = change { rebaseSourceOffers(confirmed) }

    /**
     * Finishes the acknowledgement of copies whose acceptance reached the base before a
     * crash kept it from the journal. Only the exact offered bytes at a known version count.
     */
    fun recoverAcceptedPrerequisiteOffers(confirmed: SyncBase): SyncJournal = change { recoverAcceptedCopies(confirmed) }

    // Resets and recovery

    /**
     * Prepares for another backend scope: an account change, or a transport checkpoint
     * that is thrown away. What exists only in the library is captured against the old
     * [confirmed] first, deletions included. Then every offer, version and review fact
     * goes, since none of them means anything in the new scope, and every live record
     * becomes desired, since the new base is empty. Finished copies of ordinary records
     * are ordered before their source again.
     *
     * @throws MergeFailure.MalformedContentConflict while a secure copy is still to be
     *   sealed: the old inbox may be the only way to finish it.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun prepareForAccountChange(
        current: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase,
        deviceId: String,
        now: Double,
        discoverSecureCarriers: Boolean = true,
    ): SyncJournal = change { resetForAccountChange(current, confirmed, deviceId, now, discoverSecureCarriers) }

    /**
     * As [prepareForAccountChange], for the same library in the same account: only the
     * checkpoint is thrown away, or the remote data is restored from this device.
     *
     * The base goes, but what it said stays true: it is kept with the entries as the ancestor
     * from before the review. Swift forgets it. A deletion that was not sent yet then loses
     * to the record it deleted, and every record changed on one side since gets a conflict
     * copy.
     *
     * @param isRemoteCurrent whether the backend still holds what it held, or something newer.
     *   After a restore it may hold something older. Then a remote version is compared with
     *   what was confirmed only if it is exactly that; anything else is kept beside this
     *   device's.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun prepareForSchedulerReset(
        current: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase,
        deviceId: String,
        now: Double,
        isRemoteCurrent: Boolean,
        discoverSecureCarriers: Boolean = true,
    ): SyncJournal = change { resetWithinLibrary(current, confirmed, deviceId, now, isRemoteCurrent, discoverSecureCarriers) }

    /**
     * Prepares for a full merge after an unreadable library was replaced by a recovered
     * one, which may be incomplete. Its records are local intent; its absences prove
     * nothing and never become tombstones. Intent already in the journal stays.
     *
     * @throws MergeFailure.MalformedContentConflict as [prepareForAccountChange].
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun prepareForNonDestructiveLibraryRecovery(
        current: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase,
        deviceId: String,
        now: Double,
        discoverSecureCarriers: Boolean = true,
    ): SyncJournal = change { resetForLibraryRecovery(current, confirmed, deviceId, now, discoverSecureCarriers) }

    /**
     * Prepares for sealing everything under another transport key: every confirmed record
     * becomes an exact offer. Finished conflict pairs are ordered again, so that a copy is
     * never left behind under the old key; a confirmed source tombstone counts as source.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun prepareForTransportRekey(current: Map<UUID, SyncEnvelope>, confirmed: SyncBase): SyncJournal = change {
        reconcileEdges(current, confirmed, emptySet(), true)
        recoverPlainEdges(current, confirmed)
        offerConfirmedAgain(confirmed)
    }

    /**
     * The last step of [prepareForTransportRekey] alone. Offers and newer intent that
     * exist are kept, except that an id owned by a dependency has no ordinary offer.
     */
    fun stageConfirmedForTransportRekey(confirmed: SyncBase): SyncJournal = change { offerConfirmedAgain(confirmed) }

    /**
     * Folds in what changed since an explicit Repair or Check Again, whose snapshot
     * [reviewed] holds. Does nothing without a reviewed fence.
     *
     * A record the review saw and the library no longer has was deleted by the user. A
     * record only the journal knew was not visible at the review; its continued absence
     * means nothing, and it stays recoverable. The first call for a review replaces the
     * facts of every earlier one; later calls keep them.
     */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    fun reconcileAfterReviewedLocalSnapshot(
        current: Map<UUID, SyncEnvelope>,
        reviewed: SyncBase,
        deviceId: String,
        now: Double,
    ): SyncJournal = change { reconcileReview(current, reviewed, deviceId, now) }

    /** Makes [envelopes] the reviewed ancestors of their entries, over any earlier review. */
    fun replaceReviewedLocalSnapshot(envelopes: Collection<SyncEnvelope>): SyncJournal =
        change { markReviewed(envelopes, replacing = true) }

    /**
     * Records that [envelopes] are in the primary library, so that a later absence is a
     * deletion. An existing review fact stays: later edits are intent relative to it.
     */
    fun markReviewedLocalSnapshot(envelopes: Collection<SyncEnvelope>): SyncJournal =
        change { markReviewed(envelopes, replacing = false) }

    /**
     * Drops the intent of a vault that is deliberately forgotten on this device: secure
     * records, the ids in [forgottenIds], sealed losing bodies carried by ordinary
     * records, and every edge a secure record takes part in. Ordinary intent stays, a
     * demotion included; only its secure offer goes.
     */
    fun forgetSecureIntent(forgottenIds: Set<UUID> = emptySet()): SyncJournal = change { forgetSecure(forgottenIds) }

    private inline fun change(edit: JournalDraft.() -> Unit): SyncJournal = JournalDraft(this).apply(edit).finish()

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is SyncJournal && reviewedRecoveryFingerprint == other.reviewedRecoveryFingerprint &&
                entries == other.entries && conflictDependencies == other.conflictDependencies &&
                arrivals.keys == other.arrivals.keys && arrivals.all { (id, envelope) -> equalEnvelopes(envelope, other.arrivals[id]) }
            )

    override fun hashCode(): Int = (entries.hashCode() * 31 + conflictDependencies.hashCode()) * 31 + reviewedRecoveryFingerprint.hashCode()

    /** Counts only. */
    override fun toString(): String = "SyncJournal(entries=${entries.size}, dependencies=${conflictDependencies.size}, arrivals=${arrivals.size})"

    companion object {

        /**
         * Its history, each step a fence an older build must stop at: 2 the dependency graph,
         * 3 acceptance receipts, 4 reviewed existence, 5 the reviewed state apart from the
         * older ancestor. That is where Swift is. 6 is this app's: [Entry.seen] and
         * [ConflictRequirement.isMissingFromRecovery].
         */
        const val CURRENT_SCHEMA_VERSION: Long = 6

        /** The oldest one that is read. It says nothing that a later one says differently. */
        const val OLDEST_SCHEMA_VERSION: Long = 5

        val EMPTY: SyncJournal = SyncJournal(emptyMap(), emptyMap(), null, emptyMap())

        /** Envelopes in the order of their ids' text (`uuidString`). */
        internal val byId: Comparator<SyncEnvelope> = Comparator { first, second -> ConflictCopies.idOrder.compare(first.id, second.id) }

        /**
         * A journal from its members.
         *
         * @throws IllegalArgumentException when a member is not keyed by its own record id.
         */
        operator fun invoke(
            entries: Map<UUID, Entry> = emptyMap(),
            conflictDependencies: Map<UUID, ConflictDependency> = emptyMap(),
            reviewedRecoveryFingerprint: String? = null,
            arrivals: Collection<SyncEnvelope> = emptyList(),
        ): SyncJournal {
            for ((id, entry) in entries) require(entry.desired.id == id) { "an entry is keyed by its record id" }
            for ((id, dependency) in conflictDependencies) {
                require(dependency.sourceSnapshot.id == id) { "a dependency is keyed by its source id" }
            }
            return of(HashMap(entries), HashMap(conflictDependencies), reviewedRecoveryFingerprint, arrivals.associateBy { it.id })
        }

        /** Takes ownership of the maps. */
        internal fun of(
            entries: Map<UUID, Entry>,
            conflictDependencies: Map<UUID, ConflictDependency>,
            reviewedRecoveryFingerprint: String?,
            arrivals: Map<UUID, SyncEnvelope>,
        ): SyncJournal = SyncJournal(
            if (entries.isEmpty()) emptyMap() else Collections.unmodifiableMap(entries),
            if (conflictDependencies.isEmpty()) emptyMap() else Collections.unmodifiableMap(conflictDependencies),
            reviewedRecoveryFingerprint,
            if (arrivals.isEmpty()) emptyMap() else Collections.unmodifiableMap(arrivals),
        )

        internal fun copyOwners(dependencies: Map<UUID, ConflictDependency>): Map<UUID, CopyOwner> {
            if (dependencies.isEmpty()) return emptyMap()
            val owners = HashMap<UUID, CopyOwner>()
            for ((sourceId, dependency) in dependencies) {
                for (requirement in dependency.requirements.values) {
                    owners[requirement.copyId] = CopyOwner(sourceId, requirement.fingerprint)
                }
            }
            return owners
        }

        /** [source] with, of its conflict members, only the carriers of [requirements]. */
        internal fun carrying(source: SyncEnvelope, requirements: Collection<ConflictRequirement>): SyncEnvelope {
            val keys = requirements.mapTo(HashSet()) { it.carrierKey }
            return source.copy(x = source.x.filterKeys { !ConflictCopies.isContentConflictExtension(it) || it in keys })
        }
    }
}
