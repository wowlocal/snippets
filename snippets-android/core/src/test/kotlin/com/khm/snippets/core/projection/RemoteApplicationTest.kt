package com.khm.snippets.core.projection

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures.canonical
import com.khm.snippets.core.merge.MergeFixtures.hlc
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.merge.MergeFixtures.text
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySyncFailure.Problem
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Filing merged records: the projection-layer cases of
 * `SyncSecureConflictBridgeIntegrationTests.swift` and
 * `SyncSecureConflictDependencyIntegrationTests.swift`, over values instead of files.
 */
class RemoteApplicationTest {

    private val shared = TestVault.SHARED
    private val rival = TestVault.RIVAL
    private val kidKey = SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY
    private val conflict = SecureConflict()
    private val copyId = conflict.variant.copyId
    private val sourceId = SecureConflict.SOURCE_ID

    /** A plain survivor that carries the losing secure version. */
    private val plainWinner = plainEnvelope(sourceId, 300, DEVICE_B, "winning plain edit")
    private val plainSurvivor = EnvelopeMerge.merge(conflict.ancestor, conflict.losing, plainWinner).survivor!!

    private fun library(records: List<VaultRecord>? = emptyList(), vararg snippets: Snippet) =
        LibrarySnapshot(snippets.toList(), records?.let(shared::document))

    private val holdingSource = library(listOf(LibraryProjection.vaultRecord(conflict.losing)!!))

    private fun ids(envelopes: List<SyncEnvelope>) = envelopes.map { it.id }

    /** One engine round between the merge and the base: prepare, evidence, apply. */
    private fun apply(
        library: LibrarySnapshot,
        vararg envelopes: SyncEnvelope,
        key: VaultKey = shared.open,
        held: Map<UUID, SyncEnvelope> = emptyMap(),
        evidence: List<SyncEnvelope>? = null,
    ): RemoteApplication.Applied {
        val applicable = RemoteApplication.prepare(envelopes.toList(), library, key).applicable
        return RemoteApplication.apply(
            applicable, library, key, expected(library, applicable), held,
            evidence ?: RemoteApplication.prepareEvidence(applicable, library, key),
        )
    }

    private fun expected(library: LibrarySnapshot, envelopes: List<SyncEnvelope>): Map<UUID, PrimaryState> =
        envelopes.flatMap { envelope ->
            listOf(envelope.id) + ConflictCopies.secureContentConflictVariants(envelope).map { it.copyId }
        }.associateWith(library::primaryState)

    private fun assertRefused(problem: Problem, block: () -> Unit) {
        assertEquals(problem, assertFailsWith<LibrarySyncFailure> { block() }.problem)
    }

    private fun copyRecord(applied: RemoteApplication.Applied) = applied.library.vault!!.record(copyId)

    /** The copy as the device that installed it would send it. */
    private fun evidence(): SyncEnvelope =
        RemoteApplication.prepareEvidence(listOf(conflict.survivor), holdingSource, shared.open).single()

    /** A later edit of the copy: another body, same provenance. */
    private fun editedCopy(revision: Long = 900): SyncEnvelope =
        shared.envelope(copyId, "edited copy", revision, DEVICE_B, x = mapOf(provenance(evidence())))

    private fun provenance(envelope: SyncEnvelope) =
        ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to envelope.x.getValue(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY)

    // Ordinary filing

