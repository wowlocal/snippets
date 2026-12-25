package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.merge.MergeFixtures.plainEnvelope
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The tests of whole rounds in `SyncConflictDependencyTests`, `SyncRecoveryFollowUpTests`,
 * `SyncRestoredConflictCopyTests` and `SyncEngineFaultInjectionTests`, as far as the
 * journal decides them, on the [ModelDevice] round. The engine port repeats them on the
 * real engine.
 */
class JournalRoundTest {

    private val source = id(1)
    private val backend = ModelBackend()
    private val a = ModelDevice(DEVICE_A, backend)
    private val b = ModelDevice(DEVICE_B, backend)

    /** Both devices edit one record; B hears of A's edit last and preserves it. Returns the copy's id. */
    private fun establishConflict(secure: Boolean = false): UUID {
        a.write(source, "ancestor", secure)
        a.sync()
        b.sync()
        a.write(source, "edit on A")
        repeat(3) { b.now() }
        b.write(source, "edit on B")
        a.sync()
        b.sync()
        return b.library.keys.single { it != source }
    }

    private fun ModelDevice.syncAndCollect(faults: RoundFaults = RoundFaults()): List<SyncEnvelope> {
        val before = submissions.size
        sync(faults)
        return submissions.drop(before).map { it.first }
    }

    private fun settle() {
        repeat(12) {
            a.sync()
            b.sync()
        }
        assertTrue(a.isSettled && b.isSettled)
        assertEquals(backend.live, a.library)
        assertEquals(backend.live, b.library)
        val writes = backend.sequence
        a.sync()
        b.sync()
        assertEquals(writes, backend.sequence, "a settled pair writes nothing")
    }

    @Test
    fun generatedCopyIsAcceptedBeforeItsSourceCanBeSubmitted() {
        val copy = establishConflict()
        assertEquals(listOf(copy), b.syncAndCollect().map { it.id })
        val release = b.syncAndCollect().single()
        assertEquals(source, release.id)
        assertTrue(release.x.isEmpty(), "dependency state belongs to the journal, not to the wire")
        assertEquals("edit on B", typed(release))
        settle()
    }

    @Test
    fun aSecureCopyIsAcceptedBeforeItsCarrierLeavesTheSource() {
        val copy = establishConflict(secure = true)
        assertTrue(ConflictCopies.hasUnresolvedContentConflict(b.library[source]))
        val first = b.syncAndCollect().single()
        assertEquals(copy, first.id)
        assertEquals("edit on A", typed(first))
        val release = b.syncAndCollect().single()
        assertEquals(source, release.id)
        assertFalse(ConflictCopies.hasUnresolvedContentConflict(release))
        assertFalse(ConflictCopies.hasUnresolvedContentConflict(b.library[source]))
        settle()
    }

    @Test
    fun editingGeneratedCopyBeforeFirstAckDoesNotReplaceFrozenLosingSnapshot() {
        for (secure in listOf(false, true)) {
            val test = JournalRoundTest()
            val copy = test.establishConflict(secure)
            test.b.write(copy, "written before the first ACK")
            assertEquals("edit on A", typed(test.b.syncAndCollect().single()))
            test.settle()
            assertEquals("written before the first ACK", typed(test.backend.live.getValue(copy)))
        }
    }

    @Test
    fun mismatchedLiveOccupantAtDeterministicCopyIDStopsWithoutCASOverwrite() {
        // The copy's id can be computed, so take it from an identical history.
        val twin = JournalRoundTest()
        val copy = twin.establishConflict()
        a.write(source, "ancestor")
        a.sync()
        b.sync()
        a.write(source, "edit on A")
        a.sync()
        repeat(3) { b.now() }
        b.write(source, "edit on B")
        val occupant = plainEnvelope(copy, 250, DEVICE_B, "unrelated live occupant")
        b.library[copy] = occupant
        assertFailsWith<MergeFailure.MalformedContentConflict> { b.sync() }
        assertEquals(occupant, b.library[copy])
        assertEquals(occupant, backend.live[copy], "the generated copy never gets the occupant's CAS authority")
    }

