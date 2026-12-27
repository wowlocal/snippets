package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The journal-level tests of `SyncConflictDependencyTests.swift`. Its tests of the whole
 * round are in [JournalRoundTest]; its decoder tests in [SyncJournalCodecTest]. Not
 * ported: schema 1 to 4 migration, the vault's install receipts and the materializer.
 */
class SyncConflictDependencyTest {

    private val plain = PlainConflict()
    private val secure = SecureConflict()
    private val sealed = sealedCopy(secure)
    private val established = SyncBase(journalEstablished = true)

    private fun SyncJournal.reconciled(current: Map<UUID, SyncEnvelope>, confirmed: SyncBase, at: Double) =
        reconcile(current, confirmed, DEVICE_B, time(at))

    private fun SyncBase.confirming(envelope: SyncEnvelope, label: String) = recordingConfirmed(envelope, version(label))

    /** Offer, accept and acknowledge exactly [envelope], as one submit does. */
    private fun publish(journal: SyncJournal, base: SyncBase, envelope: SyncEnvelope, label: String): Pair<SyncJournal, SyncBase> {
        val offered = journal.markOffered(listOf(envelope), base)
        assertNotNull(offered.offeredSnapshot(envelope))
        val next = base.confirming(envelope, label)
        return offered.acknowledge(listOf(envelope.id), next) to next
    }

    /** A secure edge whose copy is frozen and already confirmed. */
    private fun stagedSecure() = SyncJournal.EMPTY.stageConflictDependency(secure.source).recordConflictCopyEvidence(listOf(sealed))

    // Ordinary copies

    @Test
    fun directReconcileTreatsExactAndNewerCopyRecreationAsUserIntent() {
        val confirmed = established.confirming(plain.ancestor, "ancestor-generation")
        var journal = SyncJournal.EMPTY.stageConflictDependency(plain.source, listOf(plain.copy)).reconciled(plain.both, confirmed, 1.0)

        journal = journal.reconciled(libraryOf(plain.source), confirmed, 2.0)
        val deletion = journal.entry(plain.copy.id)!!.desired
        assertTrue(deletion.deleted)
        assertNull(deletion.x[ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY])

        // The exact C0 is back: Undo, as far as the journal can tell.
        journal = journal.reconciled(plain.both, confirmed, 3.0)
        val restored = journal.entry(plain.copy.id)!!.desired
        assertFalse(restored.deleted)
        assertEquals(plain.copy.fields, restored.fields)
        assertEquals(plain.copy.x, restored.x)
        assertTrue(restored.hlc > deletion.hlc)
        assertEquals(plain.copy, requirementOf(journal, plain.copy).snapshot)

        val recreated = plain.editedCopy("newer recreated copy body", revision = 4_000)
        journal = journal.reconciled(libraryOf(plain.source, recreated), confirmed, 4.0)
        assertEquals(recreated, journal.entry(plain.copy.id)!!.desired)
        assertEquals(plain.copy, requirementOf(journal, plain.copy).snapshot, "C1 cannot rewrite the immutable prerequisite")
    }

    @Test
    fun transportRekeyDuringDependencyDoesNotReplayGenericOffersAfterPrune() {
        val confirmed = established.confirming(plain.ancestor, "source-before").confirming(plain.copy, "copy-before")
        var journal = SyncJournal.EMPTY.stageConflictDependency(plain.source, listOf(plain.copy))
            .reconcileDependencies(plain.both, confirmed).reconciled(plain.both, confirmed, 1.0)
            .stageConfirmedForTransportRekey(confirmed)
        var base = SyncBase(recordVersions = confirmed.recordVersions)

        assertEquals(listOf(plain.copy), journal.pending(base))
        publish(journal, base, plain.copy, "copy-after").let { journal = it.first; base = it.second }
        assertEquals(listOf(plain.source), journal.pending(base))
        publish(journal, base, plain.source, "source-after").let { journal = it.first; base = it.second }
        assertNotNull(journal.dependency(plain.source.id), "an ACK alone cannot prune before the library is read again")

        journal = journal.reconcileDependencies(plain.both, base, acceptedSourceIds = setOf(plain.source.id))
        assertTrue(journal.isEmpty, "no redundant ordinary offer may come out after the edge")
        assertTrue(journal.pending(base).isEmpty())
        assertTrue(journal.reconciled(plain.both, base, 3.0).isEmpty)
    }

    @Test
    fun transportRekeyRetiresPreexistingGenericOffersOwnedByDependency() {
        val latestSource = plain.editedSource("latest source body E", 500)
        val latestCopy = plain.editedCopy("latest copy body C1", 400)
        var journal = SyncJournal(
            mapOf(
                plain.source.id to Entry(latestSource, Offered(plain.source, 1, version("source-S0")), 2),
                plain.copy.id to Entry(latestCopy, Offered(plain.copy, 1, version("copy-C0")), 2),
            ),
        ).stageConflictDependency(latestSource, listOf(plain.copy))
        val confirmed = established.confirming(plain.source, "source-S0").confirming(latestCopy, "copy-C1")
        journal = restarted(journal.stageConfirmedForTransportRekey(confirmed))
        assertNull(journal.entry(plain.source.id)!!.offered)
        assertNull(journal.entry(plain.copy.id)!!.offered)
        assertEquals(plain.copy, requirementOf(journal, plain.copy).snapshot, "rekey may not replace C0 with the confirmed C1")
        assertEquals(latestCopy, journal.entry(plain.copy.id)!!.desired)

        var base = SyncBase(recordVersions = confirmed.recordVersions)
        assertEquals(listOf(plain.copy), journal.pending(base))
        publish(journal, base, plain.copy, "copy-C0-after").let { journal = it.first; base = it.second }
        assertEquals(listOf(latestSource), journal.pending(base))
        publish(journal, base, latestSource, "source-E-after").let { journal = it.first; base = it.second }
        journal = journal.reconcileDependencies(libraryOf(latestSource, latestCopy), base, setOf(plain.source.id))
        assertNull(journal.dependency(plain.source.id))
        assertEquals(listOf(latestCopy), journal.pending(base), "C1 is released only after C0 and E have receipts")
        publish(journal, base, latestCopy, "copy-C1-after").let { journal = it.first; base = it.second }
        assertTrue(journal.pending(base).isEmpty())
        assertNull(journal.entry(plain.copy.id))
    }

    /** `schema2EmptyJournalDiscoversExternalConflictPairAndGatesSource`. */
    @Test
    fun anEmptyJournalDiscoversExternalConflictPairAndGatesSource() {
        val confirmed = established.confirming(plain.ancestor, "external-ancestor")
        val journal = SyncJournal.EMPTY.reconcileDependencies(plain.both, confirmed).reconciled(plain.both, confirmed, 1.0)
        assertEquals(plain.copy, requirementOf(journal, plain.copy).snapshot)
        assertEquals(listOf(plain.copy), journal.pending(confirmed))
    }