    @Test fun recordsAreReplacedInPlaceInsertedAtTheTopAndRemoved() {
        val first = plainEnvelope(id(1), 1, DEVICE_A, "one").plainSnippet!!
        val second = plainEnvelope(id(2), 1, DEVICE_A, "two").plainSnippet!!
        val before = library(listOf(shared.record(id(3), "three")), first, second)
        val applied = apply(
            before,
            plainEnvelope(id(2), 5, DEVICE_B, "two changed"), plainEnvelope(id(4), 5, DEVICE_B, "four"),
            plainEnvelope(id(5), 5, DEVICE_B, "five"), plainEnvelope(id(1), 5, DEVICE_B, "").tombstoned(hlc(9), DEVICE_B),
            shared.envelope(id(6), "six", 5, DEVICE_B), shared.envelope(id(3), "three changed", 5, DEVICE_B),
            key = VaultKey.Locked,
        )
        assertEquals(listOf(id(5), id(4), id(2)), applied.library.snippets.map { it.id })
        assertEquals("two changed", applied.library.snippets.last().content)
        assertEquals(listOf(id(3), id(6)), applied.library.vault!!.records.map { it.id })
        assertEquals("three changed", shared.reveal(applied.library.vault!!.record(id(3))!!))
        assertEquals(listOf(2, 4, 5, 1, 6, 3).map(::id), applied.changedIds)
        assertEquals(6, applied.appliedEnvelopes.size)
        assertNull(applied.writeLibraryFirstFor)
    }

    @Test fun aRecordPromotedOrDemotedElsewhereMovesToTheOtherFile() {
        val plain = plainEnvelope(id(1), 1, DEVICE_A, "was plain").plainSnippet!!
        val before = library(listOf(shared.record(id(2), "was secure")), plain)
        val applied = apply(
            before, shared.envelope(id(1), "was plain", 5, DEVICE_B), plainEnvelope(id(2), 5, DEVICE_B, "was secure"),
            key = VaultKey.Locked,
        )
        assertEquals(listOf(id(2)), applied.library.snippets.map { it.id })
        assertEquals(listOf(id(1)), applied.library.vault!!.records.map { it.id })
        assertEquals("was plain", shared.reveal(applied.library.vault!!.records.single()))
    }

    @Test fun aDeletionOfAnUnknownIdIsAppliedWithoutAChange() {
        val before = library()
        val tombstone = shared.envelope(id(1), "x", 1, DEVICE_A).tombstoned(hlc(5), DEVICE_A)
        val applied = apply(before, tombstone, tombstone.copy(id = id(2)).withExtension(kidKey, null))
        assertSame(before, applied.library)
        assertEquals(emptyList(), applied.changedIds)
        assertEquals(2, applied.appliedEnvelopes.size)
    }

    // Vault scope

    @Test fun aSecureRecordWaitsForAVaultWithoutStoppingTheOthers() {
        val applied = apply(
            library(records = null), shared.envelope(id(1), "secret", 1, DEVICE_A), plainEnvelope(id(2), 1, DEVICE_A, "plain"),
        )
        assertEquals(listOf(id(2)), applied.library.liveIds.toList())
        val prepared = RemoteApplication.prepare(listOf(shared.envelope(id(1), "secret", 1, DEVICE_A)), library(null), VaultKey.Locked)
        assertEquals(listOf(id(1)), prepared.deferredIds)
    }

    @Test fun aRecordOfAnotherVaultIsIncompatibleAndTouchesNothing() {
        val own = shared.record(id(1), "mine")
        val foreign = rival.envelope(id(1), "theirs", 900, DEVICE_B)
        val prepared = RemoteApplication.prepare(
            listOf(foreign, foreign.copy(id = id(2)).tombstoned(hlc(950), DEVICE_B), plainEnvelope(id(3), 1, DEVICE_B, "p")),
            library(listOf(own)), shared.open,
        )
        assertEquals(listOf(id(1), id(2)), prepared.incompatibleVaultIds)
        assertEquals(listOf(id(3)), ids(prepared.applicable))
    }

    @Test fun secureTombstoneWithoutVaultKIDCannotDeleteAnOccupant() {
        val unstamped = SyncEnvelope.tombstone(id(1), true, hlc(900), DEVICE_B)
        val plain = plainEnvelope(id(1), 1, DEVICE_A, "plain").plainSnippet!!
        for (occupied in listOf(library(listOf(shared.record(id(1), "secret"))), library(emptyList(), plain), library(null, plain))) {
            assertEquals(listOf(id(1)), RemoteApplication.prepare(listOf(unstamped), occupied, shared.open).incompatibleVaultIds)
        }
        assertEquals(listOf(id(1)), ids(RemoteApplication.prepare(listOf(unstamped), library(), shared.open).applicable))
        val stamped = unstamped.withExtension(kidKey, text(shared.kid))
        assertEquals(listOf(id(1)), RemoteApplication.prepare(listOf(stamped), library(null, plain), shared.open).deferredIds)
        assertTrue(apply(library(emptyList(), plain), stamped).library.snippets.isEmpty())
    }

