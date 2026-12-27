package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.json.FoundationJsonWriter
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.state.SchemaVersionProbe
import com.khm.snippets.core.state.StrictDecodeFailure
import com.khm.snippets.core.state.StrictObject
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictDependency
import com.khm.snippets.core.sync.journal.SyncJournal.ConflictRequirement
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncTokenCodingFailure
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.IdentityHashMap
import java.util.UUID

/**
 * The bytes of a provider's `journal.json` (`SyncJournal`'s hand-written `Codable`).
 * *envelope* is the standard padded base64 of an envelope's canonical bytes, *version* is
 * `{"schemaVersion":1,"data":"<base64>"}`.
 *
 * | object | key | |
 * |---|---|---|
 * | top | `schemaVersion` | written: [SyncJournal.CURRENT_SCHEMA_VERSION] (6); read: 5 as well |
 * | | `entries` | lowercase record id → *entry* |
 * | | `conflictDependencies` | lowercase source id → *dependency* |
 * | | `reviewedRecoveryFingerprint` | optional, 64 lowercase hex digits |
 * | *entry* | `desired` | *envelope* whose id is the key |
 * | | `generation` | integer above 0 |
 * | | `offered` | optional *offer*; its generation is at most the entry's |
 * | | `reviewedLocalSnapshotKnown` | bool |
 * | | `reviewedLocalExistence` | bool: known, and an ancestor is present |
 * | | `reviewedLocalAncestor` | optional live *envelope*; only when known |
 * | | `preReviewMergeAncestor`, `preReviewOffer` | optional *envelopes*; only when known |
 * | | `seen` | optional: `version`, a live *envelope*, and the optional `confirmedHash`, 64 lowercase hex digits |
 * | *offer* | `envelope`, `generation` | |
 * | | `recordVersion` | optional *version*; absent means "create" |
 * | *dependency* | `sourceSnapshot` | *envelope* whose id is the key; its `contentConflict.v1.*` members are exactly the carriers below |
 * | | `requirements` | at least one: fingerprint → *requirement* |
 * | | `sourceOffered` | optional *offer* without any `contentConflict.*` member |
 * | *requirement* | `copyID`, `fingerprint` | the derived lowercase id; the key again |
 * | | `carrierKey`, `carrierValue` | both or neither: the member's name, base64 of its canonical value |
 * | | `snapshot` | optional live *envelope* with the exact provenance; required without a carrier |
 * | | `offered` | optional *offer* of exactly `snapshot` |
 * | | `acceptedRecordVersion` | optional *version*; only with `snapshot` |
 * | | `reachedLibrary` | bool |
 * | | `missingFromRecovery` | optional, only ever `true` |
 *
 * ## Compared with Swift
 *
 * Swift's key names and nesting are kept, without `modifiedAt` and with `preReviewOffer`,
 * `seen`, `reachedLibrary` and `missingFromRecovery`. The file is this app's own. Schema 5 is
 * the same without `seen` and `missingFromRecovery`; it is read, and becomes 6 with the next
 * change. Every other version is [ReadResult.Unsupported] (never empty, never migrated).
 * Stricter than Swift only towards things this app never writes: an explicit `null` is
 * refused everywhere, and base64 must be the canonical padded spelling.
 *
 * The encoder refuses a journal the decoder would refuse. An unreadable journal stops
 * sync until the user repairs it, so it is better not written at all. Output is
 * deterministic: keys sorted, pretty-printed as Foundation's encoder would.
 */
object SyncJournalCodec {

    /** What [read] made of the bytes. */
    sealed class ReadResult {
        class Decoded(val journal: SyncJournal) : ReadResult()

        /** The file declares another schema. It must not be decoded, and never written over. */
        data class Unsupported(val version: Long) : ReadResult()

        data class Undecodable(val failure: StrictDecodeFailure) : ReadResult()
    }

    /** Why a journal cannot be written. Nothing was written; the journal holds a value no reader would accept. */
    class EncodeFailure(val reason: Reason) : Exception("sync journal not encodable: $reason") {
        enum class Reason {
            /** A record version longer than [SyncRecordVersion.MAXIMUM_DATA_BYTES]. */
            RECORD_VERSION_TOO_LARGE,

            /** An envelope or a carrier has no canonical form. */
            ENVELOPE_NOT_CANONICAL,

