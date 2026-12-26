package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryClaim
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.SyncEngineState.NeedsAttention.Cause
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.version
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `SyncEngineTests.swift`: the loop against `InMemoryTransport` and a library of plain values. */
class SyncEngineTest {

    private fun ids(count: Int): List<UUID> = List(count) { UUID.randomUUID() }

    // The happy path, and what it must not do twice

    @Test fun localChangesArePushedAndThenNotPushedAgain() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val engine = device.engine()
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "a"))
        assertIdle(engine.sync())
        assertEquals(1, transport.submittedBatches.size)
        assertNotNull(engine.confirmedBase.envelope(id))

        assertIdle(engine.sync())
        assertEquals(1, transport.submittedBatches.size, "an unchanged library must not be pushed again")
        assertNotNull(device.library.lastAgreed?.envelope(id), "the projection gets the engine's live ancestor")
    }

    @Test fun providerRoundTripKeepsIndependentStateAndResealsForEachBackend() = engineTest {
        val first = InMemoryTransport("first")
        val second = InMemoryTransport("second")
        val firstDevice = valueDevice(transport = first, sealer = testSealer(1))
        val library = firstDevice.library
        val secondSealer = testSealer(9)
        val secondDevice = TestDevice("aaaaaaa1", second, secondSealer, dispatcher) { _, _ -> library }
        val id = UUID.randomUUID()
        library.put(envelope(id, "on the first"))
        firstDevice.engine().sync()
        val firstBase = firstDevice.disk.bytes(firstDevice.provider.baseFile)!!

        library.put(envelope(id, "moved", ms = 2_000))
        val engine = secondDevice.engine()
        engine.sync()
        assertContentEquals(firstBase, firstDevice.disk.bytes(firstDevice.provider.baseFile))
        val held = second.snapshot.single()
        assertEquals("moved", WireCodec.open(held, secondSealer).fields?.name)
        assertTrue(runCatching { WireCodec.open(held, firstDevice.sealer) }.isFailure)

        second.seed(listOf(WireCodec.seal(envelope(id, "edited there", ms = 3_000), secondSealer)))
        engine.sync()
        assertEquals("edited there", library.envelopes[id]?.fields?.name)
        val secondBase = secondDevice.disk.bytes(secondDevice.provider.baseFile)!!

        firstDevice.engine().sync()
        assertEquals("edited there", WireCodec.open(first.snapshot.single(), firstDevice.sealer).fields?.name)
        assertContentEquals(secondBase, secondDevice.disk.bytes(secondDevice.provider.baseFile))
    }

    @Test fun cancellationAfterBackendAcceptanceDoesNotBlessTheWriteLocally() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "accepted while stopping"))
        val accepted = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        transport.afterSubmit = {
            accepted.complete(Unit)
            // An operation in flight may finish whatever the caller wants.
            withContext(NonCancellable) { released.await() }
            it
        }
        val engine = device.engine()
        val round = launch { engine.sync() }
        accepted.await()
        round.cancel()
        released.complete(Unit)
        round.join()

        assertEquals(1, backend.snapshot.size)
        assertNull(engine.confirmedBase.envelope(id), "a cancelled round records no acceptance")
        assertEquals(SyncEngineState.Disabled, engine.state.value)
        assertTrue(device.events.unexpected.isEmpty())
    }

    @Test fun remoteChangesAreApplied() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        transport.seed(listOf(seal(envelope(id, "from elsewhere"))))
        device.engine().sync()
        assertEquals("from elsewhere", device.library.envelopes[id]?.fields?.name)
    }

    @Test fun aLocalDeleteIsPushedAsATombstoneNotAsAnOmission() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val engine = device.engine()
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "doomed"))
        engine.sync()
        device.library.remove(id)
        engine.sync()
        assertEquals(2, transport.submittedBatches.size)
        val tombstone = open(transport.submittedBatches.last().single())
        assertTrue(tombstone.deleted)
        assertNull(tombstone.fields)
    }

    @Test fun deletingWhileCreateUploadIsInFlightDoesNotResurrectTheSnippet() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "delete while uploading"))
        transport.beforeSubmit = { _, _ -> device.library.remove(id) }
        val engine = device.engine()
        engine.sync()
        assertNull(device.library.envelopes[id], "the echo of the submit must not bring the record back")
        assertTrue(device.library.applied.last().first().deleted)

        transport.beforeSubmit = { _, _ -> }
        engine.sync()
        assertTrue(open(backend.submittedBatches.last().first()).deleted)
        assertNull(device.library.envelopes[id])
    }

    @Test fun aRoundPushesBeforeItApplies() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val (mine, theirs) = ids(2)
        device.library.put(envelope(mine, "mine"))
        transport.seed(listOf(seal(envelope(theirs, "theirs"))))
        device.engine().sync()
        assertEquals(1, transport.submittedBatches.size)
        assertNotNull(device.library.envelopes[theirs])
        assertTrue(device.disk.log.indexOf("write:journal.json") < device.disk.log.indexOf("library:apply"))
    }

    // Rejections

    @Test fun aRetryableRejectionLeavesTheRecordPendingForTheNextRound() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val engine = device.engine()
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "a"))
        transport.configure { rejectRecords[id] = SyncRejection.RateLimited(1.0) }
        assertEquals(SyncEngineState.Offline(device.clock.time + 1), engine.sync())
        assertNull(engine.confirmedBase.envelope(id))
        transport.configure { rejectRecords = mutableMapOf() }
        device.clock.time += 1
        assertIdle(engine.sync())
        assertNotNull(engine.confirmedBase.envelope(id))
    }

    @Test fun aPermanentRejectionNeedsAttentionWithoutCreatingASafetyHalt() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "a"))
        transport.configure { rejectRecords[id] = SyncRejection.Permanent("schema rejected") }
        assertEquals(SyncEngineState.NeedsAttention(Cause.BackendRefused("schema rejected")), device.engine().sync())
        assertNull(device.halt)
    }

    @Test fun anAuthenticationFailureAsksForCredentialsInsteadOfBackingOff() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        device.library.put(envelope(UUID.randomUUID(), "a"))
        transport.configure { rejectEverything = SyncRejection.AuthenticationRequired("token expired") }
        assertEquals(SyncEngineState.NeedsAuthentication("token expired"), device.engine().sync())
    }

    @Test fun aPermanentFetchRejectionNeedsAttentionWithoutCreatingAStickyHalt() = engineTest {
        val transport = HookedTransport(InMemoryTransport())
        transport.beforeFetch = { throw SyncTransportFailure.Rejected(SyncRejection.Permanent("schema missing")) }
        val state = valueDevice(transport = transport).engine().sync()
        assertEquals(SyncEngineState.NeedsAttention(Cause.BackendRefused("schema missing")), state)
    }

    // Back-off

    @Test fun anUnreachableBackendBacksOffAndRefusesToRunBeforeItsDeadline() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val engine = device.engine()
        val start = device.clock.time
        device.library.put(envelope(UUID.randomUUID(), "a"))
        transport.configure { unreachable = true }

        val first = assertIs<SyncEngineState.Offline>(engine.sync())
        assertEquals(start + 2, first.retryAfter)
        engine.sync()
        assertEquals(1, transport.submittedBatches.size, "an automatic round waits")

        val forced = assertIs<SyncEngineState.Offline>(engine.sync(bypassingBackoff = true))
        assertEquals(2, transport.submittedBatches.size)
        assertEquals(start + 4, forced.retryAfter)

        device.clock.time = forced.retryAfter + 1
        val second = assertIs<SyncEngineState.Offline>(engine.sync())
        assertEquals(device.clock.time + 8, second.retryAfter)
        repeat(12) { engine.sync(bypassingBackoff = true) }
        assertEquals(device.clock.time + 300, assertIs<SyncEngineState.Offline>(engine.state.value).retryAfter)
    }

    // The circuit breaker

    private class Deletion(val device: TestDevice<ValueLibrary>, val transport: InMemoryTransport, val engine: SyncEngine, val ids: List<UUID>)

    /** Forty agreed records, of which the backend then reports [deleted] gone. */
    private suspend fun EngineTestScope.massDeletion(deleted: Int = 30, stop: Boolean = true): Deletion {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val ids = ids(40)
        device.library.put(*ids.mapIndexed { index, id -> envelope(id, "n$index") }.toTypedArray())
        val engine = device.engine()
        assertIdle(engine.sync())
        device.library.applied.clear()
        transport.seed(ids.take(deleted).map { seal(tombstone(it, ms = 9_000)) })
        if (stop) assertHalted(engine.sync(), HaltReason.MASS_DELETION, SyncHaltCode.MASS_DELETION)
        return Deletion(device, transport, engine, ids)
    }

    @Test fun aRemoteMassDeletionHaltsAndAppliesNothing() = engineTest {
        val h = massDeletion()
        assertTrue(h.device.library.applied.isEmpty())
        assertEquals(40, h.device.library.envelopes.size)
    }

    @Test fun userInitiatedRemoteMassDeletionDoesNotAskEveryDeviceAgain() = engineTest {
        val h = massDeletion(deleted = 0, stop = false)
        h.transport.seed(h.ids.take(30).map { seal(tombstone(it, 9_000, deletes = h.device.library.envelopes.getValue(it))) })
        assertIdle(h.engine.sync())
        assertEquals(10, h.device.library.envelopes.size)
        assertEquals(30, h.device.library.applied.flatten().size)
    }

    @Test fun localDeleteIntentIsDurableBeforeItsTombstonesLeaveTheDevice() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val ids = ids(12)
        device.library.put(*ids.map { envelope(it, "n") }.toTypedArray())
        val engine = device.engine()
        engine.sync()
        val deleted = ids.take(8).toSet()
        device.library.remove(*deleted.toTypedArray())
        engine.noteUserDeletions(deleted)
        assertIdle(engine.sync())
        assertEquals(deleted, device.events.consumed)
        for (id in deleted) assertTrue(device.base.envelope(id)!!.carriesUserInitiatedDeletion)
    }

    @Test fun aDeleteNotedWhileTheRoundReadsTheLibraryKeepsItsIntent() = engineTest {
        val device = valueDevice()
        val ids = ids(12)
        device.library.put(*ids.map { envelope(it, "n") }.toTypedArray())
        val engine = device.engine()
        engine.sync()
        val deleted = ids[0]
        device.library.duringNextRead = {
            device.library.remove(deleted)
            engine.noteUserDeletions(setOf(deleted))
        }
        engine.sync()
        assertFalse(deleted in device.events.consumed, "the intent was used up by the earlier reading")
        assertIdle(engine.sync())
        assertTrue(deleted in device.events.consumed)
        assertTrue(engine.confirmedBase.envelope(deleted)!!.carriesUserInitiatedDeletion)
    }

    @Test fun unexplainedDeletionsStillTripTheGuardBesideApprovedOnes() = engineTest {
        val h = massDeletion(deleted = 0, stop = false)
        h.transport.seed(
            h.ids.take(36).mapIndexed { index, id ->
                seal(tombstone(id, 9_000, deletes = if (index < 30) h.device.library.envelopes.getValue(id) else null))
            },
        )
        assertHalted(h.engine.sync(), HaltReason.MASS_DELETION)
        assertTrue(h.device.library.applied.isEmpty())
        val facts = massDeletionFacts(h.device.halt)
        assertEquals(10, facts.liveCount)
        assertEquals(6, facts.requestedDeletions)

        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIdle(h.engine.sync())
        assertEquals(4, h.device.library.envelopes.size)
    }

    @Test fun replayedMarkedTombstonesCannotDeleteLaterRecreationsWithoutReview() = engineTest {
        val h = massDeletion(deleted = 0, stop = false)
        val original = h.device.library.envelopes
        h.device.library.put(*h.ids.map { envelope(it, "new", ms = 5_000) }.toTypedArray())
        h.engine.sync()
        h.device.library.applied.clear()
        h.transport.seed(h.ids.take(30).map { seal(tombstone(it, 2_000, deletes = original.getValue(it))) })
        assertHalted(h.engine.sync(), HaltReason.MASS_DELETION)
        assertTrue(h.device.library.applied.isEmpty())
        assertEquals(40, h.device.library.envelopes.size)
    }

    @Test fun reviewedRemoteMassDeletionAppliesTheConfirmedBatch() = engineTest {
        val h = massDeletion()
        val facts = massDeletionFacts(h.device.halt)
        assertEquals(40 to 30, facts.liveCount to facts.requestedDeletions)
        assertEquals(64, facts.batchFingerprint.length)

        assertEquals(SyncEngineState.Idle(null), h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS))
        assertIdle(h.engine.sync())
        assertEquals(10, h.device.library.envelopes.size)
        assertEquals(30, h.device.library.applied.flatten().size)
        assertNull(h.device.halt)
    }

    /** Not in Swift, which asks again although nothing was deleted yet. */
    @Test fun aReviewedDeletionSurvivesALibraryThatChangedUnderIt() = engineTest {
        val h = massDeletion()
        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        h.device.library.missNext = 1
        assertIdle(h.engine.sync())
        assertEquals(10, h.device.library.envelopes.size)
    }

    @Test fun changedMassDeletionSetWithTheSameCountRequiresFreshConfirmation() = engineTest {
        val h = massDeletion()
        val reviewed = massDeletionFacts(h.device.halt)
        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        h.transport.seed(listOf(seal(envelope(h.ids[0], "restored", ms = 9_001)), seal(tombstone(h.ids[30], 9_001))))
        assertHalted(h.engine.sync(), HaltReason.MASS_DELETION)
        assertEquals(40, h.device.library.envelopes.size)
        assertTrue(h.device.library.applied.isEmpty())
        val replacement = massDeletionFacts(h.device.halt)
        assertEquals(40 to 30, replacement.liveCount to replacement.requestedDeletions)
        assertNotEquals(reviewed.batchFingerprint, replacement.batchFingerprint)
    }

    /** Twenty-nine of thirty are restored: the last one is below every limit, and still not what was reviewed. */
    private fun EngineTestScope.shrink(h: Deletion) =
        h.transport.seed(h.ids.take(29).mapIndexed { index, id -> seal(envelope(id, "n$index", ms = 9_001)) })

    @Test fun reviewedDeletionThatShrinksBelowThresholdRequiresFreshConfirmation() = engineTest {
        val h = massDeletion()
        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        shrink(h)
        assertHalted(h.engine.sync(), HaltReason.MASS_DELETION, SyncHaltCode.MASS_DELETION_CHANGED)
        assertTrue(h.device.library.applied.isEmpty())
        assertEquals(40, h.device.library.envelopes.size)
        assertEquals(40 to 1, massDeletionFacts(h.device.halt).let { it.liveCount to it.requestedDeletions })

        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIdle(h.engine.sync())
        assertEquals(39, h.device.library.envelopes.size)
    }

    @Test fun approvedDeletionKeepsDurableFenceAcrossRestartBeforeApply() = engineTest {
        val h = massDeletion()
        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertNotNull(h.device.halt?.recoveryClaim, "the stop stays on disk until the deletion is complete")
        massDeletionFacts(h.device.halt)

        val restarted = h.device.relaunched()
        assertTrue(restarted.state.value.isHalted)
        shrink(h)
        assertEquals(SyncRecoveryAction.RECLAIM_RECOVERY, restarted.recoveryAction)
        restarted.performRecovery(SyncRecoveryAction.RECLAIM_RECOVERY)
        assertEquals(SyncRecoveryAction.APPLY_REMOTE_DELETIONS, restarted.recoveryAction)
        restarted.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertHalted(restarted.sync(), HaltReason.MASS_DELETION)
        assertEquals(40, h.device.library.envelopes.size)
        assertTrue(h.device.library.applied.isEmpty())
        assertEquals(40 to 1, massDeletionFacts(h.device.halt).let { it.liveCount to it.requestedDeletions })
    }

    @Test fun legacyDeletionHaltRefreshesExactFactsBeforeItCanApplyAnything() = engineTest {
        val h = massDeletion()
        h.device.halt = h.device.halt!!.copy(recoveryContext = null)
        val restarted = h.device.relaunched()
        assertEquals(SyncRecoveryAction.REFRESH_DELETION_REVIEW, restarted.recoveryAction)
        assertTrue(restarted.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS).isHalted)
        assertTrue(h.device.library.applied.isEmpty())

        restarted.performRecovery(SyncRecoveryAction.REFRESH_DELETION_REVIEW)
        assertHalted(restarted.sync(), HaltReason.MASS_DELETION)
        assertTrue(h.device.library.applied.isEmpty())
        assertEquals(SyncRecoveryAction.APPLY_REMOTE_DELETIONS, restarted.recoveryAction)
        massDeletionFacts(h.device.halt)

        restarted.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIdle(restarted.sync())
        assertEquals(10, h.device.library.envelopes.size)
    }

    @Test fun legacyDeletionRefreshNeverAppliesAShrunkenBelowThresholdBatch() = engineTest {
        val h = massDeletion()
        h.device.halt = h.device.halt!!.copy(recoveryContext = null)
        shrink(h)
        val restarted = h.device.relaunched()
        restarted.performRecovery(SyncRecoveryAction.REFRESH_DELETION_REVIEW)
        assertHalted(restarted.sync(), HaltReason.MASS_DELETION)
        assertTrue(h.device.library.applied.isEmpty())
        assertEquals(40 to 1, massDeletionFacts(h.device.halt).let { it.liveCount to it.requestedDeletions })
        restarted.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIdle(restarted.sync())
        assertEquals(39, h.device.library.envelopes.size)
    }

    // Stops

    @Test fun aHaltSurvivesFurtherSyncAttemptsUntilReviewed() = engineTest {
        val engine = valueDevice().engine()
        engine.halt(HaltReason.MASS_DELETION, testDetail)
        repeat(2) { assertTrue(engine.sync().isHalted) }
        assertEquals(SyncRecoveryAction.REFRESH_DELETION_REVIEW, engine.recoveryAction)
        assertTrue(engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS).isHalted)
        assertFalse(engine.performRecovery(SyncRecoveryAction.REFRESH_DELETION_REVIEW).isHalted)
    }

    private val libraryHalt =
        Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 10.0, RecoveryContext.LocalLibraryQuarantine)

    @Test fun checkAgainCannotClearPrimaryQuarantineUntilLibraryProjects() = engineTest {
        val device = valueDevice()
        device.halt = libraryHalt
        val engine = device.engine()
        device.library.readFailure = IllegalStateException("still unreadable")
        assertHalted(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        assertEquals(RecoveryContext.LocalLibraryQuarantine, device.halt?.recoveryContext)

        device.library.readFailure = null
        assertIdle(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        assertNull(device.halt)
        assertFalse(device.hasBase, "a library that never synced gets no protocol files from a local review")
        assertFalse(device.hasJournal)
    }

    @Test fun independentMarkerStillRequiresValidationAfterHaltPersistenceRecovers() = engineTest {
        val device = valueDevice()
        device.marker.write()
        device.disk.failing = { it == "write:state.json" }
        val engine = device.engine()
        assertHalted(engine.state.value, HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.LIBRARY_QUARANTINED)
        assertEquals(1, device.events.unsavedHalts)
        device.disk.failing = { false }

        device.library.readFailure = IllegalStateException("still unreadable")
        assertTrue(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertTrue(device.marker.exists())
        device.library.readFailure = null
        assertFalse(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertFalse(device.marker.exists())
    }

    @Test fun primaryRecoveryKeepsMarkerUntilItsDurableHaltClears() = engineTest {
        val device = valueDevice()
        device.base = SyncBase(journalEstablished = true)
        device.journal = SyncJournal.EMPTY
        val review = device.marker.write()
        device.halt = libraryHalt
        val engine = device.engine()

        device.disk.failing = { it == "write:state.json" }
        assertTrue(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertTrue(device.marker.exists(), "the library stays closed while its stop is on disk")
        assertEquals(review, device.base.nonDestructiveReviewId)
        assertEquals(review, device.marker.reviewId())

        device.disk.failing = { false }
        assertFalse(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertFalse(device.marker.exists())
        assertEquals(review, device.base.nonDestructiveReviewId, "one review, however often it was interrupted")
    }

    @Test fun localRecoveryPreservesAConcurrentTransportHalt() = engineTest {
        val device = valueDevice()
        device.marker.write()
        val account = Halt(HaltReason.ACCOUNT_CHANGED, testDetail, 10.0)
        device.halt = account
        val engine = device.engine()
        assertEquals(SyncRecoveryAction.CHECK_AGAIN, engine.recoveryAction)
        assertHalted(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN), HaltReason.ACCOUNT_CHANGED)
        assertFalse(device.marker.exists())
        assertEquals(account, device.halt)
        assertFalse(device.hasBase)
    }

    /** Not in Swift, where a failed first look overwrites the other stop. */
    @Test fun aFailedLocalRecoveryDoesNotReplaceAnotherStop() = engineTest {
        val device = valueDevice()
        device.marker.write()
        val account = Halt(HaltReason.ACCOUNT_CHANGED, testDetail, 10.0)
        device.halt = account
        val engine = device.engine()
        device.library.readFailure = IllegalStateException("still unreadable")
        assertHalted(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        assertEquals(account, device.halt)
    }

    @Test fun partialLibraryRecoveryNeverInfersOldAbsencesAsDeletesAcrossResetFailure() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val (aId, bId, cId, goneId, eId) = ids(5)
        val a = envelope(aId, "restored A", ms = 1_000)
        val b = envelope(bId, "remote-only B", ms = 1_100)
        val c = envelope(cId, "journal-only C", ms = 1_200)
        val gone = tombstone(goneId, 1_300)
        val e = envelope(eId, "deleted during materialization", ms = 1_400)
        transport.seed(listOf(seal(a), seal(b)))
        device.base = SyncBase(cursor = transport.currentCursor, journalEstablished = true)
            .recordingConfirmed(transport.snapshot.map { SyncBase.Confirmation(open(it), it.recordVersion) })
        // Sent once, and the reply was lost: the old base does not know it.
        transport.seed(listOf(seal(e)))
        device.journal = SyncJournal(listOf(c, gone, e).associate { it.id to SyncJournal.Entry(it, null, 1) })
        device.marker.write()
        device.halt = libraryHalt
        device.library.put(a)
        device.library.afterApply = { batch ->
            if (batch.any { it.id == eId }) {
                device.library.remove(eId)
                device.library.afterApply = {}
            }
        }

        val engine = device.engine()
        assertFalse(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertFalse(device.marker.exists())
        assertTrue(device.base.requiresNonDestructiveLibraryMerge)

        transport.configure { failLocalFullResets = 1 }
        assertFalse(engine.sync().isHalted)
        assertEquals(c, device.library.envelopes[cId])
        assertNull(device.library.envelopes[eId])
        assertNull(device.library.envelopes[bId])
        assertEquals(1, transport.localFullResetAttempts)
        assertTrue(device.base.requiresNonDestructiveLibraryMerge)

        assertIdle(device.relaunched().sync())
        assertEquals(2, transport.localFullResetAttempts)
        assertNotNull(device.library.envelopes[aId])
        assertEquals(b, device.library.envelopes[bId], "what the restored library lacks is fetched, not deleted")
        assertEquals(c, device.library.envelopes[cId])
        val submitted = transport.submitted().flatten()
        assertFalse(submitted.any { it.id == bId && it.deleted })
        assertTrue(submitted.any { it.id == goneId && it.deleted })
        assertTrue(submitted.any { it.id == eId && it.deleted }, "a deletion right after the value was put back")
        assertNull(device.library.envelopes[eId])
        assertTrue(transport.held().getValue(goneId).deleted)
        assertFalse(device.base.requiresNonDestructiveLibraryMerge)
    }

    @Test fun partialJournalMaterializationPublishesAncestorsBeforeReturning() = engineTest {
        val device = valueDevice()
        val (appliedId, deferredId) = ids(2)
        val applied = envelope(appliedId, "applied then deleted")
        val deferred = envelope(deferredId, "still deferred")
        device.base = SyncBase(
            journalEstablished = true, requiresNonDestructiveLibraryMerge = true,
            nonDestructiveMergeMode = SyncBase.NonDestructiveMergeMode.REVIEWED_LOCAL_SNAPSHOT,
        )
        device.journal = SyncJournal(listOf(applied, deferred).associate { it.id to SyncJournal.Entry(it, null, 1) })
        device.library.deferIds = setOf(deferredId)
        device.library.afterApply = { batch ->
            if (batch.any { it.id == appliedId }) {
                device.library.remove(appliedId)
                device.library.afterApply = {}
            }
        }
        val engine = device.engine()
        assertEquals(SyncEngineState.WaitingForVault(1), engine.sync())
        assertEquals(applied, device.journal.entry(appliedId)?.reviewedLocalAncestor)
        assertNull(device.journal.entry(deferredId)?.reviewedLocalAncestor)
        engine.sync()
        assertTrue(device.journal.entry(appliedId)!!.desired.deleted)
        assertFalse(device.journal.entry(deferredId)!!.desired.deleted)
    }

    @Test fun reviewedLibraryDeletionBeforeDelayedSyncIsNotResurrected() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        val reviewed = envelope(id, "reviewed then deleted")
        transport.seed(listOf(seal(reviewed)))
        device.base = SyncBase(cursor = transport.currentCursor, journalEstablished = true)
            .recordingConfirmed(reviewed, transport.snapshot.single().recordVersion)
        device.journal = SyncJournal.EMPTY
        device.marker.write()
        device.halt = libraryHalt
        device.library.put(reviewed)
        val engine = device.engine()
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertTrue(device.base.isReviewedRecovery)

        device.library.remove(id)
        repeat(2) { engine.sync() }
        assertTrue(transport.submitted().flatten().any { it.id == id && it.deleted })
        assertNull(device.library.envelopes[id])
    }

    @Test fun checkpointRepairLocalEditThenDeleteUsesOldConfirmedAncestor() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        val confirmed = envelope(id, "confirmed", "server", ms = 1_000)
        val reviewed = envelope(id, "edited before the repair", "local", ms = 2_000)
        transport.seed(listOf(seal(confirmed)))
        val repaired = SyncBase.repairingCheckpoint(
            SyncBase(envelopes = mapOf(id to confirmed), journalEstablished = true), mapOf(id to reviewed), UUID.randomUUID(),
        )
        device.base = repaired
        device.journal = SyncJournal.EMPTY.reconcileAfterReviewedLocalSnapshot(mapOf(id to reviewed), repaired, "aaaaaaa1", 10.0)
        val engine = device.engine()
        repeat(2) { engine.sync() }
        assertNull(device.library.envelopes[id], "an unchanged remote value must not bring the deleted edit back")
        assertTrue(transport.held().getValue(id).deleted)
    }

    // Unreadable records

    @Test fun anUndecryptableRecordIsQuarantinedAndTheRoundStillCompletes() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val readable = UUID.randomUUID()
        val foreign = WireRecord(UUID.randomUUID(), "1", false, "not a sealed envelope".toByteArray())
        transport.seed(listOf(seal(envelope(readable, "readable")), foreign))
        val engine = device.engine()
        assertIdle(engine.sync())
        assertNotNull(device.library.envelopes[readable])
        assertNull(device.library.envelopes[foreign.id])
        assertNull(engine.confirmedBase.cursor, "the cursor stays before a record nobody could read")
        assertEquals(1, device.events.reports.single().quarantined)
    }

    // Records that wait, and records of another vault

    @Test fun aDeferredSecureRecordDoesNotBlockPlaintextAndIsRetried() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val (plainId, secureId) = ids(2)
        device.library.deferIds = setOf(secureId)
        transport.seed(listOf(seal(envelope(plainId, "plain")), seal(envelope(secureId, "secure", secure = true))))
        val engine = device.engine()
        assertEquals(SyncEngineState.WaitingForVault(1), engine.sync())
        assertNotNull(device.library.envelopes[plainId])
        assertNull(device.library.envelopes[secureId])
        assertNotNull(engine.confirmedBase.envelope(plainId))
        assertNull(engine.confirmedBase.envelope(secureId))
        assertNull(engine.confirmedBase.cursor)

        device.library.deferIds = emptySet()
        assertIdle(engine.sync())
        assertNotNull(device.library.envelopes[secureId])
        assertNotNull(engine.confirmedBase.envelope(secureId))
        assertNotNull(engine.confirmedBase.cursor)
    }

    @Test fun rivalVaultTombstonesDoNotTripDeletionGuardOrPollForever() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val local = ids(6)
        device.library.put(*local.map { envelope(it, "local") }.toTypedArray())
        val engine = device.engine()
        engine.sync()
        device.library.incompatibleIds = local.toSet()
        val plainId = UUID.randomUUID()
        transport.seed(local.map { seal(tombstone(it, 9_000)) } + seal(envelope(plainId, "still applicable", ms = 9_001)))

        val stop = assertHalted(engine.sync(), HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT)
        assertEquals("6", stop.detail.arguments["records"])
        assertTrue(local.all { it in device.library.envelopes })
        assertNotNull(device.library.envelopes[plainId], "the rest of the batch lands before the stop")

        val fetches = transport.fetchAttempts
        engine.sync()
        assertEquals(fetches, transport.fetchAttempts)
        engine.close()

        val restarted = device.relaunched()
        assertHalted(restarted.state.value, HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT)
        restarted.sync()
        assertEquals(fetches, transport.fetchAttempts)

        // Reviewing the old stop must not clear a newer one.
        val newer = Halt(HaltReason.BACKEND_REFUSED, HaltDetail.of("newer"), 123.0)
        device.halt = newer
        assertHalted(restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN), HaltReason.BACKEND_REFUSED)
        assertEquals(newer, device.halt)
        restarted.performRecovery(SyncRecoveryAction.RETRY_SYNC)
        assertNull(device.halt)
    }

    @Test fun aFutureSyncStateFailsClosedBeforeTheFirstFetch() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val future = "{\"schemaVersion\":6,\"deviceID\":\"aaaaaaa1\"}".toByteArray()
        device.disk.put(device.storage.syncStateFile, future)
        val engine = device.engine()
        assertHalted(engine.state.value, HaltReason.SCHEMA_TOO_NEW, SyncHaltCode.STATE_SCHEMA_UNSUPPORTED)
        engine.sync()
        assertEquals(0, transport.fetchAttempts)
        assertTrue(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN).isHalted)
        assertContentEquals(future, device.disk.bytes(device.storage.syncStateFile))
    }

    @Test fun anUnwritableHaltUsesTheIndependentFailClosedChannel() = engineTest {
        val device = valueDevice()
        device.disk.failing = { it == "write:state.json" }
        val engine = device.engine()
        val state = assertHalted(engine.halt(HaltReason.MASS_DELETION, testDetail), HaltReason.MASS_DELETION)
        assertEquals(HaltProblem.NOT_SAVED, state.problem)
        assertEquals(1, device.events.unsavedHalts)
    }

    // Cursors and pages

    @Test fun anInvalidatedCursorTriggersAFullResyncRatherThanSilentDivergence() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        transport.seed(listOf(seal(envelope(id, "a"))))
        val engine = device.engine()
        engine.sync()
        transport.configure { invalidateCursorOnNextFetch = true }
        assertIdle(engine.sync())
        assertNotNull(device.library.envelopes[id])
        assertTrue(device.events.reports.last().fullResync)
    }

    private fun EngineTestScope.versioned(envelope: SyncEnvelope, version: String) =
        seal(envelope).copy(recordVersion = version(version))

    /** Answers the fetches of a round from [pages]. */
    private fun paged(vararg pages: SyncFetch): Pair<HookedTransport, () -> Int> {
        val transport = HookedTransport(InMemoryTransport())
        var next = 0
        transport.afterFetch = { pages[next++] }
        return transport to { next }
    }

    @Test fun feedRestartBetweenPagesDiscardsTheObsoletePage() = engineTest {
        val (obsoleteId, aId, bId) = ids(3)
        val (transport, fetches) = paged(
            SyncFetch(listOf(versioned(envelope(obsoleteId, "obsolete"), "old-1")), SyncCursor("old-page"), hasMore = true),
            SyncFetch(
                listOf(versioned(envelope(aId, "fresh-a"), "new-1")), SyncCursor("new-page"), hasMore = true, isFullResync = true,
                replacesPriorPages = true,
            ),
            SyncFetch(listOf(versioned(envelope(bId, "fresh-b"), "new-2")), SyncCursor("new-final"), isFullResync = true),
        )
        val device = valueDevice(transport = transport)
        device.base = SyncBase(cursor = SyncCursor("old-root"))
        val engine = device.engine()
        assertIdle(engine.sync())
        assertEquals(3, fetches())
        assertEquals(setOf(aId, bId), device.library.envelopes.keys)
        assertEquals(SyncCursor("new-final"), engine.confirmedBase.cursor)
    }

    @Test fun pagedFetchRejectsSnapshotModeFlipWithoutAdvancingCursor() = engineTest {
        val (transport, fetches) = paged(
            SyncFetch(emptyList(), SyncCursor("snapshot-2"), hasMore = true, isFullResync = true),
            SyncFetch(emptyList(), SyncCursor("spliced")),
        )
        val engine = valueDevice(transport = transport).engine()
        assertHalted(engine.sync(), HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.FETCH_MODE_CHANGED)
        assertEquals(2, fetches())
        assertNull(engine.confirmedBase.cursor)
    }

    @Test fun aRestartedFeedWithoutASnapshotStops() = engineTest {
        val (transport, _) = paged(SyncFetch(emptyList(), SyncCursor("x"), replacesPriorPages = true))
        assertHalted(
            valueDevice(transport = transport).engine().sync(), HaltReason.CHECKPOINT_UNREADABLE,
            SyncHaltCode.FETCH_RESTARTED_WITHOUT_SNAPSHOT,
        )
    }

    // Results are paired by id

    @Test fun aSubmitOutcomeIsPairedWithItsOwnRecordNotWithItsPosition() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        transport.afterSubmit = { it.copy(results = it.results.reversed()) }
        val device = valueDevice(transport = transport)
        val (refused, accepted) = ids(2)
        device.library.put(envelope(refused, "refused"), envelope(accepted, "accepted"))
        backend.configure { rejectRecords[refused] = SyncRejection.RateLimited(1.0) }
        val engine = device.engine()
        engine.sync()
        assertNotNull(engine.confirmedBase.envelope(accepted))
        assertNull(engine.confirmedBase.envelope(refused), "a rejected record taken for agreed is never pushed again")
    }

    @Test fun theAgreedBaseSurvivesARestart() = engineTest {
        val transport = InMemoryTransport()
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "a"))
        device.engine().sync()
        val restarted = device.relaunched()
        assertNotNull(restarted.confirmedBase.envelope(id))
        restarted.sync()
        assertEquals(1, transport.submittedBatches.size)
    }

    // Beyond Swift

    @Test fun oneRoundRunsAtATimeAndCloseWaitsForIt() = engineTest {
        val transport = HookedTransport(InMemoryTransport())
        val device = valueDevice(transport = transport)
        device.library.put(envelope(UUID.randomUUID(), "a"))
        val inFetch = CompletableDeferred<Unit>()
        var fetches = 0
        transport.beforeFetch = {
            fetches += 1
            inFetch.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        val engine = device.engine()
        var result: SyncEngineState? = null
        val round = launch { result = engine.sync() }
        inFetch.await()
        assertEquals(SyncEngineState.Syncing, engine.sync(), "a second round does not start")
        assertEquals(1, fetches)
        engine.close()
        round.join()
        assertFalse(round.isCancelled, "closing the engine does not cancel its caller")
        assertEquals(SyncEngineState.Disabled, result)
        assertEquals(SyncEngineState.Disabled, engine.sync())
        assertEquals(1, fetches)
        engine.close()
    }

    @Test fun aTimeoutInsideTheTransportIsAFailureAndNotACancellation() = engineTest {
        val transport = HookedTransport(InMemoryTransport())
        transport.beforeFetch = { withTimeout(1) { CompletableDeferred<Unit>().await() } }
        val device = valueDevice(transport = transport)
        assertIs<SyncEngineState.Offline>(device.engine().sync())
        assertEquals(1, device.events.unexpected.size)
    }

    @Test fun aBusyLibraryGuardIsTriedAgainAndDoesNotStopSync() = engineTest {
        val device = valueDevice()
        device.library.put(envelope(UUID.randomUUID(), "a"))
        val engine = device.engine()
        val held = device.storage.guard.acquire(0)!!
        assertIs<SyncEngineState.Offline>(engine.sync())
        held.close()
        assertIdle(engine.sync(bypassingBackoff = true))
        assertTrue(device.events.unexpected.isEmpty())
    }

    @Test fun cancelledRoundsThrowToTheirCallerAndLeaveTheEngineUsable() = engineTest {
        val transport = HookedTransport(InMemoryTransport())
        val device = valueDevice(transport = transport)
        val id = UUID.randomUUID()
        device.library.put(envelope(id, "a"))
        val inSubmit = CompletableDeferred<Unit>()
        transport.beforeSubmit = { _, _ ->
            inSubmit.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        val engine = device.engine()
        val round = launch { engine.sync() }
        inSubmit.await()
        round.cancelAndJoin()
        assertTrue(round.isCancelled)
        transport.beforeSubmit = { _, _ -> }
        assertIdle(engine.sync())
        assertNotNull(engine.confirmedBase.envelope(id))
    }

    @Test fun aClaimOfAnEngineThatWasClosedCanBeTakenOverAtOnce() = engineTest {
        val device = valueDevice()
        device.halt = Halt(
            HaltReason.REMOTE_DATA_RESET, testDetail, 1.0, null,
            RecoveryClaim(UUID.randomUUID(), UUID.randomUUID(), device.owners.launchId),
        )
        assertEquals(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE, device.engine().recoveryAction)
    }
}