    // Records from before the vault stamp

    @Test fun legacyUnstampedExactSecureEchoIsSafeLockedButChangedGenerationRequiresAuthentication() {
        val stamped = shared.envelope(id(1), "secret", 100, DEVICE_A)
        val legacy = stamped.withExtension(kidKey, null)
        val before = library(listOf(LibraryProjection.vaultRecord(stamped)!!))
        val echo = apply(before, legacy, key = VaultKey.Locked)
        assertSame(before, echo.library)
        assertEquals(listOf(stamped), echo.appliedEnvelopes, "only the sidecar learns the stamp")

        val newer = shared.envelope(id(1), "changed", 200, DEVICE_A, stamp = null)
        assertEquals(listOf(id(1)), RemoteApplication.prepare(listOf(newer), before, VaultKey.Locked).deferredIds)
        val applied = apply(before, newer)
        assertEquals("changed", shared.reveal(applied.library.vault!!.record(id(1))!!))
        assertEquals(shared.kid, applied.appliedEnvelopes.single().x[kidKey]?.textOrNull)

        // Sealed by somebody else, which only opening it can show.
        assertRefused(Problem.SECURE_BODY_REFUSED) { apply(before, rival.envelope(id(1), "x", 200, DEVICE_B, stamp = null)) }
        assertRefused(Problem.SECURE_BODY_REFUSED) { apply(library(), rival.envelope(id(1), "x", 200, DEVICE_B, stamp = null)) }
    }

    @Test fun anUnusableKeyStopsOnlyABatchThatNeedsIt() {
        val stamped = shared.envelope(id(1), "secret", 100, DEVICE_A)
        assertEquals(1, apply(library(), stamped, key = VaultKey.Unusable).changedIds.size)
        assertRefused(Problem.VAULT_KEY_UNUSABLE) { apply(library(), stamped.withExtension(kidKey, null), key = VaultKey.Unusable) }
    }

    // Conflict variants

    @Test fun unknownContentConflictV2IsDeferredWithoutApplyingItsPlainSurvivor() {
        val future = plainWinner.withExtension("contentConflict.v2." + "b".repeat(64), JsonValue.obj("version" to JsonValue.of(2)))
        val prepared = RemoteApplication.prepare(listOf(future), holdingSource, shared.open)
        assertEquals(listOf(sourceId), prepared.deferredIds)
        assertEquals(emptyList(), prepared.applicable)
    }

    @Test fun lockedVaultDefersKnownVariantWithoutMutation() {
        for (survivor in listOf(conflict.survivor, plainSurvivor)) {
            for (key in listOf(VaultKey.Locked, rival.open)) {
                assertEquals(listOf(sourceId), RemoteApplication.prepare(listOf(survivor), holdingSource, key).deferredIds)
                assertEquals(emptyList(), RemoteApplication.prepareEvidence(listOf(survivor), holdingSource, key))
            }
        }
    }

    @Test fun vaultExpiryBetweenEvidenceAndApplyDefersEntireBatch() {
        val batch = listOf(conflict.survivor, plainEnvelope(id(1), 1, DEVICE_B, "unrelated"))
        val prepared = RemoteApplication.prepareEvidence(batch, holdingSource, shared.open)
        val applied = RemoteApplication.apply(
            batch, holdingSource, VaultKey.Locked, expected(holdingSource, batch), emptyMap(), prepared,
        )
        assertSame(holdingSource, applied.library)
        assertEquals(setOf(sourceId, id(1)), applied.deferredIds.toSet())
        assertEquals(emptyList(), applied.conflictCopyEvidence)
    }

