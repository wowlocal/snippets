package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.assertEquals

// Shared by the journal tests. Every body, id and "sealed" text is fictional test data.

internal const val DEVICE_A = "aaaaaaa1"
internal const val DEVICE_B = "bbbbbbb2"

/** `Date(timeIntervalSince1970:)`. */
internal fun time(unixSeconds: Double): Double = MergeFixtures.unix(unixSeconds)

internal fun version(text: String): SyncRecordVersion = SyncRecordVersion(text.toByteArray())

internal fun bodyOf(envelope: SyncEnvelope?): String? = envelope?.fields?.let { String(it.content, Charsets.UTF_8) }

internal fun baseOf(vararg envelopes: SyncEnvelope): SyncBase = SyncBase.EMPTY.recording(envelopes.asList())

internal fun libraryOf(vararg envelopes: SyncEnvelope): Map<UUID, SyncEnvelope> = envelopes.associateBy { it.id }

/** The journal as the next process would read it. */
internal fun restarted(journal: SyncJournal): SyncJournal = SyncJournalCodec.decode(SyncJournalCodec.encode(journal)).also {
    assertEquals(journal, it, "a restart changes nothing")
}

internal fun requirementOf(journal: SyncJournal, copy: SyncEnvelope): SyncJournal.ConflictRequirement {
    val provenance = ConflictCopies.conflictCopyProvenance(copy)!!
    return journal.dependency(provenance.sourceId)!!.requirements.getValue(provenance.fingerprint)
}

/** An ordinary conflict: A's edit loses to B's and is preserved as [copy]. */
internal class PlainConflict(
    sourceId: UUID = UUID.fromString("30000000-0000-4000-8000-000000000001"),
    losingBody: String = "losing edit",
    losingRevision: Long = 200,
) {
    val ancestor = MergeFixtures.plainEnvelope(sourceId, 100, DEVICE_A, "ancestor")
    val losing = MergeFixtures.plainEnvelope(sourceId, losingRevision, DEVICE_A, losingBody)
    val winning = MergeFixtures.plainEnvelope(sourceId, 300, DEVICE_B, "winning edit")
    private val outcome = EnvelopeMerge.merge(ancestor, losing, winning)
    val source: SyncEnvelope = outcome.survivor!!
    val copy: SyncEnvelope = outcome.conflictCopies.single()
    val both: Map<UUID, SyncEnvelope> = libraryOf(source, copy)

    /** A later user edit of the copy (C1). */
    fun editedCopy(body: String = "later edit of the copy", revision: Long = 400): SyncEnvelope =
        MergeFixtures.plainEnvelope(
            copy.id, revision, DEVICE_B, body, name = "User-edited copy", keyword = "", tags = copy.fields!!.tags, x = copy.x,
        )

    fun editedSource(body: String, revision: Long): SyncEnvelope =
        MergeFixtures.plainEnvelope(source.id, revision, DEVICE_B, body)
}

/**
 * A secure conflict: the survivor carries the losing body as a sealed member of `x`.
 * Neither the merge nor the journal opens a seal, so any text stands for one.
 */
internal class SecureConflict(
    val sourceId: UUID = UUID.fromString("10000000-0000-4000-8000-000000000006"),
    losingBody: String = "losing",
    losingRevision: Long = 200,
    losingDevice: String = DEVICE_A,
) {
    val ancestor = secure(100, DEVICE_A, "ancestor")
    val losing = secure(losingRevision, losingDevice, losingBody)
    val winning = secure(300, DEVICE_B, "winning")

    /** The merged source, with its carrier. */
    val source: SyncEnvelope = EnvelopeMerge.merge(ancestor, losing, winning).survivor!!
    val variant: ConflictCopies.SecureContentConflictVariant = ConflictCopies.secureContentConflictVariants(source).single()
    val carrier: JsonValue = source.x.getValue(variant.extensionKey)

    /** The source once its carrier was removed. */
    val release: SyncEnvelope = ConflictCopies.resolvingContentConflicts(source, mapOf(variant.extensionKey to carrier))!!

    fun secure(revision: Long, device: String, body: String): SyncEnvelope = MergeFixtures.secureEnvelope(
        sourceId, revision, device, sealed = "v1.sealed.$body", contentHash = "keyed-hash-$body", vaultKid = VAULT_KID,
        tags = listOf("vault", "shared"), isPinned = true,
        x = mapOf("futureNested" to JsonValue.obj("array" to JsonValue.array(JsonValue.of(7), JsonValue.of(2.5), JsonValue.Null))),
    )

    companion object {
        const val VAULT_KID = "11111111-2222-4333-8444-555555555555"
        fun id(index: Int): UUID = UUID.fromString("10000000-0000-4000-8000-%012x".format(index))
    }
}

/** The sealed copy (C0) a materializer makes of [variant]. Another [nonce] is another sealing of the same body. */
internal fun sealedCopy(variant: ConflictCopies.SecureContentConflictVariant, nonce: String = "nonce-1"): SyncEnvelope {
    val fields = variant.fields
    return SyncEnvelope.secureRecord(
        id = variant.copyId, name = ConflictCopies.secureConflictName(fields.name, fields.updatedAt), keyword = "",
        plaintext = "v1.$nonce.${variant.vaultContentHash}".toByteArray(), tags = fields.tags + "conflict",
        isEnabled = false, isPinned = false, createdAt = fields.createdAt, updatedAt = fields.updatedAt,
        hlc = variant.sourceHlc, origin = variant.sourceOrigin,
        x = variant.sourceExtensions + (
            ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to
                ConflictCopies.conflictCopyProvenance(variant.sourceId, variant.fingerprint)
            ),
    )
}

internal fun sealedCopy(conflict: SecureConflict, nonce: String = "nonce-1"): SyncEnvelope = sealedCopy(conflict.variant, nonce)

internal fun SyncEnvelope.at(hlc: Hlc, origin: String = hlc.device): SyncEnvelope = copy(hlc = hlc, origin = origin)