    /** Swift orders one of the copies, whichever its dictionary yields first. */
    @Test
    fun everyCopyOfASourceFoundWithoutAnEdgeComesFirst() {
        val other = PlainConflict(losingBody = "another losing edit", losingRevision = 250)
        val current = libraryOf(plain.source, plain.copy, other.copy)
        val confirmed = established.confirming(plain.ancestor, "v1")
        val found = SyncJournal.EMPTY.reconcileDependencies(current, confirmed).reconciled(current, confirmed, 1.0)
        assertEquals(2, found.dependency(plain.source.id)!!.requirements.size)
        assertEquals(setOf(plain.copy.id, other.copy.id), found.pending(confirmed).map { it.id }.toSet())

        val old = current.values.fold(established) { base, envelope -> base.confirming(envelope, "old-${envelope.id}") }
        for (reset in listOf(
            SyncJournal.EMPTY.prepareForAccountChange(current, old, DEVICE_B, time(1.0)),
            SyncJournal.EMPTY.prepareForTransportRekey(current, old),
            SyncJournal.EMPTY.prepareForNonDestructiveLibraryRecovery(current, old, DEVICE_B, time(1.0)),
        )) {
            assertEquals(setOf(plain.copy.id, other.copy.id), reset.pending(established).map { it.id }.toSet())
        }
    }

    @Test
    fun completedPlainDependencyStaysQuiescentWithLiveProvenanceCopy() {
        var base = established.confirming(plain.ancestor, "source-before-copy")
        var journal = SyncJournal.EMPTY.stageConflictDependency(plain.source, listOf(plain.copy)).reconcileDependencies(plain.both, base)
        publish(journal, base, plain.copy, "copy-accepted").let { journal = it.first; base = it.second }
        assertEquals(listOf(plain.source), journal.pending(base))
        publish(journal, base, plain.source, "source-after-copy").let { journal = it.first; base = it.second }
        journal = journal.reconcileDependencies(plain.both, base, setOf(plain.source.id))
        assertTrue(journal.isEmpty)
        repeat(3) { round ->
            assertSame(journal, journal.reconcileDependencies(plain.both, base).reconciled(plain.both, base, 1.0 + round))
        }
    }

    private fun confirmedPair(source: SyncEnvelope = plain.source) = established.confirming(source, "old-source").confirming(plain.copy, "old-copy")

    @Test
    fun accountResetRecoversCompletedPlainPairAndOffersCopyBeforeSource() {
        val journal = SyncJournal.EMPTY.prepareForAccountChange(plain.both, confirmedPair(), DEVICE_B, time(1.0))
        assertEquals(listOf(plain.copy), journal.pending(established))
        val (acknowledged, base) = publish(journal, established, plain.copy, "new-account-copy")
        assertEquals(listOf(plain.source), acknowledged.pending(base))
    }

    @Test
    fun transportRekeyRecoversCompletedPlainPairAndOffersCopyBeforeSource() {
        val old = confirmedPair()
        val journal = SyncJournal.EMPTY.prepareForTransportRekey(plain.both, old)
        val replacement = SyncBase(recordVersions = old.recordVersions)
        assertEquals(listOf(plain.copy), journal.pending(replacement))
        val (acknowledged, base) = publish(journal, replacement, plain.copy, "new-key-copy")
        assertEquals(listOf(plain.source), acknowledged.pending(base))
    }

    @Test
    fun transportRekeyRecoversCompletedPlainCopyBeforeConfirmedSourceTombstone() {
        val tombstone = plain.source.tombstoned(Hlc.of(400, 0, DEVICE_B), DEVICE_B)
        val old = confirmedPair(tombstone)
        val journal = SyncJournal.EMPTY.prepareForTransportRekey(libraryOf(plain.copy), old)
        assertEquals(tombstone, journal.dependency(tombstone.id)!!.sourceSnapshot)
        val replacement = SyncBase(recordVersions = old.recordVersions)
        assertEquals(listOf(plain.copy), journal.pending(replacement))
        val (acknowledged, base) = publish(journal, replacement, plain.copy, "new-key-copy")
        assertEquals(listOf(tombstone), acknowledged.pending(base))

        // Never as local intent for another account: there the tombstone means nothing.
        assertNull(SyncJournal.EMPTY.prepareForAccountChange(libraryOf(plain.copy), old, DEVICE_B, time(1.0)).dependency(tombstone.id))
    }

    // Acceptance receipts

    private val c1 = plain.editedCopy("later same-provenance C1", 400)

    private fun stagedPlain() = SyncJournal.EMPTY.stageConflictDependency(plain.source, listOf(plain.copy))

    @Test
    fun sameProvenanceC1InBaseDoesNotSatisfyExactC0WithoutAcceptanceReceipt() {
        assertEquals(listOf(plain.copy), stagedPlain().pending(established.confirming(c1, "independent-C1")))
    }

    @Test
    fun copyTombstoneNeverSatisfiesExactC0Requirement() {
        val tombstone = c1.tombstoned(Hlc.of(500, 0, DEVICE_B), DEVICE_B)
        assertEquals(listOf(plain.copy), stagedPlain().pending(established.confirming(tombstone, "copy-tombstone")))
    }

    @Test
    fun restartRecoveryDoesNotMintReceiptFromC1OrCopyTombstone() {
        for (occupant in listOf(c1, c1.tombstoned(Hlc.of(500, 0, DEVICE_B), DEVICE_B))) {
            val confirmed = established.confirming(occupant, "occupant")
            val journal = restarted(restarted(stagedPlain().markOffered(listOf(plain.copy))).recoverAcceptedPrerequisiteOffers(confirmed))
            val requirement = requirementOf(journal, plain.copy)
            assertEquals(plain.copy, requirement.snapshot)
            assertEquals(plain.copy, requirement.offered!!.envelope)
            assertNull(requirement.acceptedRecordVersion)
            assertEquals(listOf(plain.copy), journal.pending(confirmed))
        }
    }

    /** The journal's part of `restartHealsBaseFirstExactC0ReceiptAndReleasesSourceWithCurrentCAS`. */
    @Test
    fun aBaseFirstCrashOfTheExactCopyIsHealed() {
        val confirmed = established.confirming(plain.ancestor, "ancestor").confirming(plain.copy, "C0")
        val offered = restarted(stagedPlain().markOffered(listOf(plain.copy)))
        for (healed in listOf(offered.recoverAcceptedPrerequisiteOffers(confirmed), offered.reconcileDependencies(plain.both, confirmed))) {
            assertEquals(version("C0"), requirementOf(healed, plain.copy).acceptedRecordVersion)
            assertNull(requirementOf(healed, plain.copy).offered)
            assertEquals(listOf(plain.source), healed.pending(confirmed))
            assertEquals(version("ancestor"), healed.markOffered(listOf(plain.source), confirmed).offeredSnapshot(plain.source)!!.recordVersion)
        }
    }

