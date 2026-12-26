package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.text.SwiftStrings
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * Lossless translation between the two local files and sync envelopes
 * (`SyncLibraryProjection.swift`).
 *
 * `snippets.json` has nowhere to keep a clock, an origin or the extension bag `x`, and
 * `vault.json` keeps only some of them. The projection sidecar ([ProjectionSidecar]) keeps
 * the last envelope of every record, so an unchanged record is emitted again byte for
 * byte. A field that differs from what is known means a local edit; only then does this
 * device become the origin and mint a clock above the known one.
 *
 * Two bodies of knowledge go in, each a map from id to envelope:
 *
 * - **metadata**: the sidecar;
 * - **agreed**: the confirmed base with the journal's pending intent laid over it. It is
 *   the fallback when the sidecar is lost, and the authority where the two disagree.
 *
 * A secure record travels as the vault's own ciphertext, so projecting and applying it
 * needs no key. Nothing here produces a tombstone: absence becomes a deletion, and gets
 * its proof of user intent, in the journal.
 *
 * Everything is a pure function; calling it twice gives the same bytes.
 */
object LibraryProjection {

    /** An incoming secure envelope that cannot become a vault record. Instances compare by case. */
    sealed class Failure(message: String) : Exception(message) {

        /** The body is not UTF-8, so it is not a sealed value. */
        class InvalidSecureBody : Failure("a secure sync record does not contain a UTF-8 sealed value")

        /** The envelope carries a losing version another vault sealed. */
        class IncompatibleConflictVault : Failure("a secure sync record contains a conflict from another vault")

        override fun equals(other: Any?): Boolean = other != null && other.javaClass == javaClass
        override fun hashCode(): Int = javaClass.hashCode()
    }

    private const val VAULT_CONTENT_HASH = SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY
    private const val VAULT_KEY_ID = SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY
    private const val PROVENANCE = ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY
    private const val CARRIER_PREFIX = ConflictCopies.CONTENT_CONFLICT_OPAQUE_CARRIER_PREFIX

    /**
     * A reserved member no validator accepts. It stands for conflict data that is there
     * and cannot be read, so the record halts sync and can never look resolved.
     */
    internal const val INVALID_CONFLICT_KEY: String = ConflictCopies.CONTENT_CONFLICT_EXTENSION_PREFIX + "invalid"

    private val PROVENANCE_KEYS = setOf("version", "sourceID", "fingerprint")

    // Library to envelopes

    /**
     * One live envelope for every snippet and every vault record (`currentEnvelopes`).
     *
     * For each record the two known envelopes are compared with the stored fields:
     *
     * - One or both are **exact**: that envelope, with the union of both `x` bags. Same
     *   clock, same origin, same bytes.
     * - Neither is: a local edit. [deviceId] is the origin, the clock is above the known
     *   one, and `x` is the union of what was known, because unknown members belong to
     *   the record and not to the version of the app that edits it.
     *
     * An id in both files (an interrupted move) is projected from the vault.
     *
     * The caller validates the result with [ConflictCopies.validateContentConflictExtensions]
     * before offering it; [ProjectedLibrary.project] does.
     *
     * @param vaultKid the vault [records] came from, stamped into every secure envelope so
     *   that another device can tell whether its own vault can open the body.
     */
    fun currentEnvelopes(
        snippets: List<Snippet>,
        records: List<VaultRecord>,
        deviceId: String,
        metadata: Map<UUID, SyncEnvelope>,
        agreed: Map<UUID, SyncEnvelope> = emptyMap(),
        vaultKid: String? = null,
    ): Map<UUID, SyncEnvelope> {
        val out = LinkedHashMap<UUID, SyncEnvelope>((snippets.size + records.size) * 2)
        for (snippet in snippets) {
            out[snippet.id] = plainEnvelope(snippet, deviceId, metadata[snippet.id], agreed[snippet.id])
        }
        for (record in records) {
            out[record.id] = secureEnvelope(record, deviceId, metadata[record.id], agreed[record.id], vaultKid)
        }
        return out
    }