    @Test
    fun restartAfterPartialAcceptanceStillOffersCopyBeforeSource() {
        val copy = establishConflict()
        val unrelated = UUID.fromString("00000000-0000-1000-8000-000000000001")
        b.write(unrelated, "independent pending edit")
        assertEquals(listOf(unrelated), b.syncAndCollect(RoundFaults(acceptAtMost = 1)).map { it.id })
        b.restart()
        assertEquals(listOf(copy), b.syncAndCollect().map { it.id })
        assertEquals(listOf(source), b.syncAndCollect().map { it.id })
        settle()
    }

    @Test
    fun deletingSourceAndCopyBeforeCopyAckPreservesCopyThenUploadsTombstones() {
        for (secure in listOf(false, true)) {
            val test = JournalRoundTest()
            val copy = test.establishConflict(secure)
            test.b.delete(source)
            test.b.delete(copy)
            val preserved = test.b.syncAndCollect().single()
            assertEquals(copy, preserved.id)
            assertEquals("edit on A", typed(preserved), "deleting both rows cannot erase the only unconfirmed losing body")
            test.b.syncAndCollect().single().let { assertTrue(it.id == source && it.deleted) }
            test.b.syncAndCollect().single().let { assertTrue(it.id == copy && it.deleted) }
            test.settle()
            assertTrue(test.backend.live.isEmpty())
            assertEquals(setOf(source, copy), test.backend.envelopes.keys)
        }
    }

    // Lost acknowledgements

    /** `lostAcknowledgementRecoveryAndNewerEditFinishInOneSync`: here in the rounds the engine runs for one sync. */
    @Test
    fun aNewerEditFollowsTheLostAcknowledgement() {
        a.write(source, "ancestor")
        a.sync()
        a.write(source, "committed")
        a.sync(RoundFaults(loseReply = true))
        a.write(source, "newer")
        assertEquals(listOf("committed"), a.syncAndCollect().map(::typed), "the exact offer first")
        assertEquals(listOf("newer"), a.syncAndCollect().map(::typed))
        assertEquals(1, a.library.size, "a sequential edit is no conflict")
        assertTrue(a.syncAndCollect().isEmpty())
    }

    /** `resealRecoveryUploadsTheEditBeforeAnotherDeviceBuildsOnIt`. */
    @Test
    fun resealRecoveryUploadsTheEditBeforeAnotherDeviceBuildsOnIt() {
        for (restaged in listOf(false, true)) {
            val test = JournalRoundTest()
            val (a, b) = test.a to test.b
            a.write(source, "audit-macos")
            a.sync()
            b.sync()
            a.write(source, "audit-iphone")
            a.changeTransportKey()
            assertEquals(listOf("audit-macos"), a.syncAndCollect(RoundFaults(loseReply = true)).map(::typed), "the reseal of the confirmed bytes")
            if (restaged) a.changeTransportKey()
            repeat(3) { a.sync() }
            assertEquals("audit-iphone", typed(test.backend.live.getValue(source)), "the newer edit must not stay unsent")
            b.sync()
            b.write(source, "audit-ipad")
            b.sync()
            test.settle()
            assertEquals(listOf("audit-ipad"), test.backend.live.values.map(::typed))
        }
    }

    /** The lost-acknowledgement matrix of `SyncEngineFaultInjectionTests`. */
    @Test
    fun aChangeAfterALostAcknowledgementAlwaysWins() {
        for (existing in listOf(false, true)) for (deleting in listOf(false, true)) for (rekeyed in listOf(false, true)) {
            val device = ModelDevice(DEVICE_A, ModelBackend())
            if (existing) {
                device.write(source, "ancestor")
                device.sync()
            }
            device.write(source, "offered")
            device.sync(RoundFaults(loseReply = true))
            if (deleting) device.delete(source) else device.write(source, "later")
            if (rekeyed) device.changeTransportKey()
            repeat(4) { device.sync() }
            assertTrue(device.isSettled)
            assertEquals(if (deleting) emptyList() else listOf("later"), device.backend.live.values.map(::typed))
            assertEquals(device.backend.live, device.library)
        }
    }

    // Restored copies