            /** An entry breaks a rule of the format: an offer or an ancestor of another record, a review fact without a review. */
            INCONSISTENT_ENTRY,

            /** A dependency breaks a rule of the format: carriers and source snapshot disagree, a copy without its provenance. */
            INCONSISTENT_DEPENDENCY,

            /** The review fingerprint is not 64 lowercase hex digits. */
            INVALID_REVIEW_FINGERPRINT,
        }
    }

    // Keys

    private const val SCHEMA_VERSION = "schemaVersion"
    private const val ENTRIES = "entries"
    private const val CONFLICT_DEPENDENCIES = "conflictDependencies"
    private const val REVIEW_FINGERPRINT = "reviewedRecoveryFingerprint"

    private const val ARRIVALS = "arrivals"

    private const val DESIRED = "desired"
    private const val OFFERED = "offered"
    private const val GENERATION = "generation"
    private const val REVIEWED_EXISTENCE = "reviewedLocalExistence"
    private const val REVIEWED_ANCESTOR = "reviewedLocalAncestor"
    private const val REVIEWED_KNOWN = "reviewedLocalSnapshotKnown"
    private const val PRE_REVIEW_ANCESTOR = "preReviewMergeAncestor"
    private const val PRE_REVIEW_OFFER = "preReviewOffer"
    private const val SEEN = "seen"

    private const val SEEN_VERSION = "version"
    private const val CONFIRMED_HASH = "confirmedHash"

    private const val ENVELOPE = "envelope"
    private const val RECORD_VERSION = "recordVersion"

    private const val SOURCE_SNAPSHOT = "sourceSnapshot"
    private const val REQUIREMENTS = "requirements"
    private const val SOURCE_OFFERED = "sourceOffered"

    private const val COPY_ID = "copyID"
    private const val FINGERPRINT = "fingerprint"
    private const val CARRIER_KEY = "carrierKey"
    private const val CARRIER_VALUE = "carrierValue"
    private const val SNAPSHOT = "snapshot"
    private const val ACCEPTED_VERSION = "acceptedRecordVersion"
    private const val REACHED_LIBRARY = "reachedLibrary"
    private const val MISSING_FROM_RECOVERY = "missingFromRecovery"

    /** The closed key set of the top-level object. */
    val KEYS: Set<String> = setOf(SCHEMA_VERSION, ENTRIES, CONFLICT_DEPENDENCIES, REVIEW_FINGERPRINT, ARRIVALS)

    private val ENTRY_KEYS = setOf(
        DESIRED, OFFERED, GENERATION, REVIEWED_EXISTENCE, REVIEWED_ANCESTOR, REVIEWED_KNOWN, PRE_REVIEW_ANCESTOR,
        PRE_REVIEW_OFFER, SEEN,
    )
    private val SEEN_KEYS = setOf(SEEN_VERSION, CONFIRMED_HASH)
    private val OFFER_KEYS = setOf(ENVELOPE, GENERATION, RECORD_VERSION)
    private val DEPENDENCY_KEYS = setOf(SOURCE_SNAPSHOT, REQUIREMENTS, SOURCE_OFFERED)
    private val REQUIREMENT_KEYS =
        setOf(COPY_ID, FINGERPRINT, CARRIER_KEY, CARRIER_VALUE, SNAPSHOT, OFFERED, ACCEPTED_VERSION, REACHED_LIBRARY, MISSING_FROM_RECOVERY)
    private val READABLE_SCHEMAS = SyncJournal.OLDEST_SCHEMA_VERSION..SyncJournal.CURRENT_SCHEMA_VERSION

    // The rules both directions check

    private fun isConsistent(entry: Entry): Boolean {
        val id = entry.desired.id
        val offered = entry.offered
        val ancestor = entry.reviewedLocalAncestor
        val older = listOfNotNull(entry.preReviewMergeAncestor, entry.preReviewOffer)
        return entry.generation > 0 &&
            (offered == null || (offered.envelope.id == id && offered.generation in 1..entry.generation)) &&
            (ancestor == null || (ancestor.id == id && !ancestor.deleted)) &&
            older.all { it.id == id } &&
            entry.seen.let { seen ->
                seen == null || seen.version.id == id && !seen.version.deleted && seen.confirmedHash?.let(::isLowercaseSha256) != false
            } &&
            (entry.reviewedLocalSnapshotKnown || (ancestor == null && older.isEmpty()))
    }