    private fun plainEnvelope(
        snippet: Snippet,
        deviceId: String,
        projected: SyncEnvelope?,
        agreed: SyncEnvelope?,
    ): SyncEnvelope {
        val fields = SyncEnvelope.Fields(
            name = snippet.name, keyword = snippet.normalizedKeyword, content = Utf8.encode(snippet.content),
            tags = snippet.tags, isEnabled = snippet.isEnabled, isPinned = snippet.isPinned,
            createdAt = snippet.createdAt, updatedAt = snippet.updatedAt,
        )
        mergedKnowledge(
            weaker = projected?.takeIf { isExactPlain(it, fields) },
            stronger = agreed?.takeIf { isExactPlain(it, fields) },
        )?.let { return withoutVaultMembers(it) }

        val known = mergedKnowledge(weaker = projected, stronger = agreed)
        return SyncEnvelope(
            id = snippet.id,
            hlc = localClock(snippet.updatedAt, stored = null, ancestor = known?.hlc, deviceId = deviceId),
            origin = deviceId, secure = false, deleted = false, fields = fields,
            x = known?.let(::withoutVaultMembers)?.x ?: emptyMap(),
        )
    }

    private fun secureEnvelope(
        record: VaultRecord,
        deviceId: String,
        projected: SyncEnvelope?,
        agreed: SyncEnvelope?,
        vaultKid: String?,
    ): SyncEnvelope {
        val fields = secureFields(record)
        mergedKnowledge(
            weaker = projected?.takeIf { isExactSecure(it, record, fields, vaultKid) },
            stronger = agreed?.takeIf { isExactSecure(it, record, fields, vaultKid) },
        )?.let { return it }

        val known = mergedKnowledge(weaker = projected, stronger = agreed)
        // The vault decides which losing versions are still unresolved and whether this is
        // a conflict copy. The sidecar may predate a resolution, so its reserved members
        // are replaced, also by nothing, and never merged back in.
        val extensions = LinkedHashMap<String, JsonValue>()
        for ((key, value) in known?.x ?: emptyMap()) if (!isConflictMember(key)) extensions[key] = value
        restoreConflictMembers(record.x, extensions)
        SwiftSemantics.set(extensions, VAULT_CONTENT_HASH, nonEmpty(record.contentHash)?.let { JsonValue.Text(it) })
        SwiftSemantics.set(extensions, VAULT_KEY_ID, vaultKid?.let { JsonValue.Text(it) })
        return SyncEnvelope(
            id = record.id,
            hlc = localClock(record.updatedAt, stored = record.hlc, ancestor = known?.hlc, deviceId = deviceId),
            origin = deviceId, secure = true, deleted = false, fields = fields, x = extensions,
        )
    }

    /** The body is the sealed text, not the plaintext: that is what lets a locked vault sync. */
    internal fun secureFields(record: VaultRecord): SyncEnvelope.Fields = SyncEnvelope.Fields(
        name = record.name, keyword = record.keyword, content = Utf8.encode(record.sealed), tags = record.tags,
        isEnabled = record.isEnabled, isPinned = record.isPinned,
        createdAt = record.createdAt, updatedAt = record.updatedAt,
    )

    /**
     * Compared with the fields this device would emit, not with the stored ones. They
     * differ only for text `SyncEnvelope.Fields` repairs (a leading U+FEFF, an unpaired
     * surrogate); comparing the stored text would never match its own envelope and would
     * mint a new clock on every read.
     */
    private fun isExactPlain(candidate: SyncEnvelope, fields: SyncEnvelope.Fields): Boolean {
        val known = candidate.fields
        if (candidate.deleted || candidate.secure || known == null) return false
        return sameFields(known, fields) &&
            FoundationText.canonicalEquals(
                Snippet.sanitizedKeyword(known.keyword), Snippet.sanitizedKeyword(fields.keyword),
            )
    }

    /**
     * An envelope from before the vault stamp existed is deliberately not exact: it is
     * projected once more, with the stamp, or it would stay unstamped until somebody
     * edits the record.
     */
    private fun isExactSecure(
        candidate: SyncEnvelope,
        record: VaultRecord,
        fields: SyncEnvelope.Fields,
        vaultKid: String?,
    ): Boolean {
        val storedProvenance = SwiftSemantics.get(record.x, PROVENANCE)?.let { provenance(it) ?: return false }
        val known = candidate.fields
        if (candidate.deleted || !candidate.secure || known == null) return false
        if (!sameFields(known, fields) || !FoundationText.canonicalEquals(known.keyword, fields.keyword)) return false
        if (!sameText(textMember(candidate, VAULT_CONTENT_HASH), nonEmpty(record.contentHash))) return false
        if (!sameText(textMember(candidate, VAULT_KEY_ID), vaultKid)) return false
        val storedConflicts = storedConflictMembers(record.x) ?: return false
        val knownConflicts = candidate.x.filterKeys(ConflictCopies::isContentConflictExtension)
        return SwiftSemantics.dictionariesEqual(knownConflicts, storedConflicts) &&
            SwiftSemantics.optionalValuesEqual(SwiftSemantics.get(candidate.x, PROVENANCE), storedProvenance)
    }

