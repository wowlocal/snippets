package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** What a review keeps of the offers that had no answer, whoever owned them. */
class UnansweredOfferReviewTest {
    private val conflict = PlainConflict()

    private fun SyncJournal.reviewed(confirmed: SyncBase, vararg library: SyncEnvelope): SyncJournal =
        restarted(prepareForSchedulerReset(libraryOf(*library), confirmed, DEVICE_B, time(1.0), isRemoteCurrent = true))

    /** Another device wrote this over whatever it found. */
    private fun theirs(id: UUID) = MergeFixtures.plainEnvelope(id, 9_000, DEVICE_A, "theirs")

    /** The user edits the copy of an unfinished conflict, that goes out without an answer, and the user takes it back. */
    @Test fun theOfferOfAConflictCopy() {
        val edited = conflict.editedCopy()
        val base = SyncBase(journalEstablished = true).recordingConfirmed(conflict.copy, version("1")).recordingConfirmed(conflict.source, version("2"))
        val journal = SyncJournal.EMPTY.stageConflictDependency(conflict.editedSource("again", 500), listOf(edited)).markOffered(listOf(edited), base)
        assertNotNull(requirementOf(journal, conflict.copy).offered)
        val before = journal.mergeAncestor(theirs(conflict.copy.id), base, local = conflict.copy)
        assertEquals(edited, before)
        val after = journal.reviewed(base, conflict.editedSource("again", 500), conflict.copy)
        assertEquals(edited, after.mergeAncestor(theirs(conflict.copy.id), SyncBase.EMPTY, local = conflict.copy))
    }

    /** The same for its source, once the copy is there. */
    @Test fun theOfferOfASource() {
        val edited = conflict.editedSource("again", 500)
        val base = SyncBase(journalEstablished = true).recordingConfirmed(conflict.source, version("2")).recordingConfirmed(conflict.copy, version("3"))
        val library = libraryOf(edited, conflict.copy)
        val journal = SyncJournal.EMPTY.stageConflictDependency(edited, listOf(conflict.copy)).markOffered(listOf(conflict.copy), base)
            .acknowledge(listOf(conflict.copy.id), base).reconcile(library, base, DEVICE_B, time(1.0)).markOffered(listOf(edited), base)
        assertNotNull(journal.dependency(edited.id)?.sourceOffered)
        assertEquals(edited, journal.mergeAncestor(theirs(edited.id), base, local = conflict.source))
        val after = journal.reviewed(base, conflict.source, conflict.copy)
        assertEquals(edited, after.mergeAncestor(theirs(edited.id), SyncBase.EMPTY, local = conflict.source))
    }

    /** The version that was taken back is offered itself after a review. That says nothing new, and the first offer still counts. */
    @Test fun anotherReviewAfterTheTextWasOfferedAgain() {
        val id = conflict.ancestor.id
        val typed = MergeFixtures.plainEnvelope(id, 400, DEVICE_B, "typed")
        val base = baseOf(conflict.ancestor)
        val once = SyncJournal.EMPTY.reconcile(libraryOf(typed), base, DEVICE_B, time(1.0)).markOffered(listOf(typed), base)
            .reviewed(base, conflict.ancestor)
        val again = once.markOffered(once.pending(SyncBase.EMPTY))
        assertEquals("ancestor", bodyOf(again.entry(id)?.offered?.envelope))
        assertEquals(typed, again.reviewed(SyncBase.EMPTY, conflict.ancestor).mergeAncestor(theirs(id), SyncBase.EMPTY, local = conflict.ancestor))
    }

    /** The process died before the base was emptied, so the second review finds the old one. */
    @Test fun aReviewRepeatedWithTheOldBaseAfterTheTextWasOfferedAgain() {
        val id = conflict.ancestor.id
        val typed = MergeFixtures.plainEnvelope(id, 400, DEVICE_B, "typed")
        val base = baseOf(conflict.ancestor)
        val once = SyncJournal.EMPTY.reconcile(libraryOf(typed), base, DEVICE_B, time(1.0)).markOffered(listOf(typed), base)
            .reviewed(base, conflict.ancestor)
        val twice = once.reviewed(base, conflict.ancestor)
        assertEquals(typed, twice.mergeAncestor(theirs(id), SyncBase.EMPTY, local = conflict.ancestor))
    }

    /** Once the base has a version of the record again, an offer from before that is settled. */
    @Test fun anOfferDoesNotOutliveWhatTheBackendConfirmed() {
        val id = conflict.ancestor.id
        val typed = MergeFixtures.plainEnvelope(id, 400, DEVICE_B, "typed")
        val base = baseOf(conflict.ancestor)
        val once = SyncJournal.EMPTY.reconcile(libraryOf(typed), base, DEVICE_B, time(1.0)).markOffered(listOf(typed), base)
            .reviewed(base, conflict.ancestor)
        val confirmed = SyncBase.EMPTY.recordingConfirmed(MergeFixtures.plainEnvelope(id, 500, DEVICE_A, "agreed"), version("5"))
        val pinned = MergeFixtures.plainEnvelope(id, 600, DEVICE_B, "agreed", isPinned = true)
        val again = once.reject(listOf(id)).reconcile(libraryOf(pinned), confirmed, DEVICE_B, time(2.0)).reviewed(confirmed, pinned)
        assertEquals(confirmed.envelope(id), again.mergeAncestor(theirs(id), SyncBase.EMPTY, local = pinned))
    }

    /** A second review, or the first one repeated after a crash, finds the offer where the first one left it. */
    @Test fun aReviewThatIsRepeated() {
        val id = conflict.ancestor.id
        val offered = MergeFixtures.plainEnvelope(id, 400, DEVICE_B, "typed")
        val base = baseOf(conflict.ancestor)
        val journal = SyncJournal.EMPTY.reconcile(libraryOf(offered), base, DEVICE_B, time(1.0)).markOffered(listOf(offered), base)
        val once = journal.reviewed(base, conflict.ancestor)
        val twice = once.reviewed(SyncBase.EMPTY, conflict.ancestor)
        for (each in listOf(once, twice)) assertEquals(offered, each.mergeAncestor(theirs(id), SyncBase.EMPTY, local = conflict.ancestor))
    }
}