    @Test
    fun exactC0AcceptanceReceiptSurvivesRoundTripAndLaterBaseC1() {
        val (journal, base) = publish(stagedPlain(), established, plain.copy, "accepted-exact-C0")
        assertEquals(listOf(plain.source), restarted(journal).pending(base))
        assertEquals(listOf(plain.source), restarted(journal).pending(base.confirming(c1, "later-C1")))
    }

    @Test
    fun aScopeChangeClearsTheReceiptAndReordersCopyFirst() {
        val (journal, accepted) = publish(stagedPlain(), established, plain.copy, "old-C0")
        val confirmed = accepted.confirming(c1, "old-C1")
        assertEquals(listOf(plain.source), journal.pending(confirmed), "the receipt is active in the old scope")
        val current = libraryOf(plain.source, c1)
        val moved = journal.prepareForAccountChange(current, confirmed, DEVICE_B, time(1.0))
        assertEquals(listOf(plain.copy.id), moved.pending(established).map { it.id })
        val rekeyed = journal.prepareForTransportRekey(current, confirmed)
        assertEquals(
            listOf(plain.copy.id),
            rekeyed.pending(SyncBase(recordVersions = confirmed.recordVersions, journalEstablished = true)).map { it.id },
        )
    }

    @Test
    fun accountResetDependencySourceDeletedBeforeOfferBecomesOrderedTombstone() {
        val old = established.confirming(plain.source, "old-source").confirming(c1, "old-copy")
        var journal = stagedPlain().prepareForAccountChange(libraryOf(plain.source, c1), old, DEVICE_B, time(1.0))
        assertEquals(listOf(plain.copy), journal.pending(established))

        journal = journal.reconciled(libraryOf(c1), established, 2.0)
        val tombstone = journal.entry(plain.source.id)!!.desired
        assertTrue(tombstone.deleted)
        assertEquals(listOf(plain.copy), journal.pending(established), "the tombstone waits for the copy")
        val (acknowledged, base) = publish(journal, established, plain.copy, "new-C0")
        assertEquals(listOf(tombstone), acknowledged.pending(base))
    }

    /** The backend that had confirmed the deletion of the source is gone, and with it the only trace of it. */
    @Test
    fun theDeletionOfACopyDoesNotWaitForASourceThatIsNowhere() {
        for ((staged, copy) in listOf(stagedPlain() to plain.copy, stagedSecure() to sealed)) {
            val library = libraryOf(copy)
            val inLibrary = staged.reconcileDependencies(library, established).reconciled(library, established, 1.0)
            val (journal, base) = publish(inLibrary, established, copy, "C0")
            val deleted = journal.reconcileDependencies(emptyMap(), base).reconciled(emptyMap(), base, 2.0)
            assertTrue(deleted.conflictDependencies.isEmpty())
            val tombstone = deleted.pending(base).single()
            assertEquals(copy.id, tombstone.id)
            assertTrue(tombstone.deleted)
        }
    }

    @Test
    fun anEdgeWaitsForItsSourceWhileAnythingKnowsIt() {
        val (journal, base) = publish(stagedPlain().reconciled(plain.both, established, 1.0), established, plain.copy, "C0")
        assertNotNull(journal.reconciled(plain.both, base, 2.0).dependency(plain.source.id), "in the library")
        assertNotNull(journal.reconciled(libraryOf(plain.copy), base.confirming(plain.source, "S0"), 2.0).dependency(plain.source.id), "in the base")
        val unsent = stagedPlain().reconciled(libraryOf(plain.copy), established, 1.0)
        assertNotNull(unsent.dependency(plain.source.id), "the copy has not arrived")
    }

    /** Without the edge nothing says that the copy was never here, and its absence would delete it everywhere. */
    @Test
    fun anEdgeWithoutASourceWaitsForACopyThatIsNotHereYet() {
        for ((staged, copy) in listOf(stagedPlain() to plain.copy, stagedSecure() to sealed)) {
            val (published, base) = publish(staged, established, copy, "C0")
            var journal = published
            for (round in 1..2) {
                journal = journal.reconcileDependencies(emptyMap(), base).reconciled(emptyMap(), base, round + 1.0)
                assertTrue(copy.id in journal.activeConflictPrerequisiteCopyIds, "round $round")
                assertTrue(journal.pending(base).none { it.deleted }, "round $round")
            }
        }
    }

    /** Its deletion is confirmed, and still goes out once more in its place behind the copy, as after every lost receipt. */
    @Test
    fun anEdgeWaitsForTheDeletionOfItsSourceWhileTheBaseHasIt() {
        val (journal, published) = publish(stagedPlain().reconciled(libraryOf(plain.copy), established, 1.0), established, plain.copy, "C0")
        val tombstone = plain.source.tombstoned(Hlc.of(900, 0, DEVICE_B), DEVICE_B)
        val base = published.confirming(tombstone, "S1")
        val read = journal.reconcileDependencies(libraryOf(plain.copy), base).reconciled(libraryOf(plain.copy), base, 2.0)
        assertNull(read.entry(plain.source.id))
        assertNotNull(read.dependency(plain.source.id))
        assertEquals(listOf(tombstone), read.pending(base))
    }

    /** The vault keeps the receipt of a copy that was made ordinary, and then the library file is lost. */
    @Test
    fun anInstallReceiptProvesNothingAboutARecoveredLibrary() {
        val receipt = mapOf(sealed.id to sealed.envelopeHash())
        fun SyncJournal.absence() = reconcileInstalledConflictPrerequisiteAbsence(emptyMap(), receipt, SyncBase.EMPTY, DEVICE_B, time(2.0))
        val staged = stagedSecure()
        assertTrue(staged.absence().entry(sealed.id)!!.desired.deleted, "otherwise it is the proof of a deletion")
        assertTrue(staged.conflictPrerequisiteRecovery({ true }, receipt).evidence.isEmpty())

        val recovered = restarted(staged.prepareForNonDestructiveLibraryRecovery(emptyMap(), SyncBase.EMPTY, DEVICE_B, time(1.0)))
        assertNull(recovered.absence().entry(sealed.id))
        assertEquals(listOf(sealed), recovered.conflictPrerequisiteRecovery({ true }, receipt).evidence)
    }

    @Test
    fun aCrashAfterStagingInventsNoDeletion() {
        // The edge is durable, the merged records never reached the library.
        val staged = restarted(stagedSecure().stageConflictDependency(plain.source, listOf(plain.copy)))
        val journal = staged.reconcileDependencies(emptyMap(), established).reconciled(emptyMap(), established, 1.0)
        assertTrue(journal.entries.isEmpty(), "frozen bytes alone do not prove that a record existed")
        assertEquals(2, journal.conflictDependencies.size)
    }