    @Test fun survivorAndLosingCopyAreInstalledTogether() {
        for (survivor in listOf(conflict.survivor, plainSurvivor)) {
            val applied = apply(holdingSource, survivor)
            assertEquals("losing secret from device A", shared.reveal(copyRecord(applied)!!))
            assertEquals(survivor.secure, applied.library.vault!!.record(sourceId) != null)
            assertEquals(!survivor.secure, applied.library.snippets.any { it.id == sourceId })
            val evidence = applied.conflictCopyEvidence.single()
            assertEquals(mapOf(copyId to evidence.envelopeHash()), applied.library.vault!!.localConflictInstallReceipts)
            assertEquals(listOf(sourceId), applied.changedIds)
            assertNull(applied.writeLibraryFirstFor)

            // Redelivery: the edited copy stays.
            val edited = applied.library.copy(
                vault = applied.library.vault!!.let { vault ->
                    vault.copy(records = vault.records.map { if (it.id == copyId) it.copy(name = "renamed") else it })
                },
            )
            val again = apply(edited, survivor)
            assertEquals("renamed", copyRecord(again)!!.name)
            assertEquals(evidence.fields!!.name, again.conflictCopyEvidence.single().fields!!.name)
        }
    }

    @Test fun rivalVaultVariantIsIncompatible() {
        val rivalLoser = rival.envelope(sourceId, "losing", 200, DEVICE_A)
        for (winner in listOf(conflict.winning, plainWinner)) {
            val survivor = EnvelopeMerge.merge(conflict.ancestor, rivalLoser, winner).survivor!!
            assertEquals(listOf(sourceId), RemoteApplication.prepare(listOf(survivor), holdingSource, shared.open).incompatibleVaultIds)
            assertEquals(listOf(sourceId), RemoteApplication.prepare(listOf(survivor), library(null), VaultKey.Locked).deferredIds)
        }
    }

    @Test fun unrelatedCopyIDCollisionRejectsWhateverTheVaultCanDo() {
        val unrelated = listOf(
            plainEnvelope(copyId, 800, DEVICE_B, "must never land"),
            shared.envelope(copyId, "unrelated", 800, DEVICE_B),
            rival.envelope(copyId, "same provenance, other vault", 800, DEVICE_B, x = mapOf(provenance(evidence()))),
        )
        for (occupant in unrelated) {
            for (batch in listOf(listOf(conflict.survivor, occupant), listOf(occupant, conflict.survivor))) {
                for ((library, key) in listOf(holdingSource to shared.open, holdingSource to VaultKey.Locked, library(null) to VaultKey.Locked)) {
                    assertRefused(Problem.CONFLICT_COPY_COLLISION) { RemoteApplication.prepare(batch, library, key) }
                }
            }
        }
        // Already here, rather than in the batch.
        val occupied = library(holdingSource.vault!!.records, plainEnvelope(copyId, 1, DEVICE_A, "local").plainSnippet!!)
        assertRefused(Problem.CONFLICT_COPY_COLLISION) { apply(occupied, conflict.survivor) }
    }

    @Test fun matchingIncomingCopyIsAcceptedInEitherArrivalOrder() {
        for (copy in listOf(evidence(), editedCopy())) {
            for (batch in listOf(arrayOf(conflict.survivor, copy), arrayOf(copy, conflict.survivor))) {
                val applied = apply(holdingSource, *batch)
                assertEquals(String(copy.fields!!.content), copyRecord(applied)!!.sealed, "the fetched version is the later one")
                assertEquals(setOf(sourceId, copyId), applied.changedIds.toSet())
            }
        }
    }

    @Test fun corruptMatchingProvenanceCopyFailsBeforeAnyWrite() {
        val corrupt = editedCopy().let { it.withExtension(SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY, text("0".repeat(32))) }
        assertRefused(Problem.SECURE_BODY_REFUSED) { apply(holdingSource, conflict.survivor, corrupt) }
        assertRefused(Problem.SECURE_BODY_REFUSED) { apply(holdingSource, corrupt) }
        val unstamped = editedCopy().withExtension(kidKey, null)
        assertRefused(Problem.SECURE_BODY_REFUSED) { apply(holdingSource, unstamped) }
    }