    private fun isConsistent(dependency: ConflictDependency): Boolean {
        val source = dependency.sourceSnapshot
        val sourceOffer = dependency.sourceOffered
        if (dependency.requirements.isEmpty()) return false
        if (sourceOffer != null && (
                sourceOffer.envelope.id != source.id || sourceOffer.generation <= 0 ||
                    ConflictCopies.hasUnresolvedContentConflict(sourceOffer.envelope)
                )
        ) {
            return false
        }
        // This reads the whole variant, so its fingerprint and copy id are proven too.
        val carried = try {
            ConflictCopies.secureContentConflictVariants(source)
        } catch (_: MergeFailure) {
            return false
        } catch (_: CanonicalJson.Failure) {
            return false
        }
        val active = dependency.requirements.values.filter { it.carrierValue != null }
        if (carried.mapTo(HashSet()) { it.fingerprint } != active.mapTo(HashSet()) { it.fingerprint }) return false
        return dependency.requirements.all { (fingerprint, requirement) ->
            fingerprint == requirement.fingerprint && isLowercaseSha256(fingerprint) &&
                requirement.copyId == ConflictCopies.copyId(source.id, fingerprint) &&
                isConsistent(requirement, source)
        }
    }

    private fun isConsistent(requirement: ConflictRequirement, source: SyncEnvelope): Boolean {
        val carrier = requirement.carrierValue
        val snapshot = requirement.snapshot
        val offered = requirement.offered
        return (carrier == null || SwiftSemantics.optionalValuesEqual(SwiftSemantics.get(source.x, requirement.carrierKey), carrier)) &&
            (
                snapshot == null || (
                    !snapshot.deleted && snapshot.id == requirement.copyId &&
                        ConflictCopies.matchesConflictCopyProvenance(snapshot, source.id, requirement.fingerprint)
                    )
                ) &&
            (offered == null || (offered.generation > 0 && sameVersion(snapshot, offered.envelope))) &&
            !(requirement.isMissingFromRecovery && requirement.hasReachedLibrary)
    }

    private fun isLowercaseSha256(value: String): Boolean =
        value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

    // Encoding

    /** The exact bytes [SyncJournalFile.write] stores. */
    @Throws(EncodeFailure::class)
    fun encode(journal: SyncJournal): ByteArray = encode(journal, EncodedEnvelopes())

    @Throws(EncodeFailure::class)
    internal fun encode(journal: SyncJournal, envelopes: EncodedEnvelopes): ByteArray {
        val members = HashMap<String, JsonValue>()
        members[SCHEMA_VERSION] = JsonValue.of(SyncJournal.CURRENT_SCHEMA_VERSION)
        journal.reviewedRecoveryFingerprint?.let {
            if (!isLowercaseSha256(it)) throw EncodeFailure(EncodeFailure.Reason.INVALID_REVIEW_FINGERPRINT)
            members[REVIEW_FINGERPRINT] = JsonValue.of(it)
        }
        members[ENTRIES] = JsonValue.Object(
            journal.entries.entries.associate { (id, entry) -> Uuids.lowercase(id) to entryValue(entry, envelopes) },
        )
        members[CONFLICT_DEPENDENCIES] = JsonValue.Object(
            journal.conflictDependencies.entries.associate { (id, edge) -> Uuids.lowercase(id) to dependencyValue(edge, envelopes) },
        )
        if (journal.arrivals.isNotEmpty()) {
            members[ARRIVALS] = JsonValue.Object(
                journal.arrivals.entries.associate { (id, envelope) -> Uuids.lowercase(id) to envelopes.text(envelope) },
            )
        }
        return FoundationJsonWriter.prettyPrinted(JsonValue.Object(members))
    }

