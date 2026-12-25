package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.vault.VaultTimestamp
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * Turns the losing versions a survivor carries into vault records of their own, once the
 * vault key is there (`SyncSecureConflictMaterializer.swift`).
 *
 * A seal is bound to its record id, so a losing body has to be opened under the source's
 * id and sealed again under the copy's. Id, fields, clock and keyed hash of the copy are
 * the same on every device; only the ciphertext differs, by its nonce.
 *
 * Pure: the caller writes the returned records in the transaction that installs the
 * survivor. The survivor keeps its variants; the journal has them removed
 * ([RemoteApplication.resolveCarriers]) once the backend has confirmed the copies.
 */
object SecureConflictMaterializer {

    /** Instances compare by case. */
    sealed class Failure(message: String) : Exception(message) {

        /** The conflict data is malformed, or an existing copy does not open. */
        class MalformedVariant : Failure("a secure conflict variant is malformed")

        /** The losing version was sealed by another vault than the one the key belongs to. */
        class IncompatibleVault : Failure("a secure conflict variant belongs to another vault")

        /** The copy id is taken by a record that is not this copy, or by more than one. */
        class IdentifierCollision : Failure("the id of a secure conflict copy is occupied")

        /** The body opened, and is not the one its keyed hash describes. */
        class ContentHashMismatch : Failure("a secure conflict body does not match its keyed hash")

        override fun equals(other: Any?): Boolean = other != null && other.javaClass == javaClass
        override fun hashCode(): Int = javaClass.hashCode()
    }

    class Result(
        /** The given records, with the new copies appended. */
        val records: List<VaultRecord>,
        /** The copies that were added, in the order of [ConflictCopies.idOrder]. */
        val materializedIds: List<UUID>,
        /**
         * One freshly sealed copy per losing version, also for those that existed already
         * and may have been edited since. The journal freezes these bytes.
         */
        val evidenceRecords: List<VaultRecord>,
    )

    /**
     * Opens every version 1 variant of [envelope] and seals it under its copy id.
     *
     * A copy that is already there is authenticated and then left exactly as it is, with
     * whatever the user changed in it. Members of a newer format are skipped.
     *
     * @throws Failure and nothing is returned; a body that does not open under the
     *   source's id throws [SnippetCrypto.Failure].
     */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun materialize(
        envelope: SyncEnvelope,
        keyring: SnippetCrypto.Keyring,
        vaultKid: String,
        existingSnippets: List<Snippet>,
        existingRecords: List<VaultRecord>,
        nonces: NonceSource = NonceSource.System,
    ): Result {
        val variants = try {
            ConflictCopies.validateContentConflictExtensions(envelope)
            ConflictCopies.secureContentConflictVariants(envelope)
        } catch (_: MergeFailure) {
            throw Failure.MalformedVariant()
        } catch (_: CanonicalJson.Failure) {
            throw Failure.MalformedVariant()
        }
        val records = ArrayList(existingRecords)
        val materialized = ArrayList<UUID>()
        val evidence = ArrayList<VaultRecord>()

        for (variant in variants) {
            val sealed = Utf8.decodeStrict(variant.fields.contentBytes)
            val expectedHash = variant.vaultContentHash
            if (!LibraryProjection.sameText(variant.vaultKeyId, vaultKid) || sealed == null || expectedHash == null) {
                throw Failure.IncompatibleVault()
            }
            val provenance = ConflictCopies.conflictCopyProvenance(variant.sourceId, variant.fingerprint)

            if (existingSnippets.any { it.id == variant.copyId }) throw Failure.IdentifierCollision()
            val occupants = records.filter { it.id == variant.copyId }
            // No writer repeats an id. In a damaged vault that does, accepting the first
            // would let an unrelated second one win the next projection.
            if (occupants.size > 1) throw Failure.IdentifierCollision()
            val existing = occupants.firstOrNull()
            if (existing != null) {
                val stored = SwiftSemantics.get(existing.x, ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY)
                if (!SwiftSemantics.optionalValuesEqual(stored, provenance)) throw Failure.IdentifierCollision()
                authenticate(existing.sealed, existing.contentHash, existing.id, vaultKid, keyring)
            }

            val (resealed, _) = SecureSnippetStore.resealUnderAnotherId(
                sealed, vaultKid, sourceId = variant.sourceId, targetId = variant.copyId,
                keyring = keyring, expectedContentHash = expectedHash, nonces = nonces,
            ) ?: throw Failure.ContentHashMismatch()

            val fields = variant.fields
            val copy = VaultRecord(
                id = variant.copyId,
                name = conflictName(fields.name, fields.updatedAt),
                // Never reachable by typing, and never a second owner of the source's keyword.
                keyword = "",
                tags = SnippetTagging.normalizedTags(fields.tags + CONFLICT_TAG),
                isEnabled = false, isPinned = false,
                createdAt = fields.createdAt, updatedAt = fields.updatedAt,
                hlc = variant.sourceHlc, contentHash = expectedHash, sealed = resealed,
                x = mapOf(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to provenance),
            )
            evidence.add(copy)
            if (existing == null) {
                records.add(copy)
                materialized.add(copy.id)
            }
        }
        return Result(
            records = records,
            materializedIds = materialized.sortedWith(ConflictCopies.idOrder),
            evidenceRecords = evidence.sortedWith(compareBy(ConflictCopies.idOrder) { it.id }),
        )
    }