    /** The steps of a crash between staging and applying, for an ordinary copy. */
    @Test
    fun aCopyThatNeverReachedTheLibraryIsPublishedAndNotDeleted() {
        val withoutCopy = libraryOf(plain.source)
        var base = established.confirming(plain.ancestor, "v1")
        var journal = restarted(stagedPlain()).reconcileDependencies(withoutCopy, base).reconciled(withoutCopy, base, 1.0)
        publish(journal, base, plain.copy, "copy").let { journal = it.first; base = it.second }
        journal = restarted(journal.reconcileDependencies(withoutCopy, base, setOf(plain.copy.id)).reconciled(withoutCopy, base, 2.0))
        assertNull(journal.entry(plain.copy.id), "Swift records a deletion here, and the losing body is gone everywhere")
        assertEquals(listOf(plain.source), journal.pending(base))
        publish(journal, base, plain.source, "source").let { journal = it.first; base = it.second }

        // The edge waits for the copy; without it, a confirmed and absent copy would read as deleted.
        journal = journal.reconcileDependencies(withoutCopy, base, setOf(plain.source.id)).reconciled(withoutCopy, base, 3.0)
        assertNotNull(journal.dependency(plain.source.id))
        val arrived = journal.reconcileDependencies(plain.both, base, setOf(plain.source.id)).reconciled(plain.both, base, 4.0)
        assertTrue(arrived.isEmpty)
        val deletedElsewhere = base.confirming(plain.copy.tombstoned(Hlc.of(900, 0, DEVICE_A), DEVICE_A), "deleted")
        assertTrue(journal.reconcileDependencies(withoutCopy, deletedElsewhere, setOf(plain.source.id)).isEmpty)

        // Once it was seen, its absence is a deletion again.
        val seen = stagedPlain().reconcileDependencies(plain.both, base).reconciled(plain.both, base, 1.0)
        assertTrue(seen.reconciled(withoutCopy, base, 2.0).entry(plain.copy.id)!!.desired.deleted)
    }

    @Test
    fun aRecoveredLibraryDeletesNoMemberOfAnEdge() {
        var base = established.confirming(plain.ancestor, "v1")
        var journal = stagedPlain().reconcileDependencies(plain.both, base).reconciled(plain.both, base, 1.0)
        publish(journal, base, plain.copy, "copy").let { journal = it.first; base = it.second }
        journal = journal.markOffered(listOf(plain.source), base)
        for (recovered in listOf(emptyMap(), libraryOf(plain.copy), libraryOf(plain.source))) {
            val next = restarted(journal.prepareForNonDestructiveLibraryRecovery(recovered, base, DEVICE_B, time(2.0)))
            assertTrue(next.entries.values.none { it.desired.deleted })
            assertEquals(listOf(plain.copy), next.pending(established))
        }
    }

    // Occupants of a reserved id

    @Test
    fun anUnrelatedOccupantOfACopyIdIsRefusedEverywhere() {
        val occupant = plainEnvelope(plain.copy.id, 900, "ccccccc3", "unrelated live occupant")
        val foreign = occupant.withExtension(
            ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY, ConflictCopies.conflictCopyProvenance(id(9), "f".repeat(64)),
        )
        val journal = stagedPlain()
        for (record in listOf(occupant, foreign)) {
            assertFailsWith<MergeFailure.MalformedContentConflict> { journal.validateDependencyOccupants(libraryOf(record)) }
            assertFailsWith<MergeFailure.MalformedContentConflict> {
                journal.reconcileDependencies(libraryOf(plain.source, record), established)
            }
            assertFailsWith<MergeFailure.MalformedContentConflict> {
                journal.reconcileDependencies(plain.both, established.confirming(record, "occupant"))
            }
            assertFailsWith<MergeFailure.MalformedContentConflict> { journal.holdPostPrerequisiteCopyIntents(listOf(record)) }
        }
        val gone = occupant.tombstoned(Hlc.of(950, 0, DEVICE_B), DEVICE_B)
        journal.validateDependencyOccupants(libraryOf(gone, c1, plainEnvelope(id(7), 1, DEVICE_A, "elsewhere")))
        journal.reconcileDependencies(plain.both, established.confirming(gone, "tombstone"))
    }

    @Test
    fun stagingRefusesCopiesOfAnotherSourceAndTombstones() {
        val other = PlainConflict(sourceId = id(5))
        val identity = ConflictCopies.retainedCopyIdentity(plain.copy)!!
        for (copy in listOf(other.copy, identity, plain.ancestor, plain.copy.copy(id = id(6)))) {
            assertFailsWith<MergeFailure.MalformedContentConflict> { SyncJournal.EMPTY.stageConflictDependency(plain.source, listOf(copy)) }
        }
        assertSame(SyncJournal.EMPTY, SyncJournal.EMPTY.stageConflictDependency(plain.source))
    }

    // Secure carriers

    @Test
    fun retiredExactCarrierReappearingFromCurrentReopensCleanupWithoutRestaging() {
        val confirmed = established.confirming(sealed, "copy-confirmed")
        val key = secure.variant.extensionKey
        var journal = stagedSecure().reconcileDependencies(libraryOf(secure.source, sealed), confirmed)
        journal = restarted(journal.reconcileDependencies(libraryOf(secure.release, sealed), confirmed))
        assertNull(requirementOf(journal, sealed).carrierValue)

        for (discover in listOf(true, false)) {
            val reopened = restarted(
                journal.reconcileDependencies(libraryOf(secure.source, sealed), confirmed, discoverSecureCarriers = discover),
            )
            assertEquals(secure.carrier, requirementOf(reopened, sealed).carrierValue)
            val cleanup = reopened.carrierResolutions(libraryOf(secure.source, sealed)).single()
            assertEquals(mapOf(key to secure.carrier), cleanup.expected)
            assertNull(cleanup.resolvedEnvelope.x[key])
        }
    }

    @Test
    fun carrierCleanupIsJournaledFirstAndReopensWhenItDidNotHappen() {
        val current = libraryOf(secure.source, sealed)
        val confirmed = established.confirming(sealed, "copy-confirmed").confirming(secure.ancestor, "source")
        val journal = stagedSecure().reconcileDependencies(current, confirmed).reconciled(current, confirmed, 1.0)
        assertTrue(journal.pending(confirmed).isEmpty(), "the source still carries the losing body")
        val resolutions = journal.carrierResolutions(current)
        val cleaning = restarted(journal.beginCarrierResolutions(resolutions))
        assertNull(cleaning.entry(secure.sourceId)!!.desired.x[secure.variant.extensionKey])
        assertNull(cleaning.projectionKnowledge(confirmed).envelope(secure.sourceId)!!.x[secure.variant.extensionKey])

        // The library still has the member: the cleanup failed or the process died.
        val reopened = cleaning.reconcileDependencies(current, confirmed).reconciled(current, confirmed, 2.0)
        assertEquals(resolutions.single().expected, reopened.carrierResolutions(current).single().expected)

        val cleaned = libraryOf(secure.release, sealed)
        val done = cleaning.reconcileDependencies(cleaned, confirmed).reconciled(cleaned, confirmed, 2.0)
        assertEquals(listOf(secure.release), done.pending(confirmed))
        assertFailsWith<MergeFailure.MalformedContentConflict> { done.beginCarrierResolutions(resolutions) }
    }

