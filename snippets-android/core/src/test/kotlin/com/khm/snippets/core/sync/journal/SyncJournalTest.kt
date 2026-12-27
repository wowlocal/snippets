package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.merge.MergeFixtures.secureEnvelope
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal.Entry
import com.khm.snippets.core.sync.journal.SyncJournal.Offered
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `SyncJournalTests.swift`: the per-record outbox. Not ported: assertions on
 * `modifiedAt`, which this journal does not keep. The file tests are in
 * [SyncJournalFileTest] and [SyncJournalCodecTest].
 */
class SyncJournalTest {

    private val device = DEVICE_A

    private fun envelope(id: UUID, revision: Long, content: String = "body", name: String = "name", device: String = this.device) =
        plainEnvelope(id, revision, device, content, name = name, keyword = name)

    private fun SyncJournal.reconciled(
        current: Map<UUID, SyncEnvelope>,
        confirmed: SyncBase = SyncBase.EMPTY,
        at: Double = 10.0,
        deletions: Set<UUID> = emptySet(),
    ) = reconcile(current, confirmed, device, time(at), deletions)

    private fun SyncJournal.offered(confirmed: SyncBase = SyncBase.EMPTY) = markOffered(pending(confirmed), confirmed)

    // Offered snapshot versus desired intent

    @Test
    fun offeredSnapshotIsFrozenAcrossNewerEditAndRestartUntilAcknowledged() {
        val created = envelope(id(1), 100, "offered body")
        val edited = envelope(id(1), 200, "new desired body")
        var journal = SyncJournal.EMPTY.reconciled(libraryOf(created))
        val first = journal.entry(id(1))!!
        assertEquals(created, first.desired)
        assertNull(first.offered)
        assertEquals(listOf(created), journal.pending(SyncBase.EMPTY))

        journal = journal.offered()
        val frozen = journal.entry(id(1))!!.offered!!
        assertEquals(Offered(created, first.generation), frozen)

        journal = journal.reconciled(libraryOf(edited), at = 20.0)
        val entry = journal.entry(id(1))!!
        assertEquals(edited, entry.desired)
        assertTrue(entry.generation > frozen.generation)
        assertEquals(frozen, entry.offered, "a local edit must not rewrite bytes whose ACK is still ambiguous")
        assertEquals(listOf(created), journal.pending(SyncBase.EMPTY), "a retry repeats the offer, it does not leap to newer intent")

        val next = restarted(journal)
        assertEquals(frozen, next.entry(id(1))!!.offered)
        assertEquals(listOf(created), next.pending(SyncBase.EMPTY))
        assertEquals(created, next.projectionKnowledge(SyncBase.EMPTY).envelope(id(1)), "projection knows what may have committed")
    }

    /** `generationAndModificationTimeChangeOnlyWhenDesiredChanges`. */
    @Test
    fun generationChangesOnlyWhenDesiredChanges() {
        val initial = SyncJournal.EMPTY.reconciled(libraryOf(envelope(id(2), 100, "one")))
        val unchanged = initial.reconciled(libraryOf(envelope(id(2), 100, "one")), at = 20.0)
        assertSame(initial, unchanged, "a reconcile that changes nothing returns the same journal")
        val changed = unchanged.reconciled(libraryOf(envelope(id(2), 200, "two")), at = 30.0)
        assertEquals(initial.entry(id(2))!!.generation + 1, changed.entry(id(2))!!.generation)
    }

    @Test
    fun theLastGenerationSaturates() {
        val journal = SyncJournal(mapOf(id(2) to Entry(envelope(id(2), 100), null, Long.MAX_VALUE)))
        assertEquals(Long.MAX_VALUE, journal.reconciled(libraryOf(envelope(id(2), 200, "two"))).entry(id(2))!!.generation)
    }

    // Reviewed recovery

    private fun review(envelopes: Map<UUID, SyncEnvelope>, prior: Map<UUID, SyncEnvelope>? = null) = SyncBase(
        envelopes = envelopes, journalEstablished = true, requiresNonDestructiveLibraryMerge = true,
        nonDestructiveMergeMode = SyncBase.NonDestructiveMergeMode.REVIEWED_LOCAL_SNAPSHOT, preRecoveryConfirmedEnvelopes = prior,
    )

    @Test
    fun reviewedPrimaryExistenceSurvivesRestartAndMakesLaterAbsenceADeletion() {
        val reviewed = envelope(id(20), 100, "reviewed")
        val journal = restarted(SyncJournal.EMPTY.reconciled(libraryOf(reviewed)).markReviewedLocalSnapshot(listOf(reviewed)))
        assertTrue(journal.entry(id(20))!!.reviewedLocalExistence)
        assertEquals(reviewed, journal.entry(id(20))!!.reviewedLocalAncestor)

        val entry = journal.reconciled(emptyMap(), at = 20.0).entry(id(20))!!
        assertTrue(entry.desired.deleted)
        assertTrue(entry.reviewedLocalExistence)
        assertEquals(reviewed, entry.reviewedLocalAncestor)
    }