    /** Everything but the keyword. */
    private fun sameFields(known: SyncEnvelope.Fields, fields: SyncEnvelope.Fields): Boolean {
        if (known.isEnabled != fields.isEnabled || known.isPinned != fields.isPinned) return false
        if (known.createdAt != fields.createdAt || known.updatedAt != fields.updatedAt) return false
        if (!FoundationText.canonicalEquals(known.name, fields.name) || !known.contentEquals(fields)) return false
        val knownTags = SnippetTagging.normalizedTags(known.tags)
        val tags = SnippetTagging.normalizedTags(fields.tags)
        return knownTags.size == tags.size && tags.indices.all { FoundationText.canonicalEquals(knownTags[it], tags[it]) }
    }

    /**
     * Whether a live secure [envelope] says exactly what the vault already holds for
     * [record], clock included. Such an echo was authenticated when it was installed and
     * may pass while the vault is locked; changed ciphertext or provenance may not.
     */
    fun matchesExactSecurePrimary(envelope: SyncEnvelope, record: VaultRecord, vaultKid: String): Boolean =
        isExactSecure(envelope, record, secureFields(record), vaultKid) && envelope.hlc == record.hlc

    /** [matchesExactSecurePrimary] for an envelope from before the vault stamp, once this vault's stamp is added. */
    fun matchesExactLegacyUnstampedSecurePrimary(envelope: SyncEnvelope, record: VaultRecord, vaultKid: String): Boolean =
        SwiftSemantics.get(envelope.x, VAULT_KEY_ID) == null &&
            matchesExactSecurePrimary(stamped(envelope, vaultKid), record, vaultKid)

    internal fun stamped(envelope: SyncEnvelope, vaultKid: String): SyncEnvelope {
        val extensions = LinkedHashMap(envelope.x)
        SwiftSemantics.set(extensions, VAULT_KEY_ID, JsonValue.Text(vaultKid))
        return envelope.copy(x = extensions)
    }

    // Envelope to vault record

    /**
     * The vault record an incoming secure [envelope] becomes; `null` for an ordinary
     * record and for a tombstone. Needs no key: the sealed text is stored as it came.
     *
     * - `contentHash` is the carried keyed hash. A legacy peer may omit it; then the hash
     *   of [existing] is kept while the ciphertext is the same, and otherwise it is empty.
     *   The envelope's own `contentHash` is a digest of ciphertext and is never used.
     * - `x` keeps what [existing] has and this build does not understand. Every
     *   unresolved losing version is mirrored into it as an opaque carrier, so losing the
     *   sync files cannot lose the only copy; carriers the envelope no longer has go.
     *
     * @throws Failure when the body is not a sealed value or a losing version belongs to another vault.
     * @throws MergeFailure when the conflict members are malformed, also on a tombstone.
     */
    @Throws(Failure::class, MergeFailure::class, CanonicalJson.Failure::class)
    fun vaultRecord(envelope: SyncEnvelope, preserving: VaultRecord? = null): VaultRecord? {
        if (!envelope.secure) return null
        val fields = envelope.fields
        if (envelope.deleted || fields == null) {
            ConflictCopies.validateContentConflictExtensions(envelope, ofAnySize = true)
            return null
        }
        // Before the validator, which would report the same body as unencodable JSON.
        val sealed = Utf8.decodeStrict(fields.contentBytes) ?: throw Failure.InvalidSecureBody()
        ConflictCopies.validateContentConflictExtensions(envelope, ofAnySize = true)

        val kid = textMember(envelope, VAULT_KEY_ID)
        if (kid != null && carriesVariantOfAnotherVault(envelope, kid)) throw Failure.IncompatibleConflictVault()

        val extensions = LinkedHashMap<String, JsonValue>()
        for ((key, value) in preserving?.x ?: emptyMap()) {
            if (!isCarrier(key) && !isConflictMember(key)) extensions[key] = value
        }
        for ((key, value) in envelope.x) {
            if (!ConflictCopies.isContentConflictExtension(key)) continue
            extensions[ConflictCopies.opaqueCarrierKey(key)] = ConflictCopies.opaqueCarrierValue(value)
        }
        SwiftSemantics.get(envelope.x, PROVENANCE)?.let(::provenance)?.let { extensions[PROVENANCE] = it }

        val preservedHash = preserving?.takeIf { FoundationText.canonicalEquals(it.sealed, sealed) }?.contentHash
        return VaultRecord(
            id = envelope.id, name = fields.name, keyword = fields.keyword, tags = fields.tags,
            isEnabled = fields.isEnabled, isPinned = fields.isPinned,
            createdAt = fields.createdAt, updatedAt = fields.updatedAt, hlc = envelope.hlc,
            contentHash = textMember(envelope, VAULT_CONTENT_HASH) ?: preservedHash ?: "",
            sealed = sealed, x = extensions,
        )
    }