    @Test
    fun beginCarrierResolutionRejectsStaleOfferedCarrierValue() {
        val confirmed = established.confirming(sealed, "copy-confirmed")
        val staged = stagedSecure().reconcileDependencies(libraryOf(secure.source, sealed), confirmed)
        val resolution = staged.carrierResolutions(libraryOf(secure.source, sealed)).single()
        val stale = secure.source.withExtension(
            secure.variant.extensionKey, JsonValue.obj("version" to JsonValue.of(1), "stale" to JsonValue.of(true)),
        )
        val journal = SyncJournal(
            mapOf(secure.sourceId to Entry(secure.source, Offered(stale, 1, version("stale")), 1)), staged.conflictDependencies,
        )
        assertFailsWith<MergeFailure.MalformedContentConflict> { journal.beginCarrierResolutions(listOf(resolution)) }

        // The same offer with the current value belongs to the edge now and goes.
        val current = SyncJournal(
            mapOf(secure.sourceId to Entry(secure.source, Offered(secure.source, 1), 1)), staged.conflictDependencies,
        ).beginCarrierResolutions(listOf(resolution))
        assertNull(current.entry(secure.sourceId)!!.offered)
        assertEquals(secure.release, current.entry(secure.sourceId)!!.desired)
    }

    @Test
    fun identicalConfirmedSourceAtOldCASDoesNotProvePostCopyReleaseAcrossCrash() {
        val current = libraryOf(secure.release, sealed)
        val confirmed = established.confirming(sealed, "copy").confirming(secure.release, "E-V1")
        var journal = stagedSecure().reconcileDependencies(current, confirmed)
        assertNull(requirementOf(journal, sealed).carrierValue)
        assertEquals(listOf(secure.release), journal.pending(confirmed), "identical bytes still need a write after the copy")
        journal = restarted(journal.markOffered(listOf(secure.release), confirmed)).reconcileDependencies(current, confirmed)
        assertEquals(version("E-V1"), journal.dependency(secure.sourceId)!!.sourceOffered!!.recordVersion)
        assertEquals(listOf(secure.release), journal.pending(confirmed), "a restart retries, it does not prune")

        val accepted = confirmed.confirming(secure.release, "E-V2")
        journal = journal.acknowledge(listOf(secure.sourceId), accepted).reconcileDependencies(current, accepted, setOf(secure.sourceId))
        assertTrue(journal.isEmpty)
    }

    @Test
    fun sourceACKBeforeCarrierRereadKeepsCopyLiveAndReopensCleanup() {
        val tombstone = SyncEnvelope.tombstone(sealed.id, true, Hlc.of(500, 0, DEVICE_B), DEVICE_B, sealed.x)
        var confirmed = established.confirming(sealed, "copy").confirming(secure.release, "V1")
        val cleaned = libraryOf(secure.release, tombstone)
        var journal = stagedSecure().reconcileDependencies(cleaned, confirmed).reconciled(cleaned, confirmed, 1.0)
        assertEquals(listOf(secure.release), journal.pending(confirmed))
        journal = journal.markOffered(listOf(secure.release), confirmed)
        confirmed = confirmed.confirming(secure.release, "V2")
        journal = journal.acknowledge(listOf(secure.sourceId), confirmed)
        assertEquals(listOf(secure.release), journal.pending(confirmed), "never the copy's tombstone before the reread")

        // The library got the exact carrier back while the submit was awaited.
        val restored = libraryOf(secure.source, tombstone)
        journal = journal.reconcileDependencies(restored, confirmed, setOf(secure.sourceId))
        assertNull(journal.dependency(secure.sourceId)!!.sourceOffered)
        assertEquals(secure.carrier, requirementOf(journal, sealed).carrierValue)
        assertEquals(secure.release, journal.carrierResolutions(restored).single().resolvedEnvelope)
        journal = journal.reconcileDependencies(cleaned, confirmed)
        assertEquals(listOf(secure.release), journal.pending(confirmed), "E needs a fresh CAS before the copy's tombstone")
    }

    private val second = SecureConflict(losingBody = "second losing", losingRevision = 250, losingDevice = "ccccccc3")
    private val secondSealed = sealedCopy(second)

    @Test
    fun newConflictAfterAcceptedReleaseInvalidatesOldSourceEpoch() {
        var confirmed = established.confirming(sealed, "C1").confirming(secure.release, "V1")
        val first = libraryOf(secure.release, sealed)
        var journal = stagedSecure().reconcileDependencies(first, confirmed).markOffered(listOf(secure.release), confirmed)
        confirmed = confirmed.confirming(secure.release, "V2")
        journal = journal.acknowledge(listOf(secure.sourceId), confirmed)
        assertNotNull(journal.dependency(secure.sourceId)!!.sourceOffered)

        journal = journal.stageConflictDependency(second.source).recordConflictCopyEvidence(listOf(secondSealed))
        assertEquals(
            setOf(secure.variant.fingerprint, second.variant.fingerprint), journal.dependency(secure.sourceId)!!.requirements.keys,
        )
        assertNull(journal.dependency(secure.sourceId)!!.sourceOffered, "the release predates the second losing body")

        journal = journal.reconcileDependencies(libraryOf(second.source, sealed, secondSealed), confirmed, setOf(secure.sourceId))
        assertEquals(listOf(secondSealed), journal.pending(confirmed))
        publish(journal, confirmed, secondSealed, "C2").let { journal = it.first; confirmed = it.second }
        journal = journal.reconcileDependencies(libraryOf(second.release, sealed, secondSealed), confirmed)
        assertEquals(listOf(second.release), journal.pending(confirmed))
        assertNull(journal.dependency(secure.sourceId)!!.sourceOffered)
    }

    @Test
    fun acceptedSourceRereadDiscoversCurrentOnlyC2AndInvalidatesReceipt() {
        var confirmed = established.confirming(sealed, "C1").confirming(secure.release, "V1")
        var journal = stagedSecure().reconcileDependencies(libraryOf(secure.release, sealed), confirmed)
            .markOffered(listOf(secure.release), confirmed)
        confirmed = confirmed.confirming(secure.release, "V2")
        journal = journal.acknowledge(listOf(secure.sourceId), confirmed)

        val current = libraryOf(second.source, sealed, secondSealed)
        journal = journal.reconcileDependencies(current, confirmed)
        assertNull(requirementOf(journal, secondSealed).snapshot, "a record with the provenance alone is not the frozen copy")
        journal = journal.recordConflictCopyEvidence(listOf(secondSealed))
            .reconcileDependencies(current, confirmed, setOf(secure.sourceId))
        val dependency = journal.dependency(secure.sourceId)!!
        assertEquals(2, dependency.requirements.size)
        assertNull(dependency.sourceOffered)
        assertEquals(listOf(secondSealed), journal.pending(confirmed))
    }

    private fun union(): SyncEnvelope = secure.source.withExtension(second.variant.extensionKey, second.carrier)

