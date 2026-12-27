package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.SecureMoveRefused
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * What a promotion or demotion made on this device does to the projection (the pure part
 * of `SecureSnippetStore.promote`, `demote` and `transitionEnvelope`).
 *
 * The move changes which file can hold a record's extensions, so its envelope is written
 * to the sidecar before the files change, always the secure one: the destination of a
 * promotion, the source of a demotion. A crash can leave stale metadata there, never a
 * body that is supposed to be sealed. After a demotion the next projection finds a plain
 * record that differs from what is known, drops the vault members and stamps it as a
 * local edit.
 *
 * `core.vault.SecureSyncBookkeeping` is the caller; reading base and journal and writing
 * the sidecar are its part.
 */
object SecureMoves {

    /**
     * The current envelope of the record that is about to move, for
     * `PreparedSecureMove.sourceHlc` and, on a demotion, for the sidecar.
     *
     * @throws SecureMoveRefused when the record is gone or its conflict metadata is malformed.
     */
    @Throws(SecureMoveRefused::class)
    fun source(
        id: UUID,
        snippets: List<Snippet>,
        records: List<VaultRecord>,
        vaultKid: String,
        deviceId: String,
        metadata: Map<UUID, SyncEnvelope>,
        agreed: Map<UUID, SyncEnvelope>,
    ): SyncEnvelope {
        val envelope = LibraryProjection.currentEnvelopes(
            snippets.filter { it.id == id }, records.filter { it.id == id }, deviceId, metadata, agreed, vaultKid,
        )[id] ?: throw SecureMoveRefused("snippet changed while preparing its secure move")
        try {
            ConflictCopies.validateContentConflictExtensions(envelope, ofAnySize = true)
        } catch (_: MergeFailure) {
            throw malformed()
        } catch (_: CanonicalJson.Failure) {
            throw malformed()
        }
        val provenance = SwiftSemantics.get(envelope.x, ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY)
        if (provenance != null && !ConflictCopies.hasValidConflictCopyIdentity(envelope)) throw malformed()
        return envelope
    }

    private fun malformed() = SecureMoveRefused("conflict metadata is malformed; refusing to move the snippet")

    class Promotion(
        /** For the sidecar, before the files change. Its body is ciphertext. */
        val envelope: SyncEnvelope,
        /** For the vault: the sealed destination with the conflict members its source carried. */
        val record: VaultRecord,
    )

    /**
     * The promotion of [source] into [destination], a record sealed under [vaultKid] and
     * stamped above [source]'s clock.
     *
     * @throws SecureMoveRefused when a losing version [source] carries belongs to another vault.
     */
    @Throws(SecureMoveRefused::class)
    fun promotion(source: SyncEnvelope, destination: VaultRecord, vaultKid: String, origin: String): Promotion {
        val extensions = LinkedHashMap(source.x)
        SwiftSemantics.set(
            extensions, SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY, JsonValue.Text(destination.contentHash),
        )
        SwiftSemantics.set(extensions, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, JsonValue.Text(vaultKid))
        val envelope = SyncEnvelope(
            id = destination.id, hlc = destination.hlc, origin = origin, secure = true, deleted = false,
            fields = LibraryProjection.secureFields(destination), x = extensions,
        )
        val record = try {
            LibraryProjection.vaultRecord(envelope)
        } catch (_: MergeFailure) {
            throw malformed()
        } catch (_: CanonicalJson.Failure) {
            throw malformed()
        } catch (_: LibraryProjection.Failure) {
            throw malformed()
        }
        return Promotion(envelope, record ?: throw malformed())
    }
}