    /**
     * The copies of every losing version [envelopes] carry, without looking at what
     * occupies their ids (`prepareEvidenceRecords`). Sorted by id.
     *
     * @throws Failure.IdentifierCollision when two of them claim one copy id.
     */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun prepareEvidenceRecords(
        envelopes: List<SyncEnvelope>,
        keyring: SnippetCrypto.Keyring,
        vaultKid: String,
        nonces: NonceSource = NonceSource.System,
    ): List<VaultRecord> {
        val unique = HashMap<UUID, VaultRecord>()
        for (envelope in envelopes) {
            val result = materialize(envelope, keyring, vaultKid, emptyList(), emptyList(), nonces)
            for (record in result.evidenceRecords) {
                if (unique.put(record.id, record) != null) throw Failure.IdentifierCollision()
            }
        }
        return unique.values.sortedWith(compareBy(ConflictCopies.idOrder) { it.id })
    }

    /**
     * Authenticates the body of a secure record that arrived from elsewhere. Provenance
     * says which copy a record is, not that its body is genuine, and an envelope without
     * a vault stamp does not even say whose key sealed it.
     *
     * @param requireVaultStamp `false` for an envelope from before the stamp existed.
     */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun validateIncomingSecureCopy(
        envelope: SyncEnvelope,
        keyring: SnippetCrypto.Keyring,
        vaultKid: String,
        requireVaultStamp: Boolean = true,
    ) {
        val sealed = envelope.vaultFields?.let { Utf8.decodeStrict(it.contentBytes) }
        val expectedHash = LibraryProjection.textMember(envelope, SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY)
        val stamp = LibraryProjection.textMember(envelope, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY)
        if (requireVaultStamp && !LibraryProjection.sameText(stamp, vaultKid) || sealed == null || expectedHash == null) {
            throw Failure.IncompatibleVault()
        }
        authenticate(sealed, expectedHash, envelope.id, vaultKid, keyring)
    }

    /**
     * Checks that [evidence] is the untouched copy of [variant] and not a later edit that
     * kept its provenance. The ciphertext is not compared, because it holds a random
     * nonce; the keyed hash and every derived field are.
     */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun validatePreparedEvidence(
        evidence: SyncEnvelope,
        variant: ConflictCopies.SecureContentConflictVariant,
        keyring: SnippetCrypto.Keyring,
        vaultKid: String,
    ) {
        validateIncomingSecureCopy(evidence, keyring, vaultKid)
        val fields = evidence.fields ?: throw Failure.MalformedVariant()
        val source = variant.fields
        val expectedTags = SnippetTagging.normalizedTags(source.tags + CONFLICT_TAG)
        val tags = SnippetTagging.normalizedTags(fields.tags)
        val matches = evidence.hlc == variant.sourceHlc &&
            FoundationText.canonicalEquals(evidence.origin, variant.sourceOrigin) &&
            SwiftSemantics.optionalValuesEqual(
                SwiftSemantics.get(evidence.x, SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY),
                SwiftSemantics.get(variant.sourceExtensions, SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY),
            ) &&
            FoundationText.canonicalEquals(fields.name, conflictName(source.name, source.updatedAt)) &&
            fields.keyword.isEmpty() &&
            tags.size == expectedTags.size && tags.indices.all { FoundationText.canonicalEquals(tags[it], expectedTags[it]) } &&
            !fields.isEnabled && !fields.isPinned &&
            fields.createdAt == source.createdAt && fields.updatedAt == source.updatedAt &&
            evidence.x.size == COPY_EXTENSION_KEYS.size && COPY_EXTENSION_KEYS.all { SwiftSemantics.get(evidence.x, it) != null }
        if (!matches) throw Failure.MalformedVariant()
    }

    private fun authenticate(
        sealed: String,
        expectedHash: String,
        recordId: UUID,
        vaultKid: String,
        keyring: SnippetCrypto.Keyring,
    ) {
        val authentic = try {
            SecureSnippetStore.authenticateSealed(sealed, vaultKid, recordId, expectedHash, keyring)
        } catch (failure: SnippetCrypto.Failure.CryptoUnavailable) {
            // The platform failed, not the record.
            throw failure
        } catch (_: SnippetCrypto.Failure) {
            throw Failure.MalformedVariant()
        }
        if (!authentic) throw Failure.ContentHashMismatch()
    }

    /**
     * [ConflictCopies.secureConflictName], and Foundation's Julian dates before
     * 1582-10-15, which that function refuses. They are reached: a vault record without
     * a readable date gets `distantPast` (0001-01-01), and refusing to name its losing
     * version would stop sync for good. `vault.json` prints the same calendar.
     */
    internal fun conflictName(name: String, updatedAt: Double): String = try {
        ConflictCopies.secureConflictName(name, updatedAt)
    } catch (_: MergeFailure.UnrepresentableConflictDate) {
        if (!(updatedAt >= VaultTimestamp.DISTANT_PAST && updatedAt < 0)) throw Failure.MalformedVariant()
        val stamp = VaultTimestamp.string(updatedAt)   // yyyy-MM-ddTHH:mm:ss.SSSZ
        "${name.ifEmpty { "Untitled" }} (conflict ${stamp.substring(0, 10)} ${stamp.substring(11, 16)} UTC)"
    }

    private const val CONFLICT_TAG = "conflict"

    private val COPY_EXTENSION_KEYS = listOf(
        SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY,
        SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY,
        ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY,
    )
}
