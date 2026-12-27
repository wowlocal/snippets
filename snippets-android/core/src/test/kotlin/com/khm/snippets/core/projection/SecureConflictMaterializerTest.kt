package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures.canonical
import com.khm.snippets.core.merge.MergeFixtures.hlc
import com.khm.snippets.core.merge.MergeFixtures.text
import com.khm.snippets.core.merge.MergeFixtures.utf8
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.vault.VaultTimestamp
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `SyncSecureConflictMaterializationContractTests.swift`, vector V13, and the copy half of the durability suite. */
class SecureConflictMaterializerTest {

    private val shared = TestVault.SHARED
    private val provenanceKey = ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY

    private fun materialize(
        conflict: SecureConflict,
        records: List<VaultRecord> = listOf(conflict.sourceRecord),
        snippets: List<Snippet> = emptyList(),
        envelope: SyncEnvelope = conflict.survivor,
        kid: String = shared.kid,
        nonces: NonceSource = NonceSource.System,
    ) = SecureConflictMaterializer.materialize(envelope, shared.keyring, kid, snippets, records, nonces)

    private fun project(records: List<VaultRecord>, device: String = DEVICE_B) =
        LibraryProjection.currentEnvelopes(emptyList(), records, device, emptyMap(), vaultKid = shared.kid)

    @Test fun materializesExactDisabledCopyAndKeepsSourceVariantUnresolved() {
        val conflict = SecureConflict()
        val variant = conflict.variant
        val before = canonical(conflict.survivor)
        val result = materialize(conflict)

        assertEquals(listOf(variant.copyId), result.materializedIds)
        assertEquals(2, result.records.size)
        assertEquals(conflict.sourceRecord, result.records.single { it.id == variant.sourceId })
        assertEquals(before, canonical(conflict.survivor))

        val copy = result.records.single { it.id == variant.copyId }
        assertEquals("Shared secure snippet (conflict 1970-01-01 00:00 UTC)", copy.name)
        assertEquals("", copy.keyword)
        assertEquals(listOf("vault", "shared", "conflict"), copy.tags)
        assertTrue(!copy.isEnabled && !copy.isPinned)
        assertEquals(variant.fields.createdAt, copy.createdAt)
        assertEquals(variant.fields.updatedAt, copy.updatedAt)
        assertEquals(variant.sourceHlc, copy.hlc)
        assertEquals(variant.vaultContentHash, copy.contentHash)
        assertEquals(mapOf(provenanceKey to ConflictCopies.conflictCopyProvenance(variant.sourceId, variant.fingerprint)), copy.x)

        val sourceSeal = String(variant.fields.content)
        assertNotEquals(sourceSeal, copy.sealed)
        assertEquals("losing secret from device A", shared.reveal(copy))
        assertFailsWith<SnippetCrypto.Failure.AuthenticationFailed> { shared.reveal(copy.copy(id = variant.sourceId)) }
        assertFailsWith<SnippetCrypto.Failure.AuthenticationFailed> { shared.reveal(copy.copy(sealed = sourceSeal)) }

        val reprojected = project(result.records).getValue(variant.sourceId)
        assertEquals(canonical(conflict.variantValue), canonical(reprojected.x.getValue(variant.extensionKey)))
    }

    @Test fun matchingProvenanceMakesRetryIdempotentWithoutResealingOrRestoringEdits() {
        val conflict = SecureConflict()
        val edited = materialize(conflict).records.map {
            if (it.id != conflict.variant.copyId) it
            else it.copy(name = "User renamed the copy", tags = listOf("reviewed", "conflict"), updatedAt = 999.0)
        }
        val retried = materialize(conflict, edited)
        assertEquals(edited, retried.records)
        assertEquals(emptyList(), retried.materializedIds)
        assertNotEquals("User renamed the copy", retried.evidenceRecords.single().name, "evidence is the first version, not the edit")
    }

    @Test fun matchingProvenanceDoesNotAuthorizeCorruptExistingCopy() {
        val conflict = SecureConflict()
        fun withSeal(seal: String) = materialize(conflict).records.map {
            if (it.id == conflict.variant.copyId) it.copy(sealed = seal) else it
        }
        assertFailsWith<SecureConflictMaterializer.Failure.MalformedVariant> {
            materialize(conflict, withSeal("not-an-authenticated-vault-seal"))
        }
        assertFailsWith<SecureConflictMaterializer.Failure.ContentHashMismatch> {
            materialize(conflict, withSeal(shared.seal(conflict.variant.copyId, "authenticated but unrelated conflict body")))
        }
    }