    private fun entryValue(entry: Entry, envelopes: EncodedEnvelopes): JsonValue {
        if (!isConsistent(entry)) throw EncodeFailure(EncodeFailure.Reason.INCONSISTENT_ENTRY)
        val members = HashMap<String, JsonValue>()
        members[DESIRED] = envelopes.text(entry.desired)
        members[GENERATION] = JsonValue.of(entry.generation)
        entry.offered?.let { members[OFFERED] = offerValue(it, envelopes) }
        members[REVIEWED_KNOWN] = JsonValue.of(entry.reviewedLocalSnapshotKnown)
        members[REVIEWED_EXISTENCE] = JsonValue.of(entry.reviewedLocalExistence)
        entry.reviewedLocalAncestor?.let { members[REVIEWED_ANCESTOR] = envelopes.text(it) }
        entry.preReviewMergeAncestor?.let { members[PRE_REVIEW_ANCESTOR] = envelopes.text(it) }
        entry.preReviewOffer?.let { members[PRE_REVIEW_OFFER] = envelopes.text(it) }
        entry.seen?.let { seen ->
            val stored = hashMapOf<String, JsonValue>(SEEN_VERSION to envelopes.text(seen.version))
            seen.confirmedHash?.let { stored[CONFIRMED_HASH] = JsonValue.of(it) }
            members[SEEN] = JsonValue.Object(stored)
        }
        return JsonValue.Object(members)
    }

    private fun dependencyValue(dependency: ConflictDependency, envelopes: EncodedEnvelopes): JsonValue {
        if (!isConsistent(dependency)) throw EncodeFailure(EncodeFailure.Reason.INCONSISTENT_DEPENDENCY)
        val members = HashMap<String, JsonValue>()
        members[SOURCE_SNAPSHOT] = envelopes.text(dependency.sourceSnapshot)
        dependency.sourceOffered?.let { members[SOURCE_OFFERED] = offerValue(it, envelopes) }
        members[REQUIREMENTS] = JsonValue.Object(
            dependency.requirements.mapValues { (_, requirement) -> requirementValue(requirement, envelopes) },
        )
        return JsonValue.Object(members)
    }

    private fun requirementValue(requirement: ConflictRequirement, envelopes: EncodedEnvelopes): JsonValue {
        val members = HashMap<String, JsonValue>()
        members[COPY_ID] = JsonValue.of(Uuids.lowercase(requirement.copyId))
        members[FINGERPRINT] = JsonValue.of(requirement.fingerprint)
        requirement.carrierValue?.let {
            members[CARRIER_KEY] = JsonValue.of(requirement.carrierKey)
            members[CARRIER_VALUE] = JsonValue.of(canonicalText { CanonicalJson.encode(it) })
        }
        requirement.snapshot?.let { members[SNAPSHOT] = envelopes.text(it) }
        requirement.offered?.let { members[OFFERED] = offerValue(it, envelopes) }
        requirement.acceptedRecordVersion?.let { members[ACCEPTED_VERSION] = versionValue(it) }
        members[REACHED_LIBRARY] = JsonValue.of(requirement.hasReachedLibrary)
        if (requirement.isMissingFromRecovery) members[MISSING_FROM_RECOVERY] = JsonValue.of(true)
        return JsonValue.Object(members)
    }

    private fun offerValue(offered: Offered, envelopes: EncodedEnvelopes): JsonValue {
        val members = HashMap<String, JsonValue>()
        members[ENVELOPE] = envelopes.text(offered.envelope)
        members[GENERATION] = JsonValue.of(offered.generation)
        offered.recordVersion?.let { members[RECORD_VERSION] = versionValue(it) }
        return JsonValue.Object(members)
    }

    private fun versionValue(version: SyncRecordVersion): JsonValue = try {
        version.toJsonValue()
    } catch (_: SyncTokenCodingFailure.Encoding) {
        throw EncodeFailure(EncodeFailure.Reason.RECORD_VERSION_TOO_LARGE)
    }

    private inline fun canonicalText(bytes: () -> ByteArray): String {
        val canonical = try {
            bytes()
        } catch (_: CanonicalJson.Failure) {
            throw EncodeFailure(EncodeFailure.Reason.ENVELOPE_NOT_CANONICAL)
        }
        try {
            return Base64Std.encode(canonical)
        } finally {
            canonical.fill(0)
        }
    }

    /**
     * The stored text of envelopes, by instance, for one encoding after another. A round
     * writes the journal several times and changes little in between; an envelope is
     * immutable, so its text is worked out once. Only what the latest encoding used is
     * kept. Not thread-safe.
     */
    internal class EncodedEnvelopes(private val previous: EncodedEnvelopes? = null) {
        private val texts = IdentityHashMap<SyncEnvelope, JsonValue>()

