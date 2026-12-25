package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.MergeFixtures.canonical
import com.khm.snippets.core.merge.MergeFixtures.hlc
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.merge.MergeFixtures.text
import com.khm.snippets.core.merge.MergeFixtures.utf8
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.vault.VaultTimestamp
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `SyncLibraryProjectionTests.swift` and the projection half of `SyncSecureConflictVariantDurabilityTests.swift`. */
class LibraryProjectionTest {

    private val localDevice = "11111111"
    private val remoteDevice = "22222222"
    private val hashKey = SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY
    private val kidKey = SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY
    private val shared = TestVault.SHARED

    private fun envelope(
        id: UUID,
        clock: Hlc,
        secure: Boolean = false,
        content: ByteArray = utf8("body"),
        origin: String = remoteDevice,
        x: Map<String, JsonValue> = emptyMap(),
    ) = SyncEnvelope(
        id, clock, origin, secure, false,
        SyncEnvelope.Fields("Remote name", "remote", content, listOf("prod", "database"), true, true, 10.0, 20.0), x,
    )

    private fun project(
        snippets: List<Snippet> = emptyList(),
        records: List<VaultRecord> = emptyList(),
        metadata: Map<UUID, SyncEnvelope> = emptyMap(),
        agreed: Map<UUID, SyncEnvelope> = emptyMap(),
        kid: String? = null,
        device: String = localDevice,
    ) = LibraryProjection.currentEnvelopes(snippets, records, device, metadata, agreed, kid)

    private fun pending(agreed: Map<UUID, SyncEnvelope>, current: Map<UUID, SyncEnvelope>) =
        SyncBase(envelopes = agreed).pendingChanges(current)

    // SyncLibraryProjectionTests

    @Test fun applyingAPlainEnvelopeProjectsTheExactEnvelopeAndNeedsNoSecondPush() {
        val remote = envelope(id(1), hlc(50_000, 7, remoteDevice), x = mapOf("future" to JsonValue.obj("kept" to JsonValue.of(true))))
        val projected = project(listOf(remote.plainSnippet!!), metadata = known(remote), agreed = known(remote))
        assertEquals(canonical(remote), canonical(projected.getValue(id(1))))
        assertEquals(emptyList(), pending(known(remote), projected))
    }

    @Test fun applyingASecureEnvelopePreservesTheVaultHMACAndNeedsNoSecondPush() {
        val keyedHash = "0123456789abcdef0123456789abcdef"
        val remote = envelope(
            id(1), hlc(60_000, 3, remoteDevice), secure = true, content = utf8("v1.nonce.ciphertext"),
            x = mapOf(hashKey to text(keyedHash), "future" to JsonValue.obj("kept" to JsonValue.of(true))),
        )
        val record = LibraryProjection.vaultRecord(remote)!!
        assertEquals(keyedHash, record.contentHash)
        assertNotEquals(remote.contentHash, record.contentHash, "the vault's hash is never the digest of ciphertext")

        val projected = project(records = listOf(record), metadata = known(remote), agreed = known(remote))
        assertEquals(canonical(remote), canonical(projected.getValue(id(1))))
        assertEquals(emptyList(), pending(known(remote), projected))
    }

    @Test fun aLegacySecureProjectionIsStampedWithItsVaultKIDOnce() {
        val kid = "k-shared-vault"
        val legacy = envelope(
            id(1), hlc(60_000, 3, remoteDevice), secure = true, content = utf8("v1.nonce.ciphertext"),
            x = mapOf(hashKey to text("keyed-hash")),
        )
        val record = LibraryProjection.vaultRecord(legacy)!!
        val first = project(records = listOf(record), metadata = known(legacy), agreed = known(legacy), kid = kid)
        val stamped = first.getValue(id(1))
        assertEquals(kid, stamped.x[kidKey]?.textOrNull)
        assertEquals(listOf(stamped), pending(known(legacy), first), "re-pushed once with its vault scope")

        val second = project(records = listOf(record), metadata = known(stamped), agreed = known(legacy), kid = kid)
        assertEquals(stamped, second[id(1)], "the backfill stabilises instead of minting a clock on each read")
    }