    /** `aCopyRestoredAfterItsConfirmedDeletionKeepsItsIdentityOnEveryPeer`; the projection is what returns the provenance. */
    @Test
    fun aCopyRestoredAfterItsConfirmedDeletionKeepsItsIdentityOnEveryPeer() {
        for (peerAppliedTheDeletionFirst in listOf(false, true)) {
            val test = JournalRoundTest()
            val copyId = test.establishConflict()
            test.settle()
            val (mac, phone) = test.a to test.b
            val copy = mac.library.getValue(copyId)
            mac.delete(copyId)
            repeat(3) { mac.sync() }
            val tombstone = test.backend.envelopes.getValue(copyId)
            assertTrue(tombstone.deleted)
            assertNull(tombstone.x[ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY])
            assertTrue(tombstone.carriesUserInitiatedDeletion)
            if (peerAppliedTheDeletionFirst) phone.sync()

            mac.restore(copy)
            mac.sync()
            val restored = test.backend.envelopes.getValue(copyId)
            assertEquals(copy.fields, restored.fields)
            assertEquals(copy.x, restored.x)
            assertTrue(restored.hlc > tombstone.hlc)
            phone.sync()
            assertEquals(restored, phone.library[copyId])
            val sourceBefore = test.backend.envelopes.getValue(source)
            test.settle()
            assertEquals(sourceBefore, test.backend.envelopes.getValue(source), "at most the unchanged source follows its restored copy")
        }
    }

    // Resets

    @Test
    fun aNewAccountGetsTheCopyBeforeItsSourceAgain() {
        for (secure in listOf(false, true)) {
            val test = JournalRoundTest()
            val copy = test.establishConflict(secure)
            test.settle()
            test.b.changeAccount(ModelBackend())
            val order = (1..6).flatMap { test.b.syncAndCollect() }.map { it.id }
            assertEquals(setOf(source, copy), order.toSet())
            // A finished secure pair has no carrier and nothing left to lose; only ordinary copies are ordered again.
            if (!secure) assertEquals(listOf(copy, source), order)
            assertTrue(test.b.isSettled)
            assertNotEquals(test.backend, test.b.backend)
        }
    }

    @Test
    fun aDeletionMadeWhileTheSubmitIsAwaitedIsNotLost() {
        a.write(source, "created")
        a.sync(RoundFaults(whileAwaiting = { a.delete(source) }))
        repeat(2) { a.sync() }
        assertTrue(a.isSettled && a.library.isEmpty())
        assertTrue(backend.envelopes.getValue(source).deleted)
    }

    // Histories in which the Swift journal or engine loses or strands something, each confirmed on the Swift code.

    /**
     * A round that dies at any of its durable steps while it preserves a losing body. In
     * Swift the plain copy is lost when that is between staging and applying: the next
     * round publishes it from the journal, does not find it in the library, and deletes it.
     */
    @Test
    fun aCrashAnywhereInTheConflictRoundLosesNeitherText() {
        for (secure in listOf(false, true)) for (after in listOf(false, true)) for (step in 1..20) {
            val test = JournalRoundTest()
            test.a.write(source, "ancestor", secure)
            test.a.sync()
            test.b.sync()
            test.a.write(source, "edit on A")
            test.a.sync()
            repeat(3) { test.b.now() }
            test.b.write(source, "edit on B")
            val finished = test.b.sync(RoundFaults(crashAt = step, crashAfter = after))
            if (step == 1) assertFalse(finished)
            test.settle()
            assertEquals(setOf("edit on A", "edit on B"), test.backend.live.values.map(::typed).toSet(), "step $step, after=$after, secure=$secure")
        }
    }

    /**
     * The offer of an edit was durable and never arrived; then the checkpoint is repaired.
     * Swift takes the offer for the ancestor and the old remote value for a change to it.
     */
    @Test
    fun repairAfterAnOfferThatNeverArrivedKeepsTheEdit() {
        a.write(source, "confirmed")
        a.sync()
        a.write(source, "edited offline")
        a.sync(RoundFaults(crashAt = 2, crashAfter = true))
        assertEquals("edited offline", typed(a.journal.entry(source)!!.offered!!.envelope))
        a.repairCheckpoint(id(0x77))
        repeat(4) { a.sync() }
        assertEquals(listOf("edited offline"), backend.live.values.map(::typed))
        assertEquals(backend.live, a.library)
    }