    @Test fun aPlainOrDeletedCopyTravelsWithItsSource() {
        val demoted = plainEnvelope(copyId, 900, DEVICE_B, "demoted copy", x = mapOf(provenance(evidence())))
        val deleted = evidence().tombstoned(hlc(900), DEVICE_B)
        for (copy in listOf(demoted, deleted)) {
            for ((library, key) in listOf(holdingSource to VaultKey.Locked, library(null) to VaultKey.Locked)) {
                val prepared = RemoteApplication.prepare(listOf(conflict.survivor, copy), library, key)
                assertEquals(setOf(sourceId, copyId), prepared.deferredIds.toSet())
                assertEquals(emptyList(), prepared.applicable)
            }
            val applied = apply(holdingSource, conflict.survivor, copy)
            assertNull(copyRecord(applied))
            assertEquals(!copy.deleted, applied.library.snippets.any { it.id == copyId })
            assertEquals(if (copy.deleted) null else copyId, applied.writeLibraryFirstFor)
            assertEquals(setOf(copyId), applied.library.vault!!.localConflictInstallReceipts!!.keys, "the first version is owed to the backend")
        }
        // Without the read set nobody compared what a public marker is about to replace.
        assertRefused(Problem.REMOTE_CONFLICT_MALFORMED) {
            RemoteApplication.apply(
                listOf(conflict.survivor, demoted), holdingSource, shared.open, emptyMap(),
                preparedEvidence = listOf(evidence()),
            )
        }
        // Its source belongs to another vault: the copy is not filed on its own.
        val rivalSurvivor = EnvelopeMerge.merge(
            conflict.ancestor, rival.envelope(sourceId, "losing", 200, DEVICE_A), conflict.winning,
        ).survivor!!
        val rivalVariant = ConflictCopies.secureContentConflictVariants(rivalSurvivor).single()
        val rivalCopy = plainEnvelope(
            rivalVariant.copyId, 900, DEVICE_B, "demoted",
            x = mapOf(
                ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to
                    ConflictCopies.conflictCopyProvenance(sourceId, rivalVariant.fingerprint),
            ),
        )
        val prepared = RemoteApplication.prepare(listOf(rivalCopy, rivalSurvivor), holdingSource, shared.open)
        assertEquals(emptyList(), prepared.applicable)
        assertEquals(listOf(rivalCopy.id), prepared.deferredIds)
    }

    @Test fun lockedVaultDefersAStandaloneCopyButAcceptsItsExactEcho() {
        val copy = evidence()
        assertEquals(listOf(copyId), RemoteApplication.prepare(listOf(copy), holdingSource, VaultKey.Locked).deferredIds)
        val installed = apply(holdingSource, copy).library
        assertEquals(listOf(copyId), apply(installed, copy, key = VaultKey.Locked).changedIds)
        assertEquals(installed, apply(installed, copy, key = VaultKey.Locked).library)
        assertEquals(listOf(copyId), RemoteApplication.prepare(listOf(copy.copy(hlc = hlc(999))), installed, VaultKey.Locked).deferredIds)
    }

    @Test fun malformedOrRepeatedRecordsStopTheBatch() {
        val plain = plainEnvelope(id(1), 1, DEVICE_A, "p")
        assertRefused(Problem.REMOTE_CONFLICT_MALFORMED) { apply(library(), plain, plain) }
        assertRefused(Problem.REMOTE_CONFLICT_MALFORMED) { apply(library(), plain.withExtension("contentConflict.odd", JsonValue.Null)) }
        val misplaced = plain.withExtension(
            ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY, ConflictCopies.conflictCopyProvenance(id(2), "a".repeat(64)),
        )
        assertRefused(Problem.REMOTE_CONFLICT_MALFORMED) { apply(library(), misplaced) }
    }

    // Evidence and held intents