    @Test fun theLocalProjectionSidecarWinsWhenBackendMetadataIsOlderButFieldsMatch() {
        val backend = envelope(id(1), hlc(10_000, 0, remoteDevice))
        val mergedLocal = envelope(
            id(1), hlc(20_000, 0, localDevice), origin = localDevice, x = mapOf("future" to text("local winner")),
        )
        val projected = project(listOf(mergedLocal.plainSnippet!!), metadata = known(mergedLocal), agreed = known(backend))
        assertEquals(mergedLocal, projected[id(1)])
        assertEquals(listOf(mergedLocal), pending(known(backend), projected))
    }

    @Test fun aLocalEditIsStampedOnceAboveItsAncestorAndThenStaysStable() {
        val remote = envelope(id(1), hlc(90_000, 12, remoteDevice))
        // Undo and file restores can move updatedAt backwards.
        val edited = remote.plainSnippet!!.copy(name = "Locally edited", updatedAt = VaultTimestamp.DISTANT_PAST)
        val candidate = project(listOf(edited), metadata = known(remote), agreed = known(remote)).getValue(id(1))
        assertEquals(hlc(90_001, 0, localDevice), candidate.hlc)
        assertEquals(localDevice, candidate.origin)
        val second = project(listOf(edited), metadata = known(candidate), agreed = known(remote))
        assertEquals(candidate, second[id(1)], "reading twice before a push must not mint a second revision")
    }

    @Test fun aLegacySecureEnvelopeNeverOverwritesAKnownHMACWithItsWireDigest() {
        val sealed = "v1.nonce.same-ciphertext"
        val knownHash = "fedcba9876543210fedcba9876543210"
        val incoming = envelope(id(1), hlc(1, 0, remoteDevice), secure = true, content = utf8(sealed))
        val existing = VaultRecord(
            id(1), "old", "old", createdAt = 0.0, updatedAt = 0.0, hlc = Hlc.foreign(0.0), contentHash = knownHash, sealed = sealed,
        )
        assertEquals(knownHash, LibraryProjection.vaultRecord(incoming, existing)!!.contentHash)
        assertEquals("", LibraryProjection.vaultRecord(incoming, existing.copy(sealed = "v1.other"))!!.contentHash)
        assertEquals("", LibraryProjection.vaultRecord(incoming)!!.contentHash)
    }

    @Test fun invalidUTF8CannotBecomeAReplacementCharacterInTheVault() {
        val broken = envelope(id(1), hlc(1, 0, remoteDevice), secure = true, content = byteArrayOf(0xFF.toByte()))
        assertFailsWith<LibraryProjection.Failure.InvalidSecureBody> { LibraryProjection.vaultRecord(broken) }
    }

    @Test fun mergingCarriesTheVaultHMACFromTheSelectedBodyNotTheOverallClockWinner() {
        fun side(name: String, body: String, hash: String, kid: String, wall: Long, device: String) = SyncEnvelope(
            id(1), hlc(wall, 0, device), device, true, false,
            SyncEnvelope.Fields(name, "k", utf8(body), emptyList(), true, false, 1.0, wall.toDouble()),
            mapOf(hashKey to text(hash), kidKey to text(kid)),
        )
        val ancestor = side("before", "sealed-base", "hash-base", "k-local", 1, remoteDevice)
        val local = side("renamed", "sealed-base", "hash-base", "k-local", 30, localDevice)
        val remote = side("before", "sealed-remote", "hash-remote", "k-remote", 20, remoteDevice)
        val merged = EnvelopeMerge.merge(ancestor, local, remote).survivor!!
        assertEquals("sealed-remote", String(merged.fields!!.content))
        assertEquals("hash-remote", merged.x[hashKey]?.textOrNull)
        assertEquals("k-remote", merged.x[kidKey]?.textOrNull, "the scope follows the ciphertext, not the clock winner")
        assertEquals("renamed", merged.fields!!.name)
    }

    @Test fun oneSidedPromotionAndDemotionKeepTheirBodyRepresentation() {
        val plain = plainEnvelope(id(1), 1, localDevice, "plaintext")
        val promoted = shared.envelope(id(1), "plaintext", 2, localDevice)
        val promotion = EnvelopeMerge.merge(plain, plain, promoted).survivor!!
        assertTrue(promotion.secure)
        assertEquals(shared.kid, promotion.x[kidKey]?.textOrNull)
        assertEquals("plaintext", shared.reveal(LibraryProjection.vaultRecord(promotion)!!))

        val demoted = plainEnvelope(id(1), 3, localDevice, "plaintext")
        val demotion = EnvelopeMerge.merge(promoted, promoted, demoted).survivor!!
        assertFalse(demotion.secure)
        assertEquals("plaintext", demotion.plainSnippet!!.content)
        assertNull(demotion.x[hashKey])
        assertNull(demotion.x[kidKey])
    }