    /** The other half: the offer did arrive, and what was done after it must win over it. */
    @Test
    fun repairAfterALostAcknowledgementKeepsLaterEditsAndDeletions() {
        for (deleting in listOf(false, true)) for (beforeRepair in listOf(false, true)) {
            val device = ModelDevice(DEVICE_A, ModelBackend())
            device.write(source, "confirmed")
            device.sync()
            device.write(source, "offered")
            device.sync(RoundFaults(loseReply = true))
            fun change() = if (deleting) device.delete(source) else device.write(source, "later")
            if (beforeRepair) change()
            device.repairCheckpoint(id(0x77))
            if (!beforeRepair) change()
            repeat(4) { device.sync() }
            assertEquals(if (deleting) emptyList() else listOf("later"), device.backend.live.values.map(::typed))
        }
    }

    /**
     * The source is deleted after its copy was accepted, and the reply is lost. Swift brings
     * the source back for a while, or, with a carrier still in place, never ends the edge
     * and never publishes later changes of the copy.
     */
    @Test
    fun anEdgeEndsWhenTheReplyToItsSourcesDeletionIsLost() {
        for (secure in listOf(false, true)) {
            val test = JournalRoundTest()
            val copy = test.establishConflict(secure)
            val b = test.b
            b.delete(source)
            b.sync()
            assertTrue(b.journal.dependency(source)!!.copiesAccepted)
            b.sync(RoundFaults(loseReply = true))
            b.write(copy, "the copy, edited later")
            val before = b.submissions.size
            test.settle()
            assertTrue(b.submissions.drop(before).none { (envelope, _) -> envelope.id == source && !envelope.deleted })
            assertEquals(listOf("the copy, edited later"), test.backend.live.values.map(::typed))
        }
    }

    /**
     * The source was accepted, the process died before the edge could end, and the user went
     * on editing. Swift offers the edit beside the edge, and halts at the next edit because
     * the pending envelope has no offer.
     */
    @Test
    fun editsWaitForTheReceiptOfTheSource() {
        for (step in 1..6) {
            val test = JournalRoundTest()
            test.establishConflict()
            val b = test.b
            b.sync()
            b.sync(RoundFaults(crashAt = step, crashAfter = true))
            b.write(source, "first later edit")
            b.sync(RoundFaults(acceptAtMost = 0))
            b.write(source, "second later edit")
            b.sync(RoundFaults(acceptAtMost = 0))
            test.settle()
            assertEquals(setOf("edit on A", "second later edit"), test.backend.live.values.map(::typed).toSet())
        }
    }

    /**
     * Staged with a carrier nobody has sealed yet, and the source changes remotely before
     * the next round, so no merge produces that carrier again. Swift seals it only before a
     * reset; until then the source is held back.
     */
    @Test
    fun aCarrierWhoseMergeNeverComesBackIsSealedAnyway() {
        a.write(source, "ancestor", secure = true)
        a.sync()
        b.sync()
        a.write(source, "edit on A")
        a.sync()
        repeat(3) { b.now() }
        b.write(source, "edit on B")
        // The first durable steps are reconcile, offer, reject and stage.
        val step = (1..10).first { step ->
            val twin = JournalRoundTest()
            twin.a.write(source, "ancestor", secure = true)
            twin.a.sync()
            twin.b.sync()
            twin.a.write(source, "edit on A")
            twin.a.sync()
            repeat(3) { twin.b.now() }
            twin.b.write(source, "edit on B")
            twin.b.sync(RoundFaults(crashAt = step, crashAfter = true))
            twin.b.journal.carrierSourcesAwaitingMaterialization.isNotEmpty()
        }
        b.sync(RoundFaults(crashAt = step, crashAfter = true))
        a.write(source, "second edit on A")
        a.sync()
        settle()
        val held = backend.live.values.map(::typed)
        assertTrue(held.containsAll(listOf("edit on B", "second edit on A")), "$held")
    }
}