    @Test fun evidenceMustBeExactlyTheCopiesOfThisBatch() {
        val good = evidence()
        for (bad in listOf(emptyList(), listOf(good, good), listOf(editedCopy()), listOf(good.withExtension("x", JsonValue.of(1))))) {
            assertRefused(Problem.CONFLICT_EVIDENCE_REFUSED) { apply(holdingSource, conflict.survivor, evidence = bad) }
        }
        assertRefused(Problem.CONFLICT_EVIDENCE_REFUSED) {
            apply(holdingSource, plainEnvelope(id(1), 1, DEVICE_A, "p"), evidence = listOf(good))
        }
    }

    @Test fun heldIntentsReplaceTheFirstVersionInTheSameStep() {
        val edited = editedCopy()
        val demoted = plainEnvelope(copyId, 900, DEVICE_A, "demoted copy", x = mapOf(provenance(evidence())))
        val deleted = evidence().tombstoned(hlc(900), DEVICE_A)
        fun held(intent: SyncEnvelope, library: LibrarySnapshot = holdingSource) =
            apply(library, conflict.survivor, held = mapOf(copyId to intent))

        assertEquals("edited copy", shared.reveal(copyRecord(held(edited))!!))
        assertTrue(held(deleted).let { copyRecord(it) == null && copyId !in it.library.liveIds })
        val plain = library(holdingSource.vault!!.records, demoted.plainSnippet!!)
        val afterDemotion = held(demoted, plain)
        assertNull(copyRecord(afterDemotion))
        assertEquals("demoted copy", afterDemotion.library.snippets.single { it.id == copyId }.content)
        assertEquals(copyId, afterDemotion.writeLibraryFirstFor)

        val unrelated = plainEnvelope(copyId, 900, DEVICE_A, "unrelated")
        assertRefused(Problem.CONFLICT_EVIDENCE_REFUSED) { held(unrelated) }
        assertRefused(Problem.CONFLICT_EVIDENCE_REFUSED) { held(deleted.withExtension(kidKey, null)) }
        assertRefused(Problem.CONFLICT_EVIDENCE_REFUSED) { held(rival.envelope(copyId, "x", 900, DEVICE_A, x = mapOf(provenance(evidence())))) }
    }

    @Test fun anInboundMergeDoesNotOverwriteAnEditCommittedAfterPrepare() {
        val incoming = plainEnvelope(id(1), 50, DEVICE_B, "remote")
        val before = library(emptyList(), plainEnvelope(id(1), 1, DEVICE_A, "old").plainSnippet!!)
        val edited = library(emptyList(), plainEnvelope(id(1), 1, DEVICE_A, "just typed").plainSnippet!!)
        val applied = RemoteApplication.apply(listOf(incoming), edited, shared.open, expected(before, listOf(incoming)))
        assertSame(edited, applied.library)
        assertEquals(listOf(id(1)), applied.retryIds)
        assertEquals(emptyList(), applied.appliedEnvelopes)

        // The copy id is part of the read set.
        val raced = library(holdingSource.vault!!.records + LibraryProjection.vaultRecord(editedCopy())!!)
        val race = RemoteApplication.apply(
            listOf(conflict.survivor), raced, shared.open, expected(holdingSource, listOf(conflict.survivor)),
            preparedEvidence = listOf(evidence()),
        )
        assertEquals(listOf(sourceId), race.retryIds)
    }

    // Prerequisites and resolution

    @Test fun prerequisitesInstallTheCopyAndLeaveTheSourceAlone() {
        val prepared = listOf(evidence())
        fun run(key: VaultKey, held: Map<UUID, SyncEnvelope> = emptyMap(), expected: Map<UUID, PrimaryState> = emptyMap()) =
            RemoteApplication.materializePrerequisites(listOf(conflict.survivor), holdingSource, key, expected, held, prepared)
        val applied = run(shared.open)
        assertEquals(listOf(copyId), applied.changedIds)
        assertEquals(holdingSource.vault!!.record(sourceId), applied.library.vault!!.record(sourceId))
        assertEquals(listOf(sourceId), run(VaultKey.Locked).deferredIds)
        assertEquals(listOf(sourceId), run(shared.open, expected = mapOf(copyId to PrimaryState.Plain(plainWinner.plainSnippet!!))).retryIds)
        val deleted = run(shared.open, held = mapOf(copyId to evidence().tombstoned(hlc(900), DEVICE_A)))
        assertNull(copyRecord(deleted))
        assertNotNull(deleted.library.vault!!.localConflictInstallReceipts!![copyId])
    }