    @Test fun mismatchedVaultKIDFailsBeforeCreatingAnyRecord() {
        assertFailsWith<SecureConflictMaterializer.Failure.IncompatibleVault> { materialize(SecureConflict(), kid = "different-vault-kid") }
    }

    @Test fun copyIDCollisionFailsForEitherPlainOrUnrelatedSecureOccupant() {
        val conflict = SecureConflict()
        val copyId = conflict.variant.copyId
        val plain = Snippet(copyId, "Unrelated plain snippet", "occupied", "must survive", createdAt = 1.0, updatedAt = 2.0)
        assertFailsWith<SecureConflictMaterializer.Failure.IdentifierCollision> { materialize(conflict, snippets = listOf(plain)) }
        val unrelated = shared.record(copyId, "unrelated")
        assertFailsWith<SecureConflictMaterializer.Failure.IdentifierCollision> {
            materialize(conflict, listOf(conflict.sourceRecord, unrelated))
        }
        // A damaged vault that repeats the id, the genuine copy first.
        val genuine = materialize(conflict).records
        assertFailsWith<SecureConflictMaterializer.Failure.IdentifierCollision> { materialize(conflict, genuine + unrelated) }
    }

    @Test fun malformedReservedVariantMapsToClosedMaterializerFailure() {
        val conflict = SecureConflict()
        val damaged = LinkedHashMap(conflict.variantValue.objectOrNull!!)
        damaged["copyID"] = text("00000000-0000-4000-8000-0000000000ff")
        assertFailsWith<SecureConflictMaterializer.Failure.MalformedVariant> {
            materialize(conflict, envelope = conflict.survivor.withExtension(conflict.variant.extensionKey, JsonValue.Object(damaged)))
        }
    }

    @Test fun authenticatedPlaintextMustMatchVariantContentHash() {
        val conflict = SecureConflict()
        val badLoser = conflict.losing.withExtension(SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY, text("0".repeat(32)))
        val survivor = EnvelopeMerge.merge(conflict.ancestor, badLoser, conflict.winning).survivor!!
        assertFailsWith<SecureConflictMaterializer.Failure.ContentHashMismatch> { materialize(conflict, envelope = survivor) }
    }

    @Test fun materializedCopyDropsUnapprovedSourceExtensionsButRetainsProvenanceWithoutSidecars() {
        val conflict = SecureConflict()
        assertEquals(
            setOf(SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY, SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY),
            conflict.variant.sourceExtensions.keys,
        )
        val copy = project(materialize(conflict).records).getValue(conflict.variant.copyId)
        assertNull(copy.x["futureNested"])
        assertTrue(ConflictCopies.hasValidConflictCopyIdentity(copy))
        // A second device that gets only the copy keeps the fact in its vault file.
        val restored = project(listOf(LibraryProjection.vaultRecord(copy)!!), DEVICE_A).getValue(copy.id)
        assertNull(restored.x["futureNested"])
        assertTrue(ConflictCopies.hasValidConflictCopyIdentity(restored))
    }

    @Test fun aRecordWithoutADateGetsFoundationsNameAndNotAPermanentHalt() {
        val conflict = SecureConflict(losingName = "", losingUpdatedAt = VaultTimestamp.DISTANT_PAST)
        val copy = materialize(conflict).evidenceRecords.single()
        assertEquals("Untitled (conflict 0001-01-01 00:00 UTC)", copy.name)
        // Decision of 2026-12-26: a bad date never stops sync. These were refused before; now
        // every date gets the name Foundation gives it, the empty stamp included.
        val names = mapOf(-7e10 to "0219-10-19 19:33 UTC", 3e11 to "11507-08-17 05:20 UTC", 1e15 to "")
        for ((updatedAt, stamp) in names) {
            assertEquals("Lost (conflict $stamp)", materialize(SecureConflict(losingName = "Lost", losingUpdatedAt = updatedAt)).evidenceRecords.single().name)
        }
    }

    // Evidence

    private fun evidence(conflict: SecureConflict): SyncEnvelope = RemoteApplication.prepareEvidence(
        listOf(conflict.survivor), LibrarySnapshot(emptyList(), shared.document(listOf(conflict.sourceRecord))), shared.open,
    ).single()