    @Test fun anEqualLegacySecureBodyAcceptsAKeyedHashBackfill() {
        val legacy = envelope(id(1), hlc(20, 0, localDevice), secure = true, content = utf8("v1.same.seal"), origin = localDevice)
        val withHash = envelope(
            id(1), hlc(10, 0, remoteDevice), secure = true, content = utf8("v1.same.seal"), x = mapOf(hashKey to text("keyed-hash")),
        )
        val merged = EnvelopeMerge.merge(legacy, legacy, withHash).survivor!!
        assertEquals(legacy.hlc, merged.hlc)
        assertEquals("keyed-hash", merged.x[hashKey]?.textOrNull)
    }

    // SyncSecureConflictVariantDurabilityTests

    private fun projectSource(record: VaultRecord, metadata: Map<UUID, SyncEnvelope> = emptyMap()): SyncEnvelope =
        project(records = listOf(record), metadata = metadata, kid = shared.kid, device = DEVICE_B).getValue(record.id)

    @Test fun vaultProjectionRoundTripKeepsExactDynamicVariantWithoutEitherSidecar() {
        val conflict = SecureConflict()
        val carried = Base64Std.decodeCanonical(conflict.sourceRecord.x.getValue(conflict.carrierKey).textOrNull!!)!!
        assertEquals(canonical(conflict.variantValue), String(carried), "the vault file owns the opaque loser")

        val renamed = conflict.sourceRecord.copy(name = "Locally renamed while the sidecar is missing", updatedAt = 10.0)
        val restored = projectSource(renamed)
        assertEquals(canonical(conflict.variantValue), canonical(restored.x.getValue(conflict.variant.extensionKey)))
        assertEquals(listOf(conflict.variant), ConflictCopies.secureContentConflictVariants(restored))
    }

    @Test fun vaultJSONRoundTripKeepsFingerprintSignificantNumberKinds() {
        val conflict = SecureConflict()
        val persisted = LibrarySnapshot(emptyList(), shared.document(listOf(conflict.sourceRecord))).reread().vault!!.records.single()
        assertEquals(conflict.sourceRecord.x, persisted.x)
        val restored = projectSource(persisted)
        assertEquals(canonical(conflict.variantValue), canonical(restored.x.getValue(conflict.variant.extensionKey)))
        assertEquals(listOf(conflict.variant), ConflictCopies.secureContentConflictVariants(restored))
    }

    private fun assertFailsClosed(envelope: SyncEnvelope) {
        assertTrue(ConflictCopies.hasUnresolvedContentConflict(envelope), "corrupt conflict data must never look resolved")
        assertFailsWith<MergeFailure.MalformedContentConflict> { ConflictCopies.validateContentConflictExtensions(envelope) }
    }

    @Test fun malformedOpaqueVaultCarrierCannotSilentlyEraseAnUnresolvedVariant() {
        val conflict = SecureConflict()
        val notJson = Base64Std.encode(utf8("{\"unterminated\":"))
        for (broken in listOf(text("not-valid-base64!!!"), text(notJson), JsonValue.of(7), JsonValue.Null)) {
            assertFailsClosed(projectSource(conflict.sourceRecord.copy(x = conflict.sourceRecord.x + (conflict.carrierKey to broken))))
        }
    }

    @Test fun malformedOpaqueVaultCarrierCannotHideBehindExactMetadata() {
        val conflict = SecureConflict()
        val broken = conflict.sourceRecord.copy(x = mapOf(conflict.carrierKey to text("not-valid-base64!!!")))
        val metadata = conflict.survivor.withExtension(conflict.variant.extensionKey, null)
        assertFailsClosed(projectSource(broken, known(metadata)))
    }