    @Test
    fun resetMaterializationSourceContainsOnlyMissingCarrierRequirement() {
        var journal = restarted(SyncJournal.EMPTY.stageConflictDependency(union(), listOf(sealed)))
        assertEquals(listOf(sealed), journal.pending(SyncBase.EMPTY))
        journal = journal.markOffered(listOf(sealed))
        val demoted = plainEnvelope(sealed.id, 900, DEVICE_B, "plain user-edited C1", x = sealed.x)
        journal = journal.reconcileDependencies(libraryOf(union(), demoted), SyncBase.EMPTY)

        val source = journal.carrierSourcesAwaitingMaterialization.single()
        assertEquals(listOf(second.variant.fingerprint), ConflictCopies.secureContentConflictVariants(source).map { it.fingerprint })
        assertEquals(sealed, requirementOf(journal, sealed).offered!!.envelope)
    }

    /** `migratedV1OlderOfferAndCurrentTwoCarrierSourcePersistStrictUnionSnapshot`, without the migration. */
    @Test
    fun anOlderSourceWithOneCarrierKeepsTheUnionSnapshot() {
        for (order in listOf(listOf(union(), secure.source), listOf(secure.source, union()))) {
            val journal = restarted(order.fold(SyncJournal.EMPTY) { journal, source -> journal.stageConflictDependency(source) })
            val dependency = journal.dependency(secure.sourceId)!!
            assertEquals(setOf(secure.variant.fingerprint, second.variant.fingerprint), dependency.requirements.keys)
            assertEquals(secure.carrier, dependency.sourceSnapshot.x[secure.variant.extensionKey])
            assertEquals(second.carrier, dependency.sourceSnapshot.x[second.variant.extensionKey])
        }
    }

    @Test
    fun independentIdenticalV2AfterConflictRebasesOfferButCannotPruneWithoutReceipt() {
        val current = libraryOf(secure.release, sealed)
        var confirmed = established.confirming(sealed, "copy").confirming(secure.release, "V1")
        var journal = stagedSecure().reconcileDependencies(current, confirmed).markOffered(listOf(secure.release), confirmed)
        fun offeredVersion() = journal.dependency(secure.sourceId)!!.sourceOffered!!.recordVersion

        confirmed = confirmed.confirming(secure.release, "independent-V2")
        journal = restarted(journal).reconcileDependencies(current, confirmed)
        assertEquals(version("V1"), offeredVersion(), "another writer's equal bytes are no receipt")
        assertEquals(listOf(secure.release), journal.pending(confirmed))

        val rebased = journal.rebaseIdenticalSourceOffers(confirmed)
        assertSame(rebased, rebased.rebaseIdenticalSourceOffers(confirmed))
        journal = restarted(journal.reject(listOf(secure.sourceId)).markOffered(listOf(secure.release), confirmed))
        assertEquals(rebased, journal)
        assertEquals(version("independent-V2"), offeredVersion())
        journal = journal.reconcileDependencies(current, confirmed)
        assertNotNull(journal.dependency(secure.sourceId))

        confirmed = confirmed.confirming(secure.release, "accepted-V3")
        journal = journal.acknowledge(listOf(secure.sourceId), confirmed).reconcileDependencies(current, confirmed, setOf(secure.sourceId))
        assertTrue(journal.isEmpty)
    }

    /** Both `recoveryUnionPreservesOpaqueFutureCarrier…` and `equalHLCDependencyRestage…`. */
    @Test
    fun membersOfANewerFormatAreNeverErased() {
        val key = "contentConflict.v2." + "d".repeat(64)
        val value = JsonValue.obj("version" to JsonValue.of(2), "opaque" to JsonValue.array(JsonValue.of("future"), JsonValue.of(17)))
        val withFuture = secure.source.withExtension(key, value)
        for (later in listOf(secure.source, secure.source.at(Hlc.of(301, 0, DEVICE_B)))) {
            var journal = SyncJournal.EMPTY.stageConflictDependency(withFuture).stageConflictDependency(later)
            assertEquals(value, journal.dependency(secure.sourceId)!!.sourceSnapshot.x[key])
            journal = restarted(journal.reconcileDependencies(libraryOf(later), SyncBase.EMPTY))
            assertEquals(value, journal.dependency(secure.sourceId)!!.sourceSnapshot.x[key])
        }
        assertFailsWith<MergeFailure.MalformedContentConflict> {
            SyncJournal.EMPTY.stageConflictDependency(withFuture)
                .stageConflictDependency(secure.source.withExtension(key, JsonValue.of("something else")))
        }
        // Held, not offered: nobody here can tell what the member preserves.
        val confirmed = established.confirming(sealed, "copy")
        val current = libraryOf(withFuture, sealed)
        var journal = SyncJournal.EMPTY.stageConflictDependency(withFuture).recordConflictCopyEvidence(listOf(sealed))
            .reconcileDependencies(current, confirmed).reconciled(current, confirmed, 1.0)
        journal = journal.beginCarrierResolutions(journal.carrierResolutions(current))
        assertEquals(value, journal.dependency(secure.sourceId)!!.sourceSnapshot.x[key])
        assertTrue(journal.pending(confirmed).isEmpty())
        val withoutEntry = SyncJournal(emptyMap(), journal.conflictDependencies)
        assertTrue(withoutEntry.pending(confirmed).isEmpty(), "Swift returns the snapshot here and then stops, unable to record the offer")
    }

    // Defects of the Swift journal that this one does not have

    /**
     * The source was deleted, the tombstone was offered and its ACK lost; then the source
     * came back without its carrier (an older backup). Swift retires the requirement's
     * carrier and leaves it in the frozen source snapshot, and refuses its own file at the
     * next start.
     */
    @Test
    fun aCarrierRetiredWhileASourceOfferIsOutKeepsTheJournalReadable() {
        val confirmed = established.confirming(sealed, "copy").confirming(secure.source, "source")
        var journal = stagedSecure().reconcileDependencies(libraryOf(secure.source, sealed), confirmed)
            .reconciled(libraryOf(sealed), confirmed, 1.0)
        val tombstone = journal.pending(confirmed).single()
        assertTrue(tombstone.deleted)
        journal = journal.markOffered(listOf(tombstone), confirmed)

        val restored = secure.secure(100, DEVICE_A, "ancestor")
        journal = journal.reconcileDependencies(libraryOf(restored, sealed), confirmed).reconciled(libraryOf(restored, sealed), confirmed, 2.0)
        assertNull(requirementOf(journal, sealed).carrierValue)
        journal = restarted(journal)
        assertEquals(listOf(tombstone), journal.pending(confirmed))

        val accepted = confirmed.confirming(tombstone, "deleted")
        journal = journal.acknowledge(listOf(secure.sourceId), accepted)
            .reconcileDependencies(libraryOf(restored, sealed), accepted, setOf(secure.sourceId))
            .reconciled(libraryOf(restored, sealed), accepted, 3.0)
        assertNull(journal.dependency(secure.sourceId))
        assertEquals("v1.sealed.ancestor", bodyOf(journal.pending(accepted).single()), "the restored record is published last")
    }