    @Test
    fun aSecondExplicitRecoverySupersedesTheOlderReviewedAncestor() {
        val first = envelope(id(22), 100, "first review")
        val second = envelope(id(22), 200, "second review")
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(first)).replaceReviewedLocalSnapshot(listOf(first))
            .reconcileAfterReviewedLocalSnapshot(emptyMap(), review(libraryOf(second)), device, time(20.0))
        assertTrue(journal.entry(id(22))!!.desired.deleted)
        assertEquals(second, journal.entry(id(22))!!.reviewedLocalAncestor)
    }

    @Test
    fun aSecondReviewOfTheSameSnapshotGetsANewAuthorityEpoch() {
        val later = envelope(id(24), 100, "created after first review")
        val first = review(emptyMap())
        var journal = SyncJournal.EMPTY.reconciled(libraryOf(later))
            .reconcileAfterReviewedLocalSnapshot(emptyMap(), first, device, time(20.0))
            // The journal-only row was then written to the library under the first review.
            .markReviewedLocalSnapshot(listOf(later))
        assertTrue(journal.entry(id(24))!!.reviewedLocalSnapshotKnown)

        val second = review(emptyMap())
        assertNotEquals(first.nonDestructiveReviewFingerprint(), second.nonDestructiveReviewFingerprint())
        journal = journal.reconcileAfterReviewedLocalSnapshot(emptyMap(), second, device, time(30.0))
        val survivor = journal.entry(id(24))!!
        assertFalse(survivor.desired.deleted, "the identical partial backup must not delete a row from after the first review")
        assertFalse(survivor.reviewedLocalSnapshotKnown, "its absence is unknown again in the new epoch")
    }

    /** One review: the reviewed state and the older ancestor are kept apart, and a repair knows absences. */
    @Test
    fun aRepairRecordsReviewedAbsenceAndTheOlderAncestor() {
        val confirmedOld = envelope(id(1), 100, "confirmed")
        val reviewedNow = envelope(id(1), 200, "reviewed")
        val gone = envelope(id(2), 100, "was confirmed, gone at the review")
        val repair = review(libraryOf(reviewedNow), prior = libraryOf(confirmedOld, gone))
        val journal = SyncJournal.EMPTY.reconcileAfterReviewedLocalSnapshot(libraryOf(reviewedNow), repair, device, time(20.0))
        assertEquals(repair.nonDestructiveReviewFingerprint(), journal.reviewedRecoveryFingerprint)
        journal.entry(id(1))!!.let {
            assertEquals(reviewedNow, it.reviewedLocalAncestor)
            assertEquals(confirmedOld, it.preReviewMergeAncestor)
        }
        journal.entry(id(2))!!.let {
            assertTrue(it.desired.deleted, "absent from an intact library: deleted before the review")
            assertTrue(it.reviewedLocalSnapshotKnown)
            assertNull(it.reviewedLocalAncestor)
            assertEquals(gone, it.preReviewMergeAncestor)
        }
        // A crash retry of the same review, after a later deletion, keeps the first facts.
        val retried = restarted(journal).reconcileAfterReviewedLocalSnapshot(emptyMap(), repair, device, time(30.0))
        assertTrue(retried.entry(id(1))!!.desired.deleted)
        assertEquals(reviewedNow, retried.entry(id(1))!!.reviewedLocalAncestor)
        assertSame(journal, journal.reconcileAfterReviewedLocalSnapshot(emptyMap(), SyncBase.EMPTY, device, time(30.0)), "no fence")
    }

    @Test
    fun accountChangeDropsReviewedAncestorAuthority() {
        val reviewed = envelope(id(23), 100, "old account")
        val old = baseOf(reviewed)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(reviewed)).replaceReviewedLocalSnapshot(listOf(reviewed))
            .reconciled(emptyMap(), old, at = 15.0)
        assertTrue(journal.entry(id(23))!!.desired.deleted)
        val moved = journal.prepareForAccountChange(emptyMap(), old, device, time(20.0))
        assertTrue(moved.entry(id(23))!!.desired.deleted)
        assertNull(moved.entry(id(23))!!.reviewedLocalAncestor)
    }

    /** `reviewedResetCapturesUnjournaledLiveAndDeletedLocalState` (SyncAccountBindingTests), the journal's part. */
    @Test
    fun accountChangeCapturesUnjournaledStateAndForgetsOffers() {
        val live = envelope(id(1), 100, "confirmed and unchanged")
        val deleted = envelope(id(2), 100, "deleted while sync was off")
        val offeredThenEdited = envelope(id(3), 100, "offered")
        val old = baseOf(live, deleted)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(live, deleted, offeredThenEdited), old).offered(old)
        val moved = journal.prepareForAccountChange(libraryOf(live, offeredThenEdited), old, device, time(20.0))
        assertEquals(live, moved.entry(id(1))!!.desired)
        assertTrue(moved.entry(id(2))!!.desired.deleted)
        assertTrue(moved.entries.values.all { it.offered == null })
        assertEquals(listOf(id(1), id(2), id(3)), moved.pending(SyncBase.EMPTY).map { it.id }, "everything is published again")
    }

    @Test
    fun aRecoveredLibraryNeverTurnsAbsenceIntoDeletion() {
        val kept = envelope(id(1), 100, "in the recovered file")
        val confirmedOnly = envelope(id(2), 100, "confirmed, missing from the recovered file")
        val journalOnly = envelope(id(3), 100, "never confirmed, missing from the recovered file")
        val tombstone = SyncEnvelope.tombstone(id(4), false, Hlc.of(500, 0, device), device)
        val old = baseOf(kept, confirmedOnly)
        val before = SyncJournal(listOf(journalOnly, tombstone).associate { it.id to Entry(it, Offered(it, 1), 1) })
        val recovered = before.prepareForNonDestructiveLibraryRecovery(libraryOf(kept), old, device, time(20.0))
        assertEquals(setOf(id(1), id(3), id(4)), recovered.entries.keys)
        assertEquals(journalOnly, recovered.entry(id(3))!!.desired)
        assertEquals(tombstone, recovered.entry(id(4))!!.desired, "a deletion that was already intent stays one")
        assertTrue(recovered.entries.values.all { it.offered == null })
    }

    // The ancestor of a merge

    @Test
    fun anEchoOfTheOfferIsTheAncestorAndTheBaseIsOtherwise() {
        val confirmedValue = envelope(id(1), 100, "confirmed")
        val offered = envelope(id(1), 200, "offered")
        val remote = envelope(id(1), 300, "someone else's", device = DEVICE_B)
        val confirmed = baseOf(confirmedValue)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(offered), confirmed).offered(confirmed)
        assertEquals(offered, journal.mergeAncestor(offered, confirmed))
        assertEquals(confirmedValue, journal.mergeAncestor(remote, confirmed))
        assertEquals(offered, SyncJournal.EMPTY.mergeAncestor(offered, confirmed, offeredThisRound = offered))
        assertNull(SyncJournal.EMPTY.mergeAncestor(remote, SyncBase.EMPTY))
    }

    @Test
    fun reviewFactsStandInForAnEmptiedBase() {
        val old = envelope(id(1), 100, "confirmed before the repair")
        val offered = envelope(id(1), 200, "offered before the repair")
        val latest = envelope(id(1), 300, "in the library at the repair")
        val remote = envelope(id(1), 250, "someone else's", device = DEVICE_B)
        val before = SyncJournal.EMPTY.reconciled(libraryOf(offered), baseOf(old)).offered(baseOf(old))
        val repair = review(libraryOf(latest), prior = libraryOf(old))
        val journal = before.reconcileAfterReviewedLocalSnapshot(libraryOf(latest), repair, device, time(20.0))
        val entry = journal.entry(id(1))!!
        assertEquals(old, entry.preReviewMergeAncestor)
        assertEquals(offered, entry.preReviewOffer)
        assertEquals(journal, restarted(journal))
        assertEquals(offered, journal.mergeAncestor(offered, SyncBase.EMPTY), "it arrived: later changes are changes to it")
        assertEquals(old, journal.mergeAncestor(old, SyncBase.EMPTY), "it did not: the edit is still an edit")
        assertEquals(old, journal.mergeAncestor(remote, SyncBase.EMPTY))
        assertEquals(remote, journal.mergeAncestor(latest, baseOf(remote)), "agreed again since")

        // Without an older ancestor, the reviewed value is one only for a remote that is the same. Swift
        // takes it for any remote once the record has changed since, and so lets an older body replace this one.
        val recovered = SyncJournal.EMPTY.reconcileAfterReviewedLocalSnapshot(libraryOf(latest), review(libraryOf(latest)), device, time(20.0))
        assertNull(recovered.mergeAncestor(remote, SyncBase.EMPTY))
        val deleted = recovered.reconciled(emptyMap(), at = 30.0)
        assertNull(deleted.mergeAncestor(remote, SyncBase.EMPTY))
        assertEquals(latest, deleted.mergeAncestor(latest, SyncBase.EMPTY))
    }

    /** The device that made the later version may have a clock that is behind. */
    @Test
    fun aSeenVersionIsTheAncestorUntilTheBaseHasMovedWhateverTheClocksSay() {
        val one = envelope(id(1), 100, "one")
        val two = envelope(id(1), 200, "two", device = DEVICE_B)
        val mine = envelope(id(1), 300, "mine")
        val three = envelope(id(1), 150, "three", device = DEVICE_B)
        val arriving = SyncJournal.EMPTY.expectingArrivals(listOf(two))
        val noted = arriving.notingChangedArrivals(libraryOf(mine), libraryOf(two), baseOf(one), device, time(20.0))
        assertEquals(noted, restarted(noted))
        assertTrue(noted.arrivals.isEmpty())
        assertEquals(mine, noted.entry(id(1))!!.desired)
        assertEquals(two, noted.mergeAncestor(two, baseOf(one)))
        assertEquals(two, noted.mergeAncestor(three, baseOf(one)))
        assertEquals(three, noted.mergeAncestor(three, baseOf(three)), "taking two for it would replace mine with three")
        assertNull(noted.reconciled(libraryOf(mine), baseOf(three)).entry(id(1))!!.seen)

        val unseen = arriving.notingChangedArrivals(libraryOf(mine), libraryOf(one), baseOf(one), device, time(20.0))
        assertEquals(arriving, unseen, "it never got to the library")
    }

    /** Both empty the base, and with it the proof that the user had "two" in front of them. */
    @Test
    fun aSeenVersionStaysTheAncestorWhenTheBaseIsEmptied() {
        val one = envelope(id(1), 100, "one")
        val two = envelope(id(1), 200, "two", device = DEVICE_B)
        val mine = envelope(id(1), 300, "mine")
        val noted = SyncJournal.EMPTY.expectingArrivals(listOf(two))
            .notingChangedArrivals(libraryOf(mine), libraryOf(two), baseOf(one), device, time(20.0))
        val reset = noted.prepareForSchedulerReset(libraryOf(mine), baseOf(one), device, time(30.0), isRemoteCurrent = true)
        val staged = noted.stageConfirmedForTransportRekey(baseOf(one))
        for ((label, journal) in listOf("scheduler reset" to reset, "transport rekey" to staged)) {
            assertEquals(two, journal.entry(id(1))!!.preReviewMergeAncestor, label)
            assertEquals(two, journal.mergeAncestor(two, SyncBase.EMPTY), label)
        }
    }

    /** The base had no time to record "two", so only the arrival says that the backend has it, and that a deletion of it was meant. */
    @Test
    fun anArrivalStaysKnownUnderAnotherTransportKey() {
        val two = envelope(id(1), 200, "two", device = DEVICE_B)
        val arrived = SyncJournal.EMPTY.expectingArrivals(listOf(two)).reconciled(libraryOf(two), SyncBase.EMPTY)
        val rekeyed = arrived.prepareForTransportRekey(libraryOf(two), SyncBase.EMPTY).reconciled(libraryOf(two), SyncBase.EMPTY)
        val deletion = two.tombstoned(Hlc.of(300, 0, DEVICE_B), DEVICE_B)
        assertEquals(two, rekeyed.mergeAncestor(deletion, SyncBase.EMPTY))
    }

    /** With an empty base, "nothing was confirmed" would match, and the older copy would count as a change to "two". */
    @Test
    fun aRecoveredLibraryKnowsNothingOfWhatWasSeen() {
        val two = envelope(id(1), 200, "two", device = DEVICE_B)
        val older = envelope(id(1), 100, "older")
        val noted = SyncJournal.EMPTY.expectingArrivals(listOf(two))
            .notingChangedArrivals(libraryOf(envelope(id(1), 300, "mine")), libraryOf(two), SyncBase.EMPTY, device, time(20.0))
        assertEquals(two, noted.mergeAncestor(two, SyncBase.EMPTY))
        val recovered = noted.prepareForNonDestructiveLibraryRecovery(libraryOf(older), SyncBase.EMPTY, device, time(30.0))
        assertNull(recovered.mergeAncestor(two, SyncBase.EMPTY))
    }

    @Test
    fun aDeletionThatWasTakenBackIsTheAncestorOfWhatNobodyHereHasSeen() {
        val known = envelope(id(1), 100, "confirmed")
        val remote = envelope(id(1), 20_000, "someone else's", device = DEVICE_B)
        val confirmed = baseOf(known)
        val deleted = SyncJournal.EMPTY.reconciled(emptyMap(), confirmed).offered(confirmed)
        val tombstone = deleted.entry(id(1))!!.offered!!.envelope
        assertTrue(tombstone.deleted)
        assertEquals(known, deleted.mergeAncestor(remote, confirmed), "still wanted")

        val restored = deleted.reconciled(libraryOf(known), confirmed)
        assertEquals(tombstone, restored.mergeAncestor(remote, confirmed))
        assertEquals(known, restored.reject(listOf(id(1))).mergeAncestor(remote, confirmed), "it is settled")
        assertEquals(known, restored.mergeAncestor(known, confirmed), "the deletion never arrived")
    }

    @Test
    fun anUnansweredOfferIsTheAncestorOfABodyItWouldReplace() {
        val known = envelope(id(1), 100, "confirmed")
        val confirmed = baseOf(known)
        val offer = envelope(id(1), 200, "offered")
        val remote = envelope(id(1), 300, "someone else's", device = DEVICE_B)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(offer), confirmed).offered(confirmed)
        fun ancestor(local: SyncEnvelope) = journal.mergeAncestor(remote, confirmed, local = local)
        assertEquals(known, ancestor(offer), "it may not have arrived: then the offer is the edit")
        assertEquals(offer, ancestor(known), "it may have arrived: then the body here is the edit")
        assertEquals(offer, ancestor(envelope(id(1), 250, "confirmed", name = "renamed")), "the name does not matter")
        assertEquals(known, ancestor(envelope(id(1), 250, "another")), "a third body is an edit of either")
        val since = baseOf(known).recordingConfirmed(known, version("a later generation"))
        assertEquals(known, journal.mergeAncestor(remote, since, local = known), "an offer for an earlier generation cannot arrive")
    }

    // What is being applied

    @Test
    fun anArrivalIsNotAnEditUntilItIsChanged() {
        val old = envelope(id(1), 100, "old")
        val new = envelope(id(1), 200, "new", device = DEVICE_B)
        val gone = SyncEnvelope.tombstone(id(2), secure = false, hlc = Hlc.of(200, 0, DEVICE_B), origin = DEVICE_B)
        val confirmed = baseOf(old)
        val remote = envelope(id(1), 300, "newer still", device = DEVICE_B)
        val journal = restarted(SyncJournal.EMPTY.expectingArrivals(listOf(new, gone)))
        assertEquals(setOf(id(1)), journal.arrivals.keys, "a deletion leaves nothing behind")
        assertFalse(journal.isEmpty)
        assertEquals(new, journal.projectionKnowledge(confirmed).envelope(id(1)))
        assertEquals(new, journal.reconciled(libraryOf(new), confirmed).mergeAncestor(remote, confirmed), "applied, and untouched")
        val raised = journal.reconciled(libraryOf(new), baseOf(SyncEnvelope.tombstone(id(1), secure = false, hlc = Hlc.of(400, 0, device), origin = device)))
        assertEquals(new, raised.entry(id(1))!!.desired, "no new version, also above a deletion that is confirmed")
        assertEquals(new, raised.mergeAncestor(remote, confirmed))
        val edited = envelope(id(1), 250, "edited")
        assertEquals(old, journal.reconciled(libraryOf(edited), confirmed).mergeAncestor(remote, confirmed), "a real edit")
        val removed = journal.reconciled(emptyMap(), confirmed)
        assertTrue(removed.arrivals.isEmpty(), "the user deleted it, or it never got into the library")
        assertEquals(old, removed.reconciled(libraryOf(new), confirmed).mergeAncestor(remote, confirmed), "and put back is a change")
        assertEquals(old, journal.mergeAncestor(remote, confirmed), "not applied")
        val both = journal.expectingArrivals(listOf(envelope(id(3), 100)))
        assertEquals(setOf(id(1), id(3)), both.arrivals.keys, "the first is not recorded yet")
        assertEquals(setOf(id(3)), both.settlingArrivals(setOf(id(1), id(2))).arrivals.keys)
        val deleted = SyncEnvelope.tombstone(id(1), secure = false, hlc = Hlc.of(500, 0, DEVICE_B), origin = DEVICE_B)
        assertEquals(setOf(id(3)), both.expectingArrivals(listOf(deleted)).arrivals.keys, "it is gone")
        assertTrue(journal.settlingArrivals().isEmpty)

        // The checkpoint is thrown away before it could record the arrival.
        val reset = journal.reconciled(libraryOf(new), confirmed).prepareForSchedulerReset(libraryOf(new), confirmed, device, time(20.0), isRemoteCurrent = true)
        assertEquals(new, reset.mergeAncestor(remote, SyncBase.EMPTY))
        val repaired = journal.reconciled(libraryOf(new), confirmed)
            .reconcileAfterReviewedLocalSnapshot(libraryOf(new), review(libraryOf(new)), device, time(20.0))
        assertEquals(new, repaired.mergeAncestor(remote, SyncBase.EMPTY))
        assertSame(SyncJournal.EMPTY, SyncJournal.EMPTY.settlingArrivals())
    }

    // Conflict copies other devices know about

    @Test
    fun aCopyTheLibraryRemembersHasReachedIt() {
        val conflict = PlainConflict()
        val staged = SyncJournal.EMPTY.stageConflictDependency(conflict.source, listOf(conflict.copy))
        fun reached(journal: SyncJournal) = journal.dependency(conflict.source.id)!!.requirements.values.single().hasReachedLibrary
        assertFalse(reached(staged))
        assertSame(staged, staged.notingCopiesInLibrary(setOf(conflict.source.id)))
        assertTrue(reached(restarted(staged.notingCopiesInLibrary(setOf(conflict.copy.id)))))
    }

    @Test
    fun theSealAnotherDevicePublishedIsTakenOver() {
        val conflict = SecureConflict()
        val mine = sealedCopy(conflict, "nonce-1")
        val theirs = sealedCopy(conflict, "nonce-2")
        assertNotEquals(mine.envelopeHash(), theirs.envelopeHash())
        val journal = SyncJournal.EMPTY.stageConflictDependency(conflict.source).recordConflictCopyEvidence(listOf(mine)).offered()
        fun requirement(journal: SyncJournal) = journal.dependency(conflict.source.id)!!.requirements.values.single()
        val adopted = requirement(journal.adoptingPublishedCopies(mapOf(theirs.id to theirs)))
        assertEquals(theirs, adopted.snapshot)
        assertNull(adopted.offered, "the old seal cannot land any more")
        val renamed = SyncEnvelope(
            id = theirs.id, hlc = theirs.hlc, origin = theirs.origin, secure = true, deleted = false,
            fields = theirs.fields!!.copy(name = "renamed there"), x = theirs.x, schemaVersion = theirs.schemaVersion,
        )
        assertSame(journal, journal.adoptingPublishedCopies(mapOf(theirs.id to renamed)), "an edit is not a seal")
        assertSame(journal, journal.adoptingPublishedCopies(mapOf(mine.id to mine)))
    }

    // A thrown away checkpoint

    @Test
    fun aSchedulerResetKeepsWhatWasConfirmedAsTheAncestor() {
        val known = envelope(id(1), 100, "confirmed")
        val unsent = envelope(id(2), 100, "confirmed, deleted here")
        val edited = envelope(id(1), 200, "edited here")
        val confirmed = baseOf(known, unsent)
        val before = SyncJournal.EMPTY.reconciled(libraryOf(edited), confirmed)
        val remote = envelope(id(1), 300, "someone else's", device = DEVICE_B)

        val current = restarted(before.prepareForSchedulerReset(libraryOf(edited), confirmed, device, time(20.0), isRemoteCurrent = true))
        assertTrue(current.entry(id(2))!!.desired.deleted, "the deletion is still wanted")
        assertEquals(known, current.mergeAncestor(remote, SyncBase.EMPTY))
        assertEquals(unsent, current.mergeAncestor(unsent, SyncBase.EMPTY))
        val repeated = current.prepareForSchedulerReset(libraryOf(edited), SyncBase.EMPTY, device, time(30.0), isRemoteCurrent = true)
        assertEquals(known, repeated.mergeAncestor(remote, SyncBase.EMPTY), "a crash between the two files")

        val restored = before.prepareForSchedulerReset(libraryOf(edited), confirmed, device, time(20.0), isRemoteCurrent = false)
        assertEquals(known, restored.mergeAncestor(known, SyncBase.EMPTY))
        assertNull(restored.mergeAncestor(remote, SyncBase.EMPTY), "it may be older than what was confirmed")
    }

    // Deletes after an ambiguous commit

    @Test
    fun deleteAfterLostCreateAckIsDerivedFromOfferedEvenWithNoConfirmedBase() {
        val created = envelope(id(10), 100, "short lived")
        var journal = SyncJournal.EMPTY.reconciled(libraryOf(created)).offered()
        val offered = journal.entry(id(10))!!.offered!!
        journal = journal.reconciled(emptyMap(), at = 20.0)
        val deleted = journal.entry(id(10))!!
        assertEquals(offered, deleted.offered)
        assertTrue(deleted.desired.deleted)
        assertNull(deleted.desired.fields)
        assertTrue(deleted.desired.hlc > created.hlc)
        assertTrue(deleted.generation > offered.generation)

        val confirmed = baseOf(offered.envelope)
        journal = journal.acknowledge(listOf(id(10)), confirmed)
        assertNull(journal.entry(id(10))!!.offered)
        assertEquals(listOf(deleted.desired), journal.pending(confirmed))
    }

    @Test
    fun secureDeleteAfterLostUpdateAckKeepsVaultScopeButNoBody() {
        val offered = secureEnvelope(
            id(11), 500, device, sealed = "body that must not survive", contentHash = "keyed-content-hash", vaultKid = "vault-one",
            x = mapOf("futureMetadata" to JsonValue.of("must not enter a tombstone")),
        )
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(offered)).offered().reconciled(emptyMap(), at = 20.0)
        val tombstone = journal.entry(id(11))!!.desired
        assertEquals(offered, journal.entry(id(11))!!.offered!!.envelope)
        assertTrue(tombstone.deleted && tombstone.secure)
        assertNull(tombstone.fields)
        assertNull(tombstone.contentHash)
        assertTrue(tombstone.hlc > offered.hlc)
        assertEquals(mapOf(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY to JsonValue.of("vault-one")), tombstone.x)
        val encoded = String(tombstone.canonicalBytes())
        for (secret in listOf("must not survive", "keyed-content-hash", "futureMetadata")) assertFalse(secret in encoded)
    }

    @Test
    fun freshInstallDoesNotInventTombstonesForUnknownRemoteRecords() {
        assertSame(SyncJournal.EMPTY, SyncJournal.EMPTY.reconciled(emptyMap()))
        assertTrue(SyncJournal.EMPTY.pending(SyncBase.EMPTY).isEmpty())
        assertNull(SyncJournal.EMPTY.projectionKnowledge(SyncBase.EMPTY).envelope(id(12)))
    }

    @Test
    fun unofferedCreateThenDeleteWithNoBaseCollapsesToNoRemoteOperation() {
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(envelope(id(13), 100))).reconciled(emptyMap(), at = 20.0)
        assertTrue(journal.isEmpty)
        assertTrue(journal.pending(SyncBase.EMPTY).isEmpty())
    }

    @Test
    fun repeatedReconcileKeepsOneDeletionEvent() {
        val confirmed = baseOf(envelope(id(14), 100))
        val once = SyncJournal.EMPTY.reconciled(emptyMap(), confirmed, at = 20.0)
        assertSame(once, once.reconciled(emptyMap(), confirmed, at = 99.0))
        assertEquals(Hlc.of(20_000, 1, device), once.entry(id(14))!!.desired.hlc, "the first clock of a fresh generator has counter 1")
    }

    // ACK and rejection fences

    @Test
    fun acknowledgeRequiresExactConfirmedOfferAndKeepsNewerGenerationPending() {
        val offered = envelope(id(20), 100, "offered")
        val latest = envelope(id(20), 200, "latest")
        var journal = SyncJournal.EMPTY.reconciled(libraryOf(offered)).offered()
        val offer = journal.entry(id(20))!!.offered
        journal = journal.reconciled(libraryOf(latest), at = 20.0)
        val generation = journal.entry(id(20))!!.generation

        assertSame(journal, journal.acknowledge(listOf(id(20)), baseOf(latest)), "only the exact offered bytes are an ACK")
        assertEquals(offer, journal.entry(id(20))!!.offered)

        val exact = baseOf(offered)
        journal = journal.acknowledge(listOf(id(20)), exact)
        assertNull(journal.entry(id(20))!!.offered)
        assertEquals(latest, journal.entry(id(20))!!.desired)
        assertEquals(generation, journal.entry(id(20))!!.generation)
        assertEquals(listOf(latest), journal.pending(exact))

        journal = journal.offered(exact)
        val confirmed = exact.recording(latest)
        assertTrue(journal.acknowledge(listOf(id(20)), confirmed).isEmpty, "fully satisfied by the base")
    }

    @Test
    fun explicitRejectionDropsOldOfferAndImmediatelyExposesLatestDesired() {
        val offered = envelope(id(21), 100, "old offer")
        val latest = envelope(id(21), 200, "latest desired")
        var journal = SyncJournal.EMPTY.reconciled(libraryOf(offered)).offered().reconciled(libraryOf(latest), at = 20.0)
        assertEquals(listOf(offered), journal.pending(SyncBase.EMPTY))
        journal = journal.reject(listOf(id(21)))
        assertNull(journal.entry(id(21))!!.offered)
        assertEquals(listOf(latest), journal.pending(SyncBase.EMPTY))
    }

    /** The CAS part of `outgoingOfferCarriesAncestorVersionAndAcceptedVersionFencesJournalAck` (SyncRecordCASTests). */
    @Test
    fun anOfferKeepsTheVersionItWasMadeWith() {
        val ancestor = envelope(id(1), 100, "ancestor")
        val edited = envelope(id(1), 200, "edited")
        val confirmed = SyncBase.EMPTY.recordingConfirmed(ancestor, version("v1"))
        var journal = SyncJournal.EMPTY.reconciled(libraryOf(edited), confirmed).offered(confirmed)
        assertEquals(Offered(edited, 1, version("v1")), journal.offeredSnapshot(edited))
        val remote = confirmed.recordingConfirmed(envelope(id(1), 150, "remote", device = DEVICE_B), version("v2"))
        journal = restarted(journal).reconciled(libraryOf(edited), remote).offered(remote)
        assertEquals(version("v1"), journal.offeredSnapshot(edited)!!.recordVersion, "a retry must not borrow the fetched version")
        journal = journal.reject(listOf(id(1))).offered(remote)
        assertEquals(version("v2"), journal.offeredSnapshot(edited)!!.recordVersion)
        assertNull(journal.offeredSnapshot(ancestor))
    }

    /** `Restart` with the base durable and the journal not: reconcile finishes the acknowledgement. */
    @Test
    fun reconcileFinishesAnAcknowledgementTheCrashInterrupted() {
        val offered = envelope(id(1), 100, "offered")
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(offered)).offered()
        assertTrue(restarted(journal).reconciled(libraryOf(offered), baseOf(offered)).isEmpty)
        val edited = envelope(id(1), 200, "edited since")
        val entry = restarted(journal).reconciled(libraryOf(edited), baseOf(offered)).entry(id(1))!!
        assertNull(entry.offered)
        assertEquals(edited, entry.desired)
    }

    // Transport key change

    @Test
    fun transportRekeyStagesConfirmedSnapshotsWithoutReplacingJournalIntent() {
        val live = envelope(id(22), 100, "confirmed live")
        val tombstone = SyncEnvelope.tombstone(id(23), secure = false, hlc = Hlc.of(200, 0, device), origin = device)
        val beforeLostAck = envelope(id(27), 100, "confirmed before lost ACK")
        val lostAckOffer = envelope(id(27), 200, "already offered update")
        val lostAckDesired = envelope(id(27), 300, "newer intent after lost ACK")
        val beforeNewer = envelope(id(28), 100, "confirmed ancestor")
        val newer = envelope(id(28), 200, "newer unsent intent")
        val confirmed = baseOf(beforeLostAck).adoptingCursor(SyncCursor("41"), null).recordingConfirmed(
            listOf(live, tombstone, beforeNewer).map { SyncBase.Confirmation(it, version("before-rekey-${it.id}")) },
        )
        val before = SyncJournal(
            mapOf(id(27) to Entry(lostAckDesired, Offered(lostAckOffer, 7), 8), id(28) to Entry(newer, null, 5)),
        )
        val journal = before.stageConfirmedForTransportRekey(confirmed)
        // Swift stages the same offers, and forgets what was confirmed when the base is emptied.
        fun Entry.knowing(known: SyncEnvelope) = Entry(desired, offered, generation, known.takeUnless { it.deleted }, true, known)
        for (envelope in listOf(live, tombstone)) {
            assertEquals(
                Entry(envelope, Offered(envelope, 1, confirmed.recordVersion(envelope.id)), 1).knowing(envelope), journal.entry(envelope.id),
            )
        }
        assertEquals(before.entry(id(27))!!.knowing(beforeLostAck), journal.entry(id(27)), "the tentative ancestor of a lost ACK stays")
        assertEquals(
            Entry(newer, Offered(beforeNewer, 5, confirmed.recordVersion(id(28))), 5).knowing(beforeNewer), journal.entry(id(28)),
            "the confirmed ancestor is sealed again before the newer desired value",
        )
        val reset = SyncBase(recordVersions = confirmed.recordVersions)
        assertEquals(listOf(live, tombstone, lostAckOffer, beforeNewer), journal.pending(reset))
        assertEquals(journal, journal.stageConfirmedForTransportRekey(confirmed), "staging is idempotent")
    }

    @Test
    fun lostAckCreateThenDeleteSurvivesRekeyBaseReset() {
        val created = envelope(id(29), 100, "short lived")
        val before = SyncJournal.EMPTY.reconciled(libraryOf(created)).offered().reconciled(emptyMap(), at = 20.0)
        val tombstone = before.entry(id(29))!!.desired
        val journal = before.stageConfirmedForTransportRekey(SyncBase(cursor = SyncCursor("17")))
        assertEquals(before, journal)
        assertEquals(listOf(created), journal.pending(SyncBase.EMPTY))
        val confirmed = baseOf(created)
        assertEquals(listOf(tombstone), journal.acknowledge(listOf(id(29)), confirmed).pending(confirmed))
    }

    /** `metadataMissingProjectionRebasesFrozenMergedLocalOverStaleOffer`, with the projection's result written out. */
    @Test
    fun aRebasedLocalValueOutlivesTheStaleOfferItWasMadeBeside() {
        val stale = envelope(id(33), 200, "local body A", name = "ancestor name")
        val remote = envelope(id(33), 300, "ancestor body", name = "remote name B", device = DEVICE_B)
        val merged = envelope(id(33), 400, "local body A", name = "remote name B")
        val confirmed = baseOf(remote)
        var journal = SyncJournal(mapOf(id(33) to Entry(stale, Offered(stale, 1), 1)))
        assertEquals(stale, journal.projectionKnowledge(confirmed).envelope(id(33)), "the ambiguous offer overlays confirmed B")
        journal = journal.reconciled(libraryOf(merged), confirmed, at = 0.5)
        assertEquals(stale, journal.entry(id(33))!!.offered!!.envelope)
        assertEquals(merged, journal.entry(id(33))!!.desired)
        journal = journal.reject(listOf(id(33))).reconciled(libraryOf(merged), confirmed, at = 0.6)
        assertEquals(listOf(merged), journal.pending(confirmed))
    }

    @Test
    fun forgettingSecureIntentKeepsOrdinaryAndDemotedDesiredValues() {
        fun secure(id: UUID, content: String) = secureEnvelope(id, 100, device, sealed = content, contentHash = "h")
        val ordinary = envelope(id(25), 100, "ordinary desired")
        val demoted = envelope(id(26), 200, "ordinary after demotion")
        val before = SyncJournal.EMPTY
            .reconciled(libraryOf(secure(id(24), "secure"), ordinary, secure(id(26), "before demotion"))).offered()
            .reconciled(libraryOf(secure(id(24), "secure"), ordinary, demoted), at = 20.0)
        assertTrue(before.entry(id(26))!!.offered!!.envelope.secure)
        val after = before.forgetSecureIntent()
        assertNull(after.entry(id(24)))
        assertEquals(before.entry(id(25)), after.entry(id(25)))
        assertEquals(Entry(demoted, null, before.entry(id(26))!!.generation), after.entry(id(26)))
        assertEquals(after, after.forgetSecureIntent())
        assertNull(after.forgetSecureIntent(setOf(id(25))).entry(id(25)), "an id of the forgotten vault goes whatever it is now")
    }

    // Causal recreation

    @Test
    fun explicitUserDeletionMarksOnlyTheDurableTombstone() {
        val ancestor = envelope(id(29), 100, "ancestor")
        val deletion = SyncJournal.EMPTY.reconciled(emptyMap(), baseOf(ancestor), at = 1.0, deletions = setOf(id(29))).entry(id(29))!!.desired
        assertTrue(deletion.carriesUserInitiatedDeletion)
        assertEquals(setOf(ancestor.envelopeHash()), deletion.userInitiatedDeletionAncestorHashes)

        // Every live version the action may be removing is named, and an unasked deletion names none.
        val offered = envelope(id(29), 200, "offered")
        val desired = envelope(id(29), 300, "desired")
        val journal = SyncJournal(mapOf(id(29) to Entry(desired, Offered(offered, 1), 2)))
        val marked = journal.reconciled(emptyMap(), baseOf(ancestor), deletions = setOf(id(29))).entry(id(29))!!.desired
        assertEquals(listOf(ancestor, offered, desired).map { it.envelopeHash() }.toSet(), marked.userInitiatedDeletionAncestorHashes)
        assertFalse(journal.reconciled(emptyMap(), baseOf(ancestor)).entry(id(29))!!.desired.carriesUserInitiatedDeletion)
    }

    /** An intent noted before the library was read, for a record that read still shows alive, is not consumed. */
    @Test
    fun aDeletionIntentForALiveRecordDoesNothing() {
        val live = envelope(id(29), 100)
        assertTrue(SyncJournal.EMPTY.reconciled(libraryOf(live), baseOf(live), deletions = setOf(id(29))).isEmpty)
    }

    @Test
    fun recreateAfterConfirmedTombstoneGetsAClockAboveTheDelete() {
        val confirmed = baseOf(envelope(id(30), 100, "ancestor"))
        val deletion = SyncJournal.EMPTY.reconciled(emptyMap(), confirmed, at = 1.0).entry(id(30))!!.desired
        val restored = envelope(id(30), 100, "restored body", name = "restored")
        val recreation = SyncJournal.EMPTY.reconciled(libraryOf(restored), confirmed.recording(deletion), at = 1.0).entry(id(30))!!.desired
        assertFalse(recreation.deleted)
        assertEquals("restored body", bodyOf(recreation))
        assertTrue(recreation.hlc > deletion.hlc)
        assertEquals(device, recreation.origin)
    }

    @Test
    fun frozenRecreationRestampIsAFixedPointAcrossRepeatedReconcile() {
        val confirmed = baseOf(SyncEnvelope.tombstone(id(31), false, Hlc.of(500, 0, DEVICE_B), DEVICE_B))
        val frozen = envelope(id(31), 100, "frozen local bytes", name = "restored")
        val first = SyncJournal.EMPTY.reconciled(libraryOf(frozen), confirmed, at = 0.1)
        assertTrue(first.entry(id(31))!!.desired.hlc > Hlc.of(500, 0, DEVICE_B))
        for (at in listOf(0.2, 0.3)) assertSame(first, first.reconciled(libraryOf(frozen), confirmed, at = at))
    }

    @Test
    fun newerConfirmedEnvelopeReplacesOlderDesiredWithSamePayload() {
        val older = envelope(id(32), 100, "same payload", name = "same")
        val confirmedEnvelope = older.copy(hlc = Hlc.of(500, 0, DEVICE_B), origin = DEVICE_B)
        val confirmed = baseOf(confirmedEnvelope)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(older), at = 0.1).reconciled(libraryOf(confirmedEnvelope), confirmed, at = 0.2)
        assertTrue(journal.isEmpty, "exact current/confirmed B satisfies the intent; older A must not pin it")
        assertEquals(confirmedEnvelope, journal.projectionKnowledge(confirmed).envelope(id(32)))
    }

    /** `encodingIsDeterministicAndRoundTripsWithoutChangingIntent`, the part about order. */
    @Test
    fun mapAndBatchOrderNeverReachTheJournal() {
        val first = envelope(id(50), 100, "first")
        val second = envelope(id(51), 200, "second")
        val forward = SyncJournal.EMPTY.reconciled(linkedMapOf(first.id to first, second.id to second)).offered()
        var reverse = SyncJournal.EMPTY.reconciled(linkedMapOf(second.id to second, first.id to first))
        reverse = reverse.markOffered(reverse.pending(SyncBase.EMPTY).reversed())
        assertEquals(forward, reverse)
        assertEquals(listOf(first, second), forward.pending(SyncBase.EMPTY))
        assertEquals(String(SyncJournalCodec.encode(forward)), String(SyncJournalCodec.encode(reverse)))
    }

    /** Two spellings of one text are equal in Swift and are still two versions. */
    @Test
    fun aChangeOfNormalizationAloneIsAnEdit() {
        val composed = envelope(id(1), 100, name = "Caf\u00e9")
        val decomposed = envelope(id(1), 100, name = "Cafe\u0301")
        assertEquals(composed, decomposed)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(decomposed), baseOf(composed))
        assertNotNull(journal.entry(id(1)))
        assertEquals(device, journal.entry(id(1))!!.desired.origin)
    }

    @Test
    fun noOperationTouchesTheJournalItStartsFrom() {
        val value = envelope(id(1), 100)
        val journal = SyncJournal.EMPTY.reconciled(libraryOf(value))
        val bytes = String(SyncJournalCodec.encode(journal))
        journal.offered()
        journal.reconciled(emptyMap())
        journal.reconciled(libraryOf(envelope(id(1), 200), envelope(id(2), 100)))
        journal.prepareForAccountChange(emptyMap(), SyncBase.EMPTY, device, time(1.0))
        journal.forgetSecureIntent(setOf(id(1)))
        assertEquals(bytes, String(SyncJournalCodec.encode(journal)))
        assertTrue(SyncJournal.EMPTY.isEmpty)
    }
}