    @Test fun twoSpellingsOfOneCarrierMustAgree() {
        val conflict = SecureConflict()
        val agreeing = conflict.sourceRecord.x + (conflict.variant.extensionKey to conflict.variantValue)
        val restored = projectSource(conflict.sourceRecord.copy(x = agreeing))
        assertEquals(listOf(conflict.variant), ConflictCopies.secureContentConflictVariants(restored))
        for (x in listOf(agreeing, LinkedHashMap(agreeing.entries.reversed().associate { it.toPair() }))) {
            val clashing = LinkedHashMap(x)
            clashing[conflict.variant.extensionKey] = JsonValue.obj("version" to JsonValue.of(1))
            assertFailsClosed(projectSource(conflict.sourceRecord.copy(x = clashing)))
        }
    }

    @Test fun malformedKnownV1VariantFailsClosedAtVaultImport() {
        val conflict = SecureConflict()
        val damaged = LinkedHashMap(conflict.variantValue.objectOrNull!!)
        damaged["copyID"] = text("00000000-0000-4000-8000-0000000000ff")
        val wrong = conflict.survivor.withExtension(conflict.variant.extensionKey, JsonValue.Object(damaged))
        assertFailsWith<MergeFailure.MalformedContentConflict> { LibraryProjection.vaultRecord(wrong) }
    }

    @Test fun selfConsistentV1VariantWithUnapprovedSourceExtensionFailsBeforeVaultCarrier() {
        val conflict = SecureConflict()
        val members = LinkedHashMap(conflict.variantValue.objectOrNull!!)
        members["x"] = JsonValue.Object(members.getValue("x").objectOrNull!! + ("futureNested" to text("must remain wire-only")))
        members.remove("copyID")
        val fingerprint = SyncEnvelope.sha256Hex(CanonicalJson.encode(JsonValue.Object(members)))
        members["copyID"] = text(ConflictCopies.copyId(conflict.variant.sourceId, fingerprint).toString())
        val selfConsistent = conflict.survivor.withoutConflict(conflict)
            .withExtension(ConflictCopies.CONTENT_CONFLICT_V1_EXTENSION_PREFIX + fingerprint, JsonValue.Object(members))
        assertFailsWith<MergeFailure.MalformedContentConflict> { LibraryProjection.vaultRecord(selfConsistent) }
    }

    @Test fun structurallyWellFormedFutureVariantIsOpaquePreservedAndBlocksDeletion() {
        val conflict = SecureConflict()
        val futureKey = "contentConflict.v2." + "a".repeat(64)
        val futureValue = JsonValue.obj(
            "version" to JsonValue.of(2),
            "futurePayload" to JsonValue.obj("ciphertext" to text("opaque-future-value"), "generation" to JsonValue.of(7)),
        )
        val imported = LibraryProjection.vaultRecord(conflict.survivor.withExtension(futureKey, futureValue))!!
        val persisted = LibrarySnapshot(emptyList(), shared.document(listOf(imported))).reread().vault!!.records.single()
        val restored = projectSource(persisted)
        assertEquals(canonical(futureValue), canonical(restored.x.getValue(futureKey)))
        assertTrue(ConflictCopies.hasUnresolvedContentConflict(restored))
        assertEquals(emptyList(), pending(known(restored), emptyMap()), "an unknown variant blocks the deletion")
    }

    @Test fun applyingResolvedEnvelopeRemovesVaultCarrierInsteadOfResurrectingVariant() {
        val conflict = SecureConflict()
        val imported = conflict.sourceRecord.copy(x = conflict.sourceRecord.x + ("futureRecord" to JsonValue.of(3)))
        val resolved = conflict.survivor.withExtension(conflict.variant.extensionKey, null)
        val updated = LibraryProjection.vaultRecord(resolved, imported)!!
        assertNull(updated.x[conflict.carrierKey])
        assertEquals(JsonValue.of(3), updated.x["futureRecord"], "unrelated unknown members stay")
        // Also when the stale sidecar still carries the variant and the record changed since.
        val restored = projectSource(updated.copy(name = "changed"), known(conflict.survivor))
        assertFalse(ConflictCopies.hasUnresolvedContentConflict(restored))
    }