        fun text(envelope: SyncEnvelope): JsonValue = texts.getOrPut(envelope) {
            previous?.texts?.get(envelope) ?: JsonValue.Text(canonicalText { envelope.canonicalBytes() })
        }

        /** The same texts, without what they were built from. */
        fun detached(): EncodedEnvelopes = EncodedEnvelopes().also { it.texts.putAll(texts) }
    }

    // Decoding

    /**
     * The version probe first, then the strict decode, so that a file from another schema
     * lands in [ReadResult.Unsupported] even when the rest of it means nothing here.
     */
    fun read(data: ByteArray): ReadResult {
        val version = SchemaVersionProbe.probe(data)
        if (version != null && version !in READABLE_SCHEMAS) return ReadResult.Unsupported(version)
        return try {
            ReadResult.Decoded(decode(data))
        } catch (failure: StrictDecodeFailure) {
            ReadResult.Undecodable(failure)
        }
    }

    /**
     * A document of a readable schema, or the reason it is not one. One bad entry fails
     * the whole file: a journal without it would forget intent as if it had been settled.
     */
    @Throws(StrictDecodeFailure::class)
    fun decode(data: ByteArray): SyncJournal {
        val root = StrictObject(StrictObject.parseDocument(data), "", KEYS)
        if (root.long(SCHEMA_VERSION) !in READABLE_SCHEMAS) invalid(SCHEMA_VERSION)
        val fingerprint = root.optionalString(REVIEW_FINGERPRINT)
        if (fingerprint != null && !isLowercaseSha256(fingerprint)) invalid(REVIEW_FINGERPRINT)

        val entries = HashMap<UUID, Entry>()
        for ((key, value) in members(root.required(ENTRIES), ENTRIES)) {
            val entry = decodeEntry(value)
            if (Uuids.lowercase(entry.desired.id) != key || !isConsistent(entry)) inconsistent(ENTRIES)
            entries[entry.desired.id] = entry
        }
        val dependencies = HashMap<UUID, ConflictDependency>()
        for ((key, value) in members(root.required(CONFLICT_DEPENDENCIES), CONFLICT_DEPENDENCIES)) {
            val dependency = decodeDependency(value)
            if (Uuids.lowercase(dependency.sourceSnapshot.id) != key || !isConsistent(dependency)) inconsistent(CONFLICT_DEPENDENCIES)
            dependencies[dependency.sourceSnapshot.id] = dependency
        }
        val arrivals = HashMap<UUID, SyncEnvelope>()
        root.optional(ARRIVALS)?.let { value ->
            val stored = members(value, ARRIVALS)
            if (stored.isEmpty()) inconsistent(ARRIVALS)
            for ((key, member) in stored) {
                val envelope = envelope(StrictObject.text(member, ARRIVALS), ARRIVALS)
                if (Uuids.lowercase(envelope.id) != key || envelope.deleted) inconsistent(ARRIVALS)
                arrivals[envelope.id] = envelope
            }
        }
        return SyncJournal.of(entries, dependencies, fingerprint, arrivals)
    }

    private fun decodeEntry(value: JsonValue): Entry {
        val stored = StrictObject(value, ENTRIES, ENTRY_KEYS)
        val entry = Entry(
            desired = envelope(stored, DESIRED) ?: missing(stored, DESIRED),
            offered = stored.optional(OFFERED)?.let { offer(it, stored.pathOf(OFFERED)) },
            generation = stored.long(GENERATION),
            reviewedLocalAncestor = envelope(stored, REVIEWED_ANCESTOR),
            reviewedLocalSnapshotKnown = stored.bool(REVIEWED_KNOWN),
            preReviewMergeAncestor = envelope(stored, PRE_REVIEW_ANCESTOR),
            preReviewOffer = envelope(stored, PRE_REVIEW_OFFER),
            seen = stored.optional(SEEN)?.let { member ->
                val seen = StrictObject(member, stored.pathOf(SEEN), SEEN_KEYS)
                SyncJournal.Seen(envelope(seen, SEEN_VERSION) ?: missing(seen, SEEN_VERSION), seen.optionalString(CONFIRMED_HASH))
            },
        )
        if (stored.bool(REVIEWED_EXISTENCE) != entry.reviewedLocalExistence) inconsistent(stored.pathOf(REVIEWED_EXISTENCE))
        return entry
    }