    /** Whether [envelope] carries a losing version sealed by a vault other than [kid]. */
    @Throws(MergeFailure::class, CanonicalJson.Failure::class)
    internal fun carriesVariantOfAnotherVault(envelope: SyncEnvelope, kid: String): Boolean =
        ConflictCopies.secureContentConflictVariants(envelope).any { !sameText(it.vaultKeyId, kid) }

    // Conflict members of a vault record

    private fun isConflictMember(key: String): Boolean =
        ConflictCopies.isContentConflictExtension(key) || FoundationText.canonicalEquals(key, PROVENANCE)

    private fun isCarrier(key: String): Boolean = SwiftStrings.hasPrefix(key, CARRIER_PREFIX)

    private fun restoredKey(carrierKey: String): String =
        ConflictCopies.CONTENT_CONFLICT_EXTENSION_PREFIX + carrierKey.substring(CARRIER_PREFIX.length)

    /**
     * The member a carrier holds, or `null` when it cannot be read. Only the canonical
     * base64 spelling is read, which is the only one written; Foundation would also accept
     * non-zero unused bits, and refusing them only makes a damaged vault stop sooner.
     */
    private fun carriedValue(value: JsonValue): JsonValue? {
        val bytes = value.textOrNull?.let(Base64Std::decodeCanonical) ?: return null
        return try {
            CanonicalJson.parse(bytes)
        } catch (_: CanonicalJson.Failure) {
            null
        }
    }

    /**
     * Writes the conflict members of a vault record's bag [stored] back into the
     * extensions of its envelope. Whatever cannot be read, and two spellings of one
     * member that disagree, become [INVALID_CONFLICT_KEY].
     */
    private fun restoreConflictMembers(stored: Map<String, JsonValue>, extensions: MutableMap<String, JsonValue>) {
        fun invalidate() = SwiftSemantics.set(extensions, INVALID_CONFLICT_KEY, JsonValue.Null)
        fun restore(key: String, value: JsonValue) {
            val existing = SwiftSemantics.get(extensions, key)
            if (existing != null && !SwiftSemantics.valuesEqual(existing, value)) {
                invalidate()
            } else {
                SwiftSemantics.set(extensions, key, value)
            }
        }
        for ((key, value) in stored) {
            when {
                isCarrier(key) -> carriedValue(value)?.let { restore(restoredKey(key), it) } ?: invalidate()
                // Early Apple builds stored the member itself.
                ConflictCopies.isContentConflictExtension(key) -> restore(key, value)
                FoundationText.canonicalEquals(key, PROVENANCE) ->
                    provenance(value)?.let { SwiftSemantics.set(extensions, PROVENANCE, it) } ?: invalidate()
            }
        }
    }

    /** The conflict members of a vault record's bag as an envelope spells them; `null` when one cannot be read. */
    private fun storedConflictMembers(stored: Map<String, JsonValue>): Map<String, JsonValue>? {
        val members = LinkedHashMap<String, JsonValue>()
        for ((key, value) in stored) {
            val (restoredKey, restored) = when {
                isCarrier(key) -> restoredKey(key) to (carriedValue(value) ?: return null)
                ConflictCopies.isContentConflictExtension(key) -> key to value
                else -> continue
            }
            val existing = SwiftSemantics.get(members, restoredKey)
            if (existing != null && !SwiftSemantics.valuesEqual(existing, restored)) return null
            SwiftSemantics.set(members, restoredKey, restored)
        }
        return members
    }