    @Test fun tombstoneCarryingAContentVariantIsMalformedInsteadOfHidingASecretBody() {
        val conflict = SecureConflict()
        val malformed = SyncEnvelope.tombstone(
            conflict.variant.sourceId, true, hlc(400, 0, DEVICE_B), DEVICE_B, mapOf(conflict.variant.extensionKey to conflict.variantValue),
        )
        assertFailsWith<MergeFailure.MalformedContentConflict> { LibraryProjection.vaultRecord(malformed) }
        assertNull(LibraryProjection.vaultRecord(conflict.survivor.withoutConflict(conflict).tombstoned(hlc(400), DEVICE_B)))
    }

    private fun SyncEnvelope.withoutConflict(conflict: SecureConflict) = withExtension(conflict.variant.extensionKey, null)

    @Test fun secureVariantFromARivalVaultScopeIsRejectedBeforeVaultProjection() {
        val conflict = SecureConflict()
        val rivalLoser = TestVault.RIVAL.envelope(SecureConflict.SOURCE_ID, "losing secret from device A", 200, DEVICE_A)
        val survivor = EnvelopeMerge.merge(conflict.ancestor, rivalLoser, conflict.winning).survivor!!
        assertEquals(shared.kid, survivor.x[kidKey]?.textOrNull)
        assertFailsWith<LibraryProjection.Failure.IncompatibleConflictVault> { LibraryProjection.vaultRecord(survivor) }
    }

    @Test fun malformedVariantRecoveredFromVaultXRemainsInvalidInsteadOfBeingSanitized() {
        val conflict = SecureConflict()
        val x = conflict.sourceRecord.x + ("contentConflict.future.corrupt" to JsonValue.obj("looksPlausible" to JsonValue.of(true)))
        val malformed = projectSource(conflict.sourceRecord.copy(x = x))
        assertFailsClosed(malformed)
        assertFailsWith<MergeFailure.MalformedContentConflict> { LibraryProjection.vaultRecord(malformed) }
    }

    @Test fun baseDoesNotTurnLocalAbsenceIntoATombstoneWhileVariantIsUnresolved() {
        assertEquals(emptyList(), pending(known(SecureConflict().survivor), emptyMap()))
    }

    // Knowledge

    @Test fun disjointExtensionsOfSidecarAndBaseAreUnitedAndTheBaseWinsASharedKey() {
        val sidecar = envelope(id(1), hlc(10), x = mapOf("a" to JsonValue.of(1), "both" to text("sidecar")))
        val agreed = envelope(id(1), hlc(10), x = mapOf("b" to JsonValue.of(2), "both" to text("base")))
        val expected = mapOf("a" to JsonValue.of(1), "b" to JsonValue.of(2), "both" to text("base"))
        val snippet = sidecar.plainSnippet!!
        assertEquals(expected, project(listOf(snippet), metadata = known(sidecar), agreed = known(agreed)).getValue(id(1)).x)
        val edited = project(listOf(snippet.copy(content = "edited")), metadata = known(sidecar), agreed = known(agreed))
        assertEquals(expected, edited.getValue(id(1)).x)
    }

    @Test fun aDisagreementAboutAConflictMemberFailsClosed() {
        val provenance = ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY
        val sidecar = envelope(id(1), hlc(10), x = mapOf(provenance to ConflictCopies.conflictCopyProvenance(id(2), "a".repeat(64))))
        val agreed = envelope(id(1), hlc(10), x = mapOf(provenance to ConflictCopies.conflictCopyProvenance(id(3), "a".repeat(64))))
        assertFailsClosed(project(listOf(sidecar.plainSnippet!!), metadata = known(sidecar), agreed = known(agreed)).getValue(id(1)))
    }

    @Test fun aDemotedRecordKeepsWhatIsKnownButNotTheVaultMembers() {
        val conflict = SecureConflict()
        val plain = Snippet(SecureConflict.SOURCE_ID, "n", "k", "now readable", createdAt = 1.0, updatedAt = 2.0)
        val demoted = project(listOf(plain), metadata = known(conflict.survivor), kid = shared.kid).getValue(plain.id)
        assertFalse(demoted.secure)
        assertEquals(setOf("futureNested", conflict.variant.extensionKey), demoted.x.keys, "the losing version survives the demotion")
        assertTrue(demoted.hlc > conflict.survivor.hlc)
    }