    /**
     * A copy that is itself the source of a conflict belongs to two edges. Swift publishes
     * one of its two versions, by dictionary order; here the frozen copy always goes first.
     */
    @Test
    fun aCopyThatIsAlsoASourcePublishesItsFrozenVersionFirst() {
        val winner = plain.editedCopy("copy edited on B", 500)
        val outcome = EnvelopeMerge.merge(plain.copy, plain.editedCopy("copy edited on A", 450), winner)
        val copyOfCopy = outcome.conflictCopies.single()
        val current = libraryOf(plain.source, winner, copyOfCopy)
        var confirmed = established.confirming(plain.ancestor, "v0")
        var journal = stagedPlain().stageConflictDependency(outcome.survivor!!, listOf(copyOfCopy))
        val published = ArrayList<SyncEnvelope>()
        repeat(12) { round ->
            journal = journal.reconcileDependencies(current, confirmed).reconciled(current, confirmed, 10.0 + round)
            val pending = journal.pending(confirmed)
            journal = restarted(journal.markOffered(pending, confirmed))
            for (envelope in pending) {
                assertNotNull(journal.offeredSnapshot(envelope))
                confirmed = confirmed.confirming(envelope, "r$round-${envelope.id}")
            }
            published.addAll(pending)
            val ids = pending.map { it.id }
            journal = journal.acknowledge(ids, confirmed).reconcileDependencies(current, confirmed, ids.toSet()).reconciled(current, confirmed, 10.5 + round)
        }
        assertTrue(journal.isEmpty, "both edges drain: $journal")
        assertEquals(current, current.keys.associateWith { confirmed.envelope(it) })
        val copyVersions = published.filter { it.id == plain.copy.id }
        assertEquals(plain.copy, copyVersions.first())
        assertEquals(winner, copyVersions.last())
        assertTrue(published.indexOf(copyOfCopy) < published.indexOf(winner))
        assertTrue(published.indexOf(plain.copy) < published.indexOf(plain.source))
    }

    // Evidence, held intent and crash recovery of sealed copies