    @Test fun preparedEvidenceIsExactlyTheUntouchedCopy() {
        val conflict = SecureConflict()
        val prepared = evidence(conflict)
        fun check(envelope: SyncEnvelope) =
            SecureConflictMaterializer.validatePreparedEvidence(envelope, conflict.variant, shared.keyring, shared.kid)
        check(prepared)
        assertEquals(conflict.variant.sourceOrigin, prepared.origin)

        fun withFields(change: SyncEnvelope.Fields.() -> SyncEnvelope.Fields) = SyncEnvelope(
            prepared.id, prepared.hlc, prepared.origin, true, false, prepared.fields!!.change(), prepared.x,
        )
        val altered = listOf(
            prepared.copy(hlc = hlc(201)), prepared.copy(origin = DEVICE_B), prepared.withExtension("future", JsonValue.of(1)),
            withFields { copy(name = "renamed") }, withFields { copy(keyword = "k") }, withFields { copy(tags = listOf("conflict")) },
            withFields { copy(isEnabled = true) }, withFields { copy(isPinned = true) },
            withFields { copy(createdAt = 5.0) }, withFields { copy(updatedAt = 5.0) },
        )
        for ((index, envelope) in altered.withIndex()) {
            assertFailsWith<SecureConflictMaterializer.Failure.MalformedVariant>("alteration $index") { check(envelope) }
        }
        val otherBody = withFields { copy(content = utf8(shared.seal(prepared.id, "another body"))) }
        assertFailsWith<SecureConflictMaterializer.Failure.ContentHashMismatch> { check(otherBody) }
        assertFailsWith<SecureConflictMaterializer.Failure.IncompatibleVault> {
            check(prepared.withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, null))
        }
    }

    @Test fun twoSourcesCannotClaimOneCopy() {
        val conflict = SecureConflict()
        assertFailsWith<SecureConflictMaterializer.Failure.IdentifierCollision> {
            SecureConflictMaterializer.prepareEvidenceRecords(listOf(conflict.survivor, conflict.survivor), shared.keyring, shared.kid)
        }
    }

    // V13

    @Test fun materializedCopiesMatchSwiftFieldForField() {
        val cases = SwiftVectors.cases("V13-secure-conflict", "secure-conflict")
        assertEquals(2, cases.size)
        for (case in cases) {
            val kid = case.string("kid")
            val keyring = SnippetCrypto.Keyring(case.bytes("vaultKeyHex"), case.bytes("vaultSaltHex"))
            val survivor = SyncEnvelope.parse(case.obj("survivor").bytes("canonicalHex"))
            val expected = case.obj("materializedCopy")
            val nonce = ByteArray(12) { 0x42 }
            val result = SecureConflictMaterializer.materialize(
                survivor, keyring, kid, emptyList(), listOf(LibraryProjection.vaultRecord(survivor)!!), { nonce.copyOf() },
            )
            val copy = result.evidenceRecords.single()
            assertEquals(result.records.last(), copy, case.label)
            assertEquals(UUID.fromString(expected.string("id")), copy.id, case.label)
            assertEquals(expected.string("name"), copy.name, case.label)
            assertEquals(expected.string("keyword"), copy.keyword, case.label)
            assertEquals(expected.strings("tags"), copy.tags, case.label)
            assertEquals(expected.boolean("isEnabled"), copy.isEnabled, case.label)
            assertEquals(expected.boolean("isPinned"), copy.isPinned, case.label)
            assertEquals(expected.double("createdAt").toRawBits(), copy.createdAt.toRawBits(), case.label)
            assertEquals(expected.double("updatedAt").toRawBits(), copy.updatedAt.toRawBits(), case.label)
            assertEquals(expected.string("hlc"), copy.hlc.string, case.label)
            assertEquals(expected.string("contentHash"), copy.contentHash, case.label)
            assertEquals(setOf(provenanceKey), copy.x.keys, case.label)
            assertEquals(case.obj("variant").string("fingerprint"), copy.x.getValue(provenanceKey).objectOrNull!!["fingerprint"]!!.textOrNull)
            val opened = SnippetCrypto.open(copy.sealed, SnippetCrypto.RecordContext(kid, copy.id), keyring)
            assertContentEquals(Bytes.fromHex(expected.string("sealedOpensToHex")), opened, case.label)
        }
    }
}