    /** [value] when it is a well-formed `conflictCopy.v1`, rebuilt from its parts; otherwise `null`. */
    private fun provenance(value: JsonValue): JsonValue? {
        val members = value.objectOrNull ?: return null
        if (members.keys != PROVENANCE_KEYS || members.getValue("version").longOrNull != 1L) return null
        val sourceId = members.getValue("sourceID").textOrNull?.let(Uuids::parseLowercase) ?: return null
        val fingerprint = members.getValue("fingerprint").textOrNull ?: return null
        if (fingerprint.length != 64 || !fingerprint.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return ConflictCopies.conflictCopyProvenance(sourceId, fingerprint)
    }

    // Knowledge

    /**
     * What the two sources know together: the newer envelope with the union of both bags.
     * [stronger] wins a member they disagree on. Reserved conflict members are different:
     * picking one could drop the only copy of a losing body, so a disagreement becomes
     * [INVALID_CONFLICT_KEY].
     */
    private fun mergedKnowledge(weaker: SyncEnvelope?, stronger: SyncEnvelope?): SyncEnvelope? {
        if (weaker == null) return stronger
        if (stronger == null) return weaker
        val newest = if (weaker.hlc >= stronger.hlc) weaker else stronger
        // The usual case. Keeping the instance lets the sidecar reuse what it has encoded.
        if (sameBag(weaker.x, stronger.x)) return newest
        val extensions = LinkedHashMap(newest.x)
        mergeExtensions(weaker.x, extensions, authoritative = false)
        mergeExtensions(stronger.x, extensions, authoritative = true)
        return newest.copy(x = extensions)
    }

    /** Whether two bags hold the same strings and nothing else, so that their union is either of them. */
    private fun sameBag(first: Map<String, JsonValue>, second: Map<String, JsonValue>): Boolean =
        first.size == second.size && first.all { (key, value) -> value.utf8OrNull != null && second[key] == value }

    private fun mergeExtensions(
        source: Map<String, JsonValue>,
        into: MutableMap<String, JsonValue>,
        authoritative: Boolean,
    ) {
        for ((key, value) in source) {
            val existing = SwiftSemantics.get(into, key)
            when {
                existing == null || SwiftSemantics.valuesEqual(existing, value) -> SwiftSemantics.set(into, key, value)
                isConflictMember(key) -> SwiftSemantics.set(into, INVALID_CONFLICT_KEY, JsonValue.Null)
                authoritative -> SwiftSemantics.set(into, key, value)
            }
        }
    }

    /**
     * The hash and the vault id describe sealed bytes. Known from before a demotion, they
     * would lie about a plain body and wedge the next three-way merge.
     */
    private fun withoutVaultMembers(envelope: SyncEnvelope): SyncEnvelope {
        if (listOf(VAULT_CONTENT_HASH, VAULT_KEY_ID).none { SwiftSemantics.get(envelope.x, it) != null }) return envelope
        val kept = LinkedHashMap(envelope.x)
        SwiftSemantics.set(kept, VAULT_CONTENT_HASH, null)
        SwiftSemantics.set(kept, VAULT_KEY_ID, null)
        return envelope.copy(x = kept)
    }

    /**
     * The clock of a local edit. A function of its inputs, because the library is read
     * more than once before a push and a second reading must not look like another edit:
     * the vault store's own clock while it is this device's and above [ancestor];
     * otherwise the later of [updatedAt] and the millisecond after [ancestor].
     */
    private fun localClock(updatedAt: Double, stored: Hlc?, ancestor: Hlc?, deviceId: String): Hlc {
        val device = Hlc.normalizedDevice(deviceId)
        if (stored != null && FoundationText.canonicalEquals(stored.device, device) && (ancestor == null || stored > ancestor)) {
            return stored
        }
        val floor = if (ancestor == null) 0L else minOf(ancestor.wallMs + 1, Hlc.MAX_WALL_MS)
        val wall = maxOf(AppleTime.hlcMillis(updatedAt), floor)
        val counter = if (ancestor != null && wall == ancestor.wallMs) minOf(ancestor.counter + 1, Hlc.MAX_COUNTER) else 0
        return Hlc.of(wall, counter, device)
    }

    internal fun textMember(envelope: SyncEnvelope, key: String): String? = SwiftSemantics.get(envelope.x, key)?.textOrNull

    internal fun sameText(first: String?, second: String?): Boolean =
        if (first == null || second == null) first == null && second == null else FoundationText.canonicalEquals(first, second)

    private fun nonEmpty(text: String): String? = text.ifEmpty { null }
}