    @Test fun resolvingRemovesOnlyTheExpectedMembersFromTheLatestRecord() {
        for (survivor in listOf(conflict.survivor, plainSurvivor)) {
            val applied = apply(holdingSource, survivor)
            var library = applied.library.reread()
            library = library.copy(
                snippets = library.snippets.map { if (it.id == sourceId) it.copy(name = "edited since", updatedAt = 5e8) else it },
                vault = library.vault!!.let { vault ->
                    vault.copy(records = vault.records.map { if (it.id == sourceId) it.copy(name = "edited since", updatedAt = 5e8) else it })
                },
            )
            val sidecar = ProjectionSidecar.EMPTY.afterApplying(applied.appliedEnvelopes)
            fun resolve(value: JsonValue) = RemoteApplication.resolveCarriers(
                listOf(RemoteApplication.CarrierResolution(sourceId, mapOf(conflict.variant.extensionKey to value))),
                library, sidecar, DEVICE_B,
            )
            val ignored = resolve(JsonValue.obj("version" to JsonValue.of(1)))
            assertSame(library, ignored.library)
            assertEquals(emptyList(), ignored.resolved)

            val resolved = resolve(conflict.variantValue)
            val source = resolved.resolved.single()
            assertEquals("edited since", source.fields!!.name)
            val projected = LibraryProjection.currentEnvelopes(
                resolved.library.snippets, resolved.library.vault!!.records, DEVICE_B, resolved.sidecar.envelopes, vaultKid = shared.kid,
            )
            assertEquals(canonical(source), canonical(projected.getValue(sourceId)))
            assertTrue(!ConflictCopies.hasUnresolvedContentConflict(projected.getValue(sourceId)))
            assertNotNull(resolved.library.vault!!.record(copyId))
        }
    }

    // The projection of a whole library

    private fun project(library: LibrarySnapshot, sidecar: ProjectionSidecar? = null, agreed: Map<UUID, SyncEnvelope> = emptyMap(), loaded: Boolean = library.vault != null) =
        ProjectedLibrary.project(library, loaded, sidecar, agreed, DEVICE_A)

    @Test fun aMissingVaultIsNeverProjectedAsDeletions() {
        val synced = known(shared.envelope(id(1), "secret", 1, DEVICE_A))
        assertRefused(Problem.VAULT_MISSING) { project(library(null), agreed = synced) }
        assertRefused(Problem.VAULT_MISSING) { project(library(null), sidecar = ProjectionSidecar(synced)) }
        assertRefused(Problem.VAULT_MISSING) { project(library(null), loaded = true) }
        val deleted = known(synced.getValue(id(1)).tombstoned(hlc(5), DEVICE_A))
        assertTrue(project(library(null), agreed = deleted).envelopes.isEmpty())
    }

    @Test fun malformedLocalConflictStateStopsBeforeItIsOffered() {
        val rivalLoser = rival.envelope(sourceId, "losing", 200, DEVICE_A)
        val rivalSurvivor = EnvelopeMerge.merge(conflict.ancestor, rivalLoser, plainWinner).survivor!!
        val plain = library(emptyList(), rivalSurvivor.plainSnippet!!)
        assertRefused(Problem.LOCAL_CONFLICT_MALFORMED) { project(plain, ProjectionSidecar(known(rivalSurvivor))) }
        val corrupt = conflict.sourceRecord.copy(x = mapOf(conflict.carrierKey to text("???")))
        assertRefused(Problem.LOCAL_CONFLICT_MALFORMED) { project(library(listOf(corrupt))) }
        val badProvenance = conflict.sourceRecord.copy(x = mapOf(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to JsonValue.of(1)))
        assertRefused(Problem.LOCAL_CONFLICT_MALFORMED) { project(library(listOf(badProvenance))) }
        val receipts = shared.document().copy(x = mapOf(VaultDocument.LOCAL_CONFLICT_INSTALL_RECEIPTS_KEY to JsonValue.of(1)))
        assertRefused(Problem.CONFLICT_RECEIPTS_MALFORMED) { project(LibrarySnapshot(emptyList(), receipts)) }
    }