    private fun decodeDependency(value: JsonValue): ConflictDependency {
        val stored = StrictObject(value, CONFLICT_DEPENDENCIES, DEPENDENCY_KEYS)
        val path = stored.pathOf(REQUIREMENTS)
        return ConflictDependency(
            sourceSnapshot = envelope(stored, SOURCE_SNAPSHOT) ?: missing(stored, SOURCE_SNAPSHOT),
            requirements = members(stored.required(REQUIREMENTS), path).mapValues { (_, member) -> decodeRequirement(member, path) },
            sourceOffered = stored.optional(SOURCE_OFFERED)?.let { offer(it, stored.pathOf(SOURCE_OFFERED)) },
        )
    }

    private fun decodeRequirement(value: JsonValue, path: String): ConflictRequirement {
        val stored = StrictObject(value, path, REQUIREMENT_KEYS)
        val copyId = stored.lowercaseUuid(COPY_ID)
        val fingerprint = stored.string(FINGERPRINT)
        val carrierKey = stored.optionalString(CARRIER_KEY)
        val carrierValue = stored.optionalString(CARRIER_VALUE)?.let {
            try {
                CanonicalJson.parse(bytes(it, stored.pathOf(CARRIER_VALUE)))
            } catch (_: CanonicalJson.Failure) {
                invalid(stored.pathOf(CARRIER_VALUE))
            }
        }
        val snapshot = envelope(stored, SNAPSHOT)
        val offered = stored.optional(OFFERED)?.let { offer(it, stored.pathOf(OFFERED)) }
        val accepted = stored.optional(ACCEPTED_VERSION)?.let { version(it, stored.pathOf(ACCEPTED_VERSION)) }
        if ((carrierKey == null) != (carrierValue == null)) inconsistent(stored.pathOf(CARRIER_KEY))
        if (snapshot == null && (carrierValue == null || offered != null || accepted != null)) inconsistent(stored.pathOf(SNAPSHOT))
        val isMissing = stored.optional(MISSING_FROM_RECOVERY)?.let { stored.bool(MISSING_FROM_RECOVERY) }
        if (isMissing == false) invalid(stored.pathOf(MISSING_FROM_RECOVERY))
        val requirement = ConflictRequirement(
            copyId, fingerprint, carrierValue, snapshot, offered, accepted, stored.bool(REACHED_LIBRARY), isMissing == true,
        )
        if (carrierKey != null && carrierKey != requirement.carrierKey) inconsistent(stored.pathOf(CARRIER_KEY))
        return requirement
    }

    private fun offer(value: JsonValue, path: String): Offered {
        val stored = StrictObject(value, path, OFFER_KEYS)
        return Offered(
            envelope = envelope(stored, ENVELOPE) ?: missing(stored, ENVELOPE),
            generation = stored.long(GENERATION),
            recordVersion = stored.optional(RECORD_VERSION)?.let { version(it, stored.pathOf(RECORD_VERSION)) },
        )
    }

    private fun version(value: JsonValue, path: String): SyncRecordVersion = try {
        SyncRecordVersion.fromJsonValue(value)
    } catch (_: SyncTokenCodingFailure) {
        invalid(path)
    }

    private fun envelope(stored: StrictObject, key: String): SyncEnvelope? =
        stored.optionalString(key)?.let { envelope(it, stored.pathOf(key)) }

    private fun envelope(text: String, path: String): SyncEnvelope = try {
        SyncEnvelope.parse(bytes(text, path))
    } catch (_: SyncEnvelope.Failure) {
        invalid(path)
    } catch (_: CanonicalJson.Failure) {
        invalid(path)
    }

    private fun bytes(text: String, path: String): ByteArray = Base64Std.decodeCanonical(text) ?: invalid(path)

    private fun members(value: JsonValue, path: String): Map<String, JsonValue> =
        value.objectOrNull ?: StrictObject.fail(StrictDecodeFailure.Kind.WRONG_TYPE, path)

    private fun missing(stored: StrictObject, key: String): Nothing =
        StrictObject.fail(StrictDecodeFailure.Kind.MISSING_KEY, stored.pathOf(key))

    private fun invalid(path: String): Nothing = StrictObject.fail(StrictDecodeFailure.Kind.INVALID_VALUE, path)

    private fun inconsistent(path: String): Nothing = StrictObject.fail(StrictDecodeFailure.Kind.INCONSISTENT, path)
}