    @Test fun anIdInBothFilesIsProjectedFromTheVault() {
        val snippet = Snippet(id(1), "plain", "", "body", createdAt = 1.0, updatedAt = 2.0)
        val projected = project(listOf(snippet), listOf(shared.record(id(1), "secret")), kid = shared.kid)
        assertTrue(projected.getValue(id(1)).secure)
    }

    // Clocks

    @Test fun clocksSaturateAndTheVaultStoresOwnClockIsKeptOnlyAboveTheAncestor() {
        val top = Hlc.of(Hlc.MAX_WALL_MS, 5, remoteDevice)
        val snippet = envelope(id(1), top).plainSnippet!!.copy(content = "edited")
        fun next(ancestor: Hlc) = project(listOf(snippet), metadata = known(envelope(id(1), ancestor))).getValue(id(1)).hlc
        assertEquals(Hlc.of(Hlc.MAX_WALL_MS, 6, localDevice), next(top))
        assertEquals(Hlc.of(Hlc.MAX_WALL_MS, 65_535, localDevice), next(Hlc.of(Hlc.MAX_WALL_MS, 65_535, remoteDevice)))

        val own = hlc(5_000, 2, localDevice)
        val record = shared.record(id(1), "secret", hlc = own, updatedAt = -978_307_100.0)
        fun secure(metadata: Map<UUID, SyncEnvelope>) =
            project(records = listOf(record), metadata = metadata, kid = shared.kid).getValue(id(1)).hlc
        assertEquals(own, secure(emptyMap()))
        assertEquals(own, secure(known(shared.envelope(id(1), "old", 4_999, remoteDevice))))
        assertEquals(hlc(100_000, 0, localDevice), secure(known(shared.envelope(id(1), "old", 5_001, remoteDevice))))
    }

    /** Not in Swift, whose own envelope with such a name fails its hash on every device, its author included. */
    @Test fun textTheEnvelopeRepairsDoesNotLookEditedOnEveryRead() {
        val snippet = Snippet(
            id(1), "﻿name", "﻿\\key word", "body \uD800", listOf("﻿tag", "x"), createdAt = 1.0, updatedAt = 2.0,
        )
        val first = project(listOf(snippet))
        val second = project(listOf(snippet), metadata = first)
        assertEquals(canonical(first.getValue(id(1))), canonical(second.getValue(id(1))))
        val record = shared.record(id(2), "secret", name = "﻿name", keyword = "﻿kw", tags = listOf("﻿tag"))
        val secureFirst = project(records = listOf(record), kid = shared.kid)
        val secureSecond = project(records = listOf(record), metadata = secureFirst, kid = shared.kid, device = remoteDevice)
        assertEquals(canonical(secureFirst.getValue(id(2))), canonical(secureSecond.getValue(id(2))))
    }

    // Echoes

    @Test fun onlyAnExactEchoWithTheSameClockMatchesThePrimaryRecord() {
        val remote = shared.envelope(id(1), "secret", 100, DEVICE_A)
        val record = LibraryProjection.vaultRecord(remote)!!
        assertTrue(LibraryProjection.matchesExactSecurePrimary(remote, record, shared.kid))
        assertFalse(LibraryProjection.matchesExactSecurePrimary(remote.copy(hlc = hlc(101)), record, shared.kid))
        assertFalse(LibraryProjection.matchesExactSecurePrimary(remote, record.copy(sealed = "v1.x.y"), shared.kid))
        assertFalse(LibraryProjection.matchesExactSecurePrimary(remote, record, "another"))
        assertFalse(LibraryProjection.matchesExactLegacyUnstampedSecurePrimary(remote, record, shared.kid))
        val unstamped = remote.withExtension(kidKey, null)
        assertFalse(LibraryProjection.matchesExactSecurePrimary(unstamped, record, shared.kid))
        assertTrue(LibraryProjection.matchesExactLegacyUnstampedSecurePrimary(unstamped, record, shared.kid))
    }

    @Test fun carriedBytesAreTheCanonicalBytesOfTheMember() {
        val conflict = SecureConflict()
        val bytes = Base64Std.decodeCanonical(conflict.sourceRecord.x.getValue(conflict.carrierKey).textOrNull!!)!!
        assertEquals(conflict.variantValue, CanonicalJson.parse(bytes))
        assertNotNull(VaultFile.encode(shared.document(listOf(conflict.sourceRecord))))
    }
}