    @Test fun projectingTwiceChangesNothing() {
        val library = library(listOf(shared.record(id(1), "secret")), plainEnvelope(id(2), 1, DEVICE_A, "p").plainSnippet!!).reread()
        val first = project(library)
        val second = project(library, first.sidecar)
        assertEquals(first.sidecar, second.sidecar)
        assertEquals(first.envelopes, second.envelopes)
        assertEquals(library.primaryState(id(1)), first.primaryState(id(1)))
        assertEquals(library.primaryState(id(2)), first.primaryState(id(2)))
        assertEquals(PrimaryState.Absent, first.primaryState(id(3)))
        val duplicate = library(listOf(shared.record(id(2), "x")), library.snippets.single())
        assertEquals(duplicate.primaryState(id(2)), project(duplicate).primaryState(id(2)))
        assertTrue(duplicate.primaryState(id(2)) is PrimaryState.Duplicate)
    }

    // Moves made here

    @Test fun promotionKeepsTheRecordsExtensionsAndWritesNoPlaintextToTheSidecar() {
        val body = "body that becomes secret"
        val known = plainEnvelope(id(1), 100, DEVICE_B, body, x = mapOf("future" to JsonValue.of(1)))
        val snippets = listOf(known.plainSnippet!!)
        val source = SecureMoves.source(id(1), snippets, emptyList(), shared.kid, DEVICE_A, known(known), emptyMap())
        assertEquals(known, source)
        val promotion = SecureMoves.promotion(
            source, shared.record(id(1), body, hlc = hlc(1_785_312_100_000, 0, DEVICE_A)), shared.kid, DEVICE_A,
        )
        assertTrue(!canonical(promotion.envelope).contains(body))
        val after = LibrarySnapshot(emptyList(), shared.document(listOf(promotion.record))).reread()
        val projected = project(after, ProjectionSidecar(known(promotion.envelope))).envelopes.getValue(id(1))
        assertEquals(canonical(promotion.envelope), canonical(projected))
        assertEquals(JsonValue.of(1), projected.x["future"])

        // And back: the sidecar holds the sealed source.
        val back = SecureMoves.source(id(1), emptyList(), after.vault!!.records, shared.kid, DEVICE_A, known(promotion.envelope), emptyMap())
        assertTrue(back.secure)
        val demoted = library(emptyList(), known.plainSnippet!!.copy(updatedAt = 8.1e8))
        val plain = project(demoted, ProjectionSidecar(known(back))).envelopes.getValue(id(1))
        assertTrue(!plain.secure && plain.hlc > back.hlc)
        assertEquals(mapOf("future" to JsonValue.of(1)), plain.x)
    }

    @Test fun promotingAConflictCopyKeepsItsProvenanceInTheVault() {
        val merge = EnvelopeMerge.merge(
            plainEnvelope(id(1), 1, DEVICE_A, "a"), plainEnvelope(id(1), 2, DEVICE_A, "b"), plainEnvelope(id(1), 3, DEVICE_B, "c"),
        )
        val copy = merge.conflictCopies.single()
        val promotion = SecureMoves.promotion(copy, shared.record(copy.id, "b"), shared.kid, DEVICE_A)
        val projected = project(library(listOf(promotion.record))).envelopes.getValue(copy.id)
        assertTrue(ConflictCopies.hasValidConflictCopyIdentity(projected))
    }
}