    @Test
    fun frozenEvidenceKeepsItsFirstBytes() {
        val again = sealedCopy(secure, nonce = "nonce-2")
        assertNotEquals(sealed.envelopeHash(), again.envelopeHash())
        val journal = stagedSecure()
        assertSame(journal, journal.recordConflictCopyEvidence(listOf(again)))
        assertEquals(listOf(sealed), journal.frozenConflictCopyEvidence(listOf(again)))
        for (wrong in listOf(
            plain.copy, secure.source, sealed.tombstoned(Hlc.of(1, 0, DEVICE_A), DEVICE_A), secondSealed,
            sealed.withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, JsonValue.of("another-vault")),
        )) {
            assertFailsWith<MergeFailure.MalformedContentConflict> {
                SyncJournal.EMPTY.stageConflictDependency(secure.source).recordConflictCopyEvidence(listOf(wrong))
            }
        }
        assertFailsWith<MergeFailure.MalformedContentConflict> { journal.frozenConflictCopyEvidence(listOf(secondSealed)) }
        assertFailsWith<MergeFailure.MalformedContentConflict> { SyncJournal.EMPTY.frozenConflictCopyEvidence(listOf(sealed)) }
    }

    @Test
    fun aLaterCopyTheBackendHasIsNeverOverwrittenByTheFirstOne() {
        val later = plainEnvelope(sealed.id, 900, DEVICE_B, "demoted and edited", x = sealed.x - SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY - SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY)
        val confirmed = established.confirming(later, "C1")
        val current = libraryOf(secure.source, later)
        val journal = stagedSecure().holdPostPrerequisiteCopyIntents(listOf(later, plain.source, sealed))
        assertEquals(setOf(sealed.id), journal.entries.keys)
        assertEquals(mapOf(sealed.id to later), journal.heldConflictCopyIntents(setOf(secure.sourceId, id(99))))
        assertTrue(journal.heldConflictCopyIntents(setOf(id(99))).isEmpty())
        val reconciled = journal.reconcileDependencies(current, confirmed).reconciled(current, confirmed, 1.0)
        val requirement = reconciled.dependency(secure.sourceId)!!.requirements.values.single()
        assertTrue(requirement.isAccepted, "somebody published C0 before anybody could change it")
        assertTrue(reconciled.pending(confirmed).isEmpty(), "the source waits for its carrier to go, and the copy for nothing")
        val offered = stagedSecure().markOffered(listOf(sealed), established).reconcileDependencies(current, confirmed)
        assertEquals(listOf(sealed), offered.pending(confirmed), "an offer without an answer is repeated as it was, against its own generation")

        // Deleted on the backend and here again: the copy still goes before its source.
        val deleted = established.confirming(sealed.tombstoned(Hlc.of(900, 0, DEVICE_B), DEVICE_B), "deleted")
        assertEquals(listOf(sealed), stagedSecure().reconcileDependencies(libraryOf(secure.source, sealed), deleted).pending(deleted))
    }

    /** After a key change a copy has to be compared with what was confirmed, or a deletion made elsewhere loses to it. */
    @Test
    fun aKeyChangeKeepsTheAncestorOfWhatAnEdgeOwns() {
        val confirmed = SyncBase.EMPTY.confirming(plain.source, "source").confirming(plain.copy, "copy")
        val journal = restarted(SyncJournal.EMPTY.prepareForTransportRekey(libraryOf(plain.source, plain.copy), confirmed))
        assertEquals(setOf(plain.source.id), journal.conflictDependencies.keys, "the pair is ordered again under the new key")
        val deleted = plain.copy.tombstoned(Hlc.of(900, 0, DEVICE_B), DEVICE_B)
        val emptied = SyncBase(recordVersions = confirmed.recordVersions)
        assertEquals(plain.copy, journal.mergeAncestor(deleted, emptied))
        assertEquals(plain.source, journal.mergeAncestor(plain.source.at(Hlc.of(900, 0, DEVICE_B)), emptied))
        assertEquals(listOf(plain.copy), journal.pending(emptied))
    }

    /** Found by the simulation: such a pair was staged again in every round, for ever. */
    @Test
    fun aRestoredCopyTheBackendHasNeedsNoOrder() {
        val confirmed = SyncBase.EMPTY.confirming(plain.source, "source").confirming(plain.copy, "copy")
        val renamed = plain.source.copy(hlc = Hlc.of(900, 0, DEVICE_B))
        val deleted = SyncJournal.EMPTY.reconciled(libraryOf(renamed), confirmed, 1.0).let { it.markOffered(it.pending(confirmed), confirmed) }
        // Back, with the clock it had: the library keeps none, and the journal raises it above the deletion.
        val edited = plain.editedCopy()
        val current = libraryOf(renamed, edited)
        var journal = deleted
        repeat(2) {
            journal = journal.reconcileDependencies(current, confirmed).reconciled(current, confirmed, 2.0)
            assertTrue(journal.conflictDependencies.isEmpty())
            assertEquals(plain.copy.x, journal.entry(plain.copy.id)!!.desired.x)
        }
    }

    @Test
    fun onlyACopyThatNeverReachedTheLibraryIsOwed() {
        val journal = stagedSecure()
        val hash = sealed.envelopeHash()
        assertTrue(journal.hasFrozenConflictPrerequisitesAwaitingPrimaryCheck)
        assertEquals(setOf(sealed.id), journal.activeConflictPrerequisiteCopyIds)
        val owed = journal.conflictPrerequisiteRecovery({ true })
        assertEquals(listOf(secure.source), owed.sources)
        assertEquals(listOf(sealed), owed.evidence)
        assertEquals(setOf(sealed.id), owed.expectedAbsentIds)
        assertTrue(owed.heldIntents.isEmpty())

        assertTrue(journal.conflictPrerequisiteRecovery({ it != sealed.id }).isEmpty, "present in the library")
        assertTrue(journal.conflictPrerequisiteRecovery({ true }, mapOf(sealed.id to hash)).isEmpty, "installed, then deleted")
        assertFalse(
            journal.conflictPrerequisiteRecovery({ true }, mapOf(sealed.id to sealedCopy(secure, "nonce-2").envelopeHash())).isEmpty,
            "a receipt for another sealing proves nothing",
        )
        val accepted = journal.reconcileDependencies(libraryOf(secure.source), established.confirming(sealed, "copy"))
        assertTrue(accepted.conflictPrerequisiteRecovery({ true }).isEmpty)
        assertFalse(accepted.hasFrozenConflictPrerequisitesAwaitingPrimaryCheck)

        val later = sealed.at(Hlc.of(900, 0, DEVICE_B))
        val held = journal.holdPostPrerequisiteCopyIntents(listOf(later))
        assertEquals(mapOf(sealed.id to later), held.conflictPrerequisiteRecovery({ true }).heldIntents)
        val deleted = journal.holdPostPrerequisiteCopyIntents(listOf(sealed.tombstoned(Hlc.of(900, 0, DEVICE_B), DEVICE_B)))
        assertTrue(deleted.conflictPrerequisiteRecovery({ true }).isEmpty, "not resurrected to be deleted again")
    }

    /** Both `installedReceiptAbsenceTombstoneAdvancesPastFarFuture…` tests. */
    @Test
    fun installedReceiptAbsenceTombstoneAdvancesPastFarFutureConfirmedValue() {
        val farC1 = sealed.at(Hlc.of(9_000_000_000_000, 17, DEVICE_B))
        val farTombstone = sealed.tombstoned(Hlc.of(9_000_000_000_001, 23, DEVICE_B), DEVICE_B)
        val receipts = mapOf(sealed.id to sealed.envelopeHash())
        for (known in listOf(farC1, farTombstone)) {
            val journal = stagedSecure().reconcileInstalledConflictPrerequisiteAbsence(
                emptyMap(), receipts, established.confirming(known, "far-future"), DEVICE_A, time(1.0),
            )
            val tombstone = journal.entry(sealed.id)!!.desired
            assertTrue(tombstone.deleted && tombstone.secure)
            assertTrue(tombstone.hlc > known.hlc)
            assertEquals(DEVICE_A, tombstone.origin)
            assertEquals(mapOf(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY to JsonValue.of(SecureConflict.VAULT_KID)), tombstone.x)
            assertSame(
                journal,
                journal.reconcileInstalledConflictPrerequisiteAbsence(emptyMap(), receipts, established, DEVICE_A, time(2.0)),
            )
        }
        val staged = stagedSecure()
        fun check(current: Map<UUID, SyncEnvelope>, hashes: Map<UUID, String>) =
            staged.reconcileInstalledConflictPrerequisiteAbsence(current, hashes, established, DEVICE_A, time(1.0))
        assertSame(staged, check(libraryOf(sealed), receipts), "still installed")
        assertSame(staged, check(emptyMap(), emptyMap()), "never installed")
        assertSame(staged, check(emptyMap(), mapOf(sealed.id to "0".repeat(64))), "another sealing was installed")
        assertFailsWith<MergeFailure.MalformedContentConflict> { check(libraryOf(plainEnvelope(sealed.id, 1, DEVICE_A, "unrelated")), receipts) }
    }

    @Test
    fun aResetWaitsForCopiesThatAreNotSealedYet() {
        val staged = SyncJournal.EMPTY.stageConflictDependency(secure.source)
        val current = libraryOf(secure.source)
        assertFailsWith<MergeFailure.MalformedContentConflict> { staged.prepareForAccountChange(current, established, DEVICE_B, time(1.0)) }
        assertFailsWith<MergeFailure.MalformedContentConflict> {
            staged.prepareForNonDestructiveLibraryRecovery(current, established, DEVICE_B, time(1.0))
        }
        val ready = staged.recordConflictCopyEvidence(listOf(sealed)).prepareForAccountChange(current, established, DEVICE_B, time(1.0))
        assertEquals(listOf(sealed), ready.pending(established))
    }

    @Test
    fun forgettingTheVaultDropsSecureEdgesAndCarriersButKeepsNewerFormats() {
        val key = "contentConflict.v2." + "e".repeat(64)
        val carried = plain.source.copy(x = mapOf(secure.variant.extensionKey to secure.carrier, key to JsonValue.of("opaque"), "other" to JsonValue.of(1)))
        val journal = SyncJournal(
            mapOf(carried.id to Entry(carried, Offered(carried, 1, version("v")), 1)),
            stagedSecure().stageConflictDependency(PlainConflict(id(5)).source, listOf(PlainConflict(id(5)).copy)).conflictDependencies,
        ).forgetSecureIntent()
        val entry = journal.entry(carried.id)!!
        assertEquals(setOf(key, "other"), entry.desired.x.keys)
        assertEquals(setOf(key, "other"), entry.offered!!.envelope.x.keys)
        assertEquals(version("v"), entry.offered!!.recordVersion)
        assertEquals(setOf(id(5)), journal.conflictDependencies.keys, "an ordinary edge stays")
        assertTrue(journal.forgetSecureIntent(setOf(PlainConflict(id(5)).copy.id)).conflictDependencies.isEmpty())
    }

    /** A record with an unresolved losing body and no edge is not deleted by its absence. */
    @Test
    fun deletionIsHeldWhileAnUnfiledLosingBodyHasNoEdge() {
        val confirmed = established.confirming(secure.source, "v1")
        val held = SyncJournal.EMPTY.reconciled(emptyMap(), confirmed, 1.0)
        assertTrue(held.isEmpty, "the live value stays desired, and it is what the base has")
        val ordered = stagedSecure().reconciled(emptyMap(), confirmed, 1.0)
        assertTrue(ordered.entry(secure.sourceId)!!.desired.deleted, "with an edge the body is safe and the deletion is intent")
        assertEquals(listOf(sealed), ordered.pending(confirmed))
    }
}
