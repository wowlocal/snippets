package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryClaim
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.libraryOf
import com.khm.snippets.core.sync.journal.version
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireRecord
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `SyncAccountBindingTests.swift`: whose data this is comes before any data. */
class SyncAccountBindingTest {

    private val accountA = SyncAccountIdentity(ByteArray(32) { 0x21 })
    private val accountB = SyncAccountIdentity(ByteArray(32) { 0x32 })
    private val accountC = SyncAccountIdentity(ByteArray(32) { 0x43 })
    private val datasetA = SyncDatasetIdentity(ByteArray(32) { 0x51 })
    private val datasetB = SyncDatasetIdentity(ByteArray(32) { 0x52 })
    private val id = MergeFixtures.id(1)

    /** Accepts everything and answers for whatever account and dataset it is told to. */
    private class ScopedTransport(var account: SyncAccountIdentity?, var dataset: SyncDatasetIdentity?) : SyncTransport by InMemoryTransport() {
        var accountFailure: SyncTransportFailure? = null
        var legacy: List<SyncAccountIdentity> = emptyList()
        var issue: SyncScopePreflight.CheckpointIssue? = null

        /** The account an answer names; the current one unless set. */
        var answersAs: (() -> SyncAccountIdentity?)? = null
        var submitFailure: SyncTransportFailure? = null
        var fetchFailure: SyncTransportFailure? = null
        var resetFailure: SyncTransportFailure? = null
        var records: List<WireRecord> = emptyList()
        var nextCursor: SyncCursor? = null
        var beforeSubmit: (List<WireRecord>, SyncCursor?) -> Unit = { _, _ -> }
        var beforeFetch: (SyncCursor?) -> Unit = {}
        var beforeReset: () -> Unit = {}

        /** `account`, `checkpoint`, `remote`, `resync`. */
        val resets = ArrayList<String>()
        var preflights = 0
        var fetches = 0
        val batches = ArrayList<List<WireRecord>>()

        override suspend fun preflightScope(): SyncScopePreflight {
            preflights += 1
            accountFailure?.let { throw it }
            return SyncScopePreflight(account, dataset, legacy, issue)
        }

        private fun reset(kind: String, expectedAccount: SyncAccountIdentity?, expectedDataset: SyncDatasetIdentity?) {
            if (expectedDataset != dataset) throw SyncTransportFailure.RemoteDataReset("dataset_reset")
            resets.add(kind)
            beforeReset()
            resetFailure?.let { throw it }
            if (expectedAccount != account) throw SyncTransportFailure.AccountChanged()
        }

        override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset("account", expectedIdentity, expectedDatasetIdentity)

        override suspend fun resetAfterCheckpointReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset("checkpoint", expectedIdentity, expectedDatasetIdentity)

        override suspend fun resetAfterRemoteDataResetReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset("remote", expectedIdentity, expectedDatasetIdentity)

        override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset("resync", expectedIdentity, expectedDatasetIdentity)

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            fetches += 1
            beforeFetch(since)
            fetchFailure?.let { throw it }
            return SyncFetch(
                records, nextCursor ?: since, accountIdentity = answersAs?.invoke() ?: account.takeIf { answersAs == null }, datasetIdentity = dataset,
            )
        }

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            batches.add(records)
            beforeSubmit(records, at)
            submitFailure?.let { throw it }
            return SyncSubmission(
                records.map { SyncSubmitResult(it.id, SyncSubmitOutcome.Accepted(it.rev, version("accepted"))) }, at,
                answersAs?.invoke() ?: account.takeIf { answersAs == null }, dataset,
            )
        }
    }

    private class Scoped(val transport: ScopedTransport, val device: TestDevice<ValueLibrary>) {
        fun assertUntouched(base: SyncBase, journal: SyncJournal = SyncJournal.EMPTY) {
            assertEquals(0, transport.fetches)
            assertTrue(transport.batches.isEmpty())
            assertEquals(0, device.library.reads)
            assertEquals(base, device.base)
            assertEquals(journal, device.journal)
        }
    }

    private fun EngineTestScope.scoped(account: SyncAccountIdentity? = accountA, dataset: SyncDatasetIdentity? = null): Scoped {
        val transport = ScopedTransport(account, dataset)
        return Scoped(transport, valueDevice(transport = transport))
    }

    private fun edit(name: String, ms: Long, id: UUID = this.id): SyncEnvelope = envelope(id, name, name, ms)

    private fun checkpoint(
        envelope: SyncEnvelope?,
        account: SyncAccountIdentity? = accountA,
        dataset: SyncDatasetIdentity? = null,
    ): SyncBase = SyncBase(
        envelopes = listOfNotNull(envelope).associateBy { it.id }, recordVersions = listOfNotNull(envelope).associate { it.id to version("old") },
        cursor = SyncCursor("old-cursor"), journalEstablished = true, accountIdentity = account, datasetIdentity = dataset,
    )

    private fun journal(desired: SyncEnvelope, offered: SyncEnvelope? = null) = SyncJournal(
        mapOf(desired.id to SyncJournal.Entry(desired, offered?.let { SyncJournal.Offered(it, 1, version("old")) }, if (offered == null) 1 else 2)),
    )

    /** A device with a checkpoint, stopped for [reason] in its first round. */
    private suspend fun EngineTestScope.stopped(
        reason: HaltReason,
        base: SyncBase,
        library: SyncEnvelope?,
        journal: SyncJournal = SyncJournal.EMPTY,
        account: SyncAccountIdentity? = accountA,
        dataset: SyncDatasetIdentity? = null,
        prepare: ScopedTransport.() -> Unit = {},
    ): Pair<Scoped, SyncEngine> {
        val h = scoped(account, dataset)
        h.device.base = base
        h.device.journal = journal
        library?.let { h.device.library.put(it) }
        h.transport.prepare()
        val engine = h.device.engine()
        assertHalted(engine.sync(), reason)
        return h to engine
    }

    // Binding

    @Test fun freshInstallBindsDurablyBeforeItsFirstFetch() = engineTest {
        val h = scoped()
        h.transport.beforeFetch = {
            assertNull(it)
            assertEquals(accountA, h.device.base.accountIdentity)
            assertTrue(h.device.base.journalEstablished)
        }
        assertIdle(h.device.engine().sync())
        assertEquals(1, h.transport.preflights)
        assertEquals(1, h.transport.fetches)
        assertTrue(h.transport.batches.isEmpty())
    }

    @Test fun sameAccountRestartKeepsCursorEnvelopesVersionsAndAmbiguousJournal() = engineTest {
        val h = scoped()
        val base = checkpoint(edit("confirmed", 1_000))
        val journal = journal(edit("desired", 3_000), edit("offered", 2_000))
        h.device.base = base
        h.device.journal = journal
        h.device.library.put(edit("desired", 3_000))
        h.transport.submitFailure = SyncTransportFailure.Unreachable("stop here")
        h.transport.beforeSubmit = { records, cursor ->
            assertEquals(SyncCursor("old-cursor"), cursor)
            assertEquals(version("old"), records.single().recordVersion)
        }
        assertIs<SyncEngineState.Offline>(h.device.engine().sync())
        assertEquals(1, h.transport.batches.size)
        assertEquals(0, h.transport.fetches)
        assertEquals(base, h.device.base)
        assertEquals(journal, h.device.journal)
    }

    @Test fun pristineCheckpointCanBeBoundWithoutInventingRemoteAncestry() = engineTest {
        val h = scoped()
        h.device.base = SyncBase(journalEstablished = true)
        h.device.journal = SyncJournal.EMPTY
        assertIdle(h.device.engine().sync())
        assertEquals(accountA, h.device.base.accountIdentity)
    }

    @Test fun meaningfulUnboundCheckpointRequiresReviewBeforeAnyDataPlaneCall() = engineTest {
        val base = checkpoint(edit("confirmed", 1_000), account = null)
        val journal = journal(edit("offered", 2_000), edit("offered", 2_000))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("offered", 2_000), journal)
        assertHalted(engine.state.value, HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_CHECKPOINT_UNBOUND)
        h.assertUntouched(base, journal)
    }

    @Test fun anExactOlderSpellingOfTheScopeIsRecognizedAfterALibraryRecovery() = engineTest {
        val h = scoped(accountA, datasetA)
        val confirmed = edit("old scope", 1_000)
        h.device.base = checkpoint(confirmed, account = accountC)
        h.device.journal = SyncJournal.EMPTY
        h.device.library.put(confirmed)
        h.transport.legacy = listOf(accountC)
        h.device.marker.write()
        h.device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 100.0, RecoveryContext.LocalLibraryQuarantine)
        val engine = h.device.engine()
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertTrue(h.device.base.requiresNonDestructiveLibraryMerge)
        assertIdle(engine.sync())
        val migrated = h.device.base
        assertEquals(accountA to datasetA, migrated.accountIdentity to migrated.datasetIdentity)
        assertTrue(!migrated.requiresNonDestructiveLibraryMerge)
        assertEquals(listOf("resync"), h.transport.resets)
        assertEquals(1, h.transport.batches.size)
    }

    // Another account

    @Test fun accountSwitchHaltsBeforeReadingOrUploadingThePreviousLibrary() = engineTest {
        val base = checkpoint(edit("account A", 1_000))
        val journal = journal(edit("edited", 2_000))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("edited", 2_000), journal, accountB)
        val detail = (engine.state.value as SyncEngineState.Halted).detail
        assertTrue(detail.arguments.isEmpty(), "a stop that may be logged names no account")
        h.assertUntouched(base, journal)

        assertHalted(h.device.relaunched().sync(), HaltReason.ACCOUNT_CHANGED)
        assertEquals(1, h.transport.preflights)
        h.assertUntouched(base, journal)
    }

    @Test fun accountlessTransportCannotReuseAnAccountBoundCheckpoint() = engineTest {
        val base = checkpoint(edit("scoped", 1_000))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("scoped", 1_000), account = null)
        assertHalted(engine.state.value, HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_SCOPE_MISSING)
        h.assertUntouched(base)
    }

    @Test fun explicitReviewRebindsOnlyAfterRemovingOldCursorVersionsAndOffer() = engineTest {
        val desired = edit("latest", 3_000)
        val (h, engine) = stopped(
            HaltReason.ACCOUNT_CHANGED, checkpoint(edit("confirmed", 1_000)), desired, journal(desired, edit("ambiguous", 2_000)), accountB,
        )
        assertIdle(engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT))
        h.transport.submitFailure = SyncTransportFailure.Unreachable("look at it")
        h.transport.beforeSubmit = { records, cursor ->
            assertNull(cursor)
            assertNull(records.single().recordVersion, "a generation of the old account never reaches the new one")
            assertEquals(desired, open(records.single()))
            assertEquals(SyncBase.afterReviewedReset(accountB, null), h.device.base)
        }
        assertIs<SyncEngineState.Offline>(engine.sync())
        assertEquals(1, h.transport.batches.size)
        val entry = h.device.journal.entry(id)!!
        assertEquals(desired, entry.desired)
        assertEquals(desired, entry.offered?.envelope)
        assertNull(entry.offered?.recordVersion)
        assertNull(h.device.halt)
    }

    @Test fun crashDuringReviewedAccountResetHaltsAgainWithoutContactingDataPlane() = engineTest {
        val base = checkpoint(edit("confirmed", 1_000))
        val journal = journal(edit("latest", 2_000), edit("confirmed", 1_000))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("latest", 2_000), journal, accountB)
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        h.device.disk.failing = { it.startsWith("write:") }
        assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED, SyncHaltCode.JOURNAL_NOT_SAVED)
        h.device.disk.failing = { false }
        assertEquals(base, h.device.base)
        assertEquals(journal, h.device.journal)

        val restarted = h.device.relaunched()
        assertHalted(restarted.sync(), HaltReason.ACCOUNT_CHANGED)
        assertEquals(SyncRecoveryAction.RECLAIM_RECOVERY, restarted.recoveryAction)
        assertTrue(h.transport.batches.isEmpty())
        assertEquals(0, h.transport.fetches)
    }

    @Test fun reviewedTransportResetRunsAfterJournalFenceAndFailureNeedsNewReview() = engineTest {
        val base = checkpoint(edit("old", 1_000))
        val latest = edit("latest", 2_000)
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, latest, account = accountB)
        assertTrue(h.transport.resets.isEmpty(), "noticing another account does not allow anything")
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        h.transport.beforeReset = {
            assertEquals(base, h.device.base)
            assertEquals(latest, h.device.journal.entry(id)?.desired)
            assertNull(h.device.journal.entry(id)?.offered)
        }
        h.transport.resetFailure = SyncTransportFailure.Unreachable("no")
        assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_RESET_NOT_FINISHED)
        assertEquals(listOf("account"), h.transport.resets)
        assertEquals(base, h.device.base)
        assertEquals(latest, h.device.journal.entry(id)?.desired)

        h.transport.resetFailure = null
        assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED)
        assertEquals(1, h.transport.resets.size, "one review, one attempt")
        assertEquals(SyncRecoveryAction.USE_CURRENT_ACCOUNT, engine.recoveryAction)
    }

    @Test fun reviewedResetCapturesUnjournaledLiveAndDeletedLocalState() = engineTest {
        val live = edit("still live", 1_000)
        val deleted = edit("deleted here", 1_000, MergeFixtures.id(2))
        val base = checkpoint(live).recordingConfirmed(deleted, version("old"))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, live, account = accountB)
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        h.transport.submitFailure = SyncTransportFailure.Unreachable("look at it")
        engine.sync()
        val sent = h.transport.batches.single().map { assertNull(it.recordVersion).let { _ -> open(it) } }.associateBy { it.id }
        assertEquals(live, sent[id])
        assertTrue(sent.getValue(deleted.id).deleted, "only the old base could tell that this one was deleted")
        assertTrue(h.device.journal.entry(deleted.id)!!.desired.deleted)
    }

    @Test fun accountResolutionFailureConsumesOneShotReviewAuthority() = engineTest {
        val base = checkpoint(edit("account A", 1_000))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("account A", 1_000), account = accountB)
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        h.transport.accountFailure = SyncTransportFailure.Unreachable("not now")
        val offline = assertIs<SyncEngineState.Offline>(engine.sync())

        // The review was about B. It must not carry over to whoever is signed in next.
        h.transport.accountFailure = null
        h.transport.account = accountC
        h.device.clock.time = offline.retryAfter + 1
        assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED)
        assertEquals(3, h.transport.preflights)
        assertTrue(h.transport.resets.isEmpty())
        h.assertUntouched(base)
    }

    /** Not in Swift: a used-up review does not let the round go past the stop that is still on disk. */
    @Test fun aStopOutlivesAReviewThatNeverStarted() = engineTest {
        val confirmed = edit("confirmed", 1_000)
        val (h, engine) = stopped(HaltReason.CHECKPOINT_UNREADABLE, checkpoint(confirmed), confirmed) {
            fetchFailure = SyncTransportFailure.CheckpointUnreadable("damaged")
        }
        engine.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
        h.transport.accountFailure = SyncTransportFailure.Unreachable("not now")
        engine.sync()
        h.transport.accountFailure = null
        h.transport.fetchFailure = null
        assertHalted(engine.sync(bypassingBackoff = true), HaltReason.CHECKPOINT_UNREADABLE)
        assertEquals(1, h.transport.fetches)
        engine.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
        assertIdle(engine.sync())
        assertEquals(listOf("checkpoint"), h.transport.resets)
        assertNull(h.device.halt)
    }

    @Test fun reviewedAccountResetIsBoundToTheExactPreflightIdentity() = engineTest {
        val base = checkpoint(edit("account A", 1_000))
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("account A", 1_000), account = accountB)
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        h.transport.beforeReset = { h.transport.account = accountC }
        assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED)
        assertEquals(1, h.transport.resets.size)
        assertTrue(h.transport.batches.isEmpty())
        assertEquals(base, h.device.base)
    }

    @Test fun reviewingAnUnrelatedHaltDoesNotResetAccountCheckpoint() = engineTest {
        val h = scoped()
        val base = checkpoint(edit("keep", 1_000))
        h.device.base = base
        h.device.journal = SyncJournal.EMPTY
        val engine = h.device.engine()
        engine.halt(HaltReason.MASS_DELETION, testDetail)
        assertIdle(engine.performRecovery(SyncRecoveryAction.REFRESH_DELETION_REVIEW))
        assertEquals(base, h.device.base)
        assertEquals(0, h.transport.preflights)
    }

    @Test fun reviewedAccountEventResetsTransportEvenWhenResolvedIdentityIsUnchanged() = engineTest {
        val confirmed = edit("confirmed", 1_000)
        val base = checkpoint(confirmed)
        val (h, engine) = stopped(HaltReason.ACCOUNT_CHANGED, base, confirmed) { fetchFailure = SyncTransportFailure.AccountChanged() }
        val latest = edit("latest", 2_000)
        h.device.library.put(latest)
        h.transport.fetchFailure = null
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        h.transport.beforeReset = { assertEquals(base, h.device.base) }
        h.transport.beforeFetch = { assertNull(it, "the new scheduler starts from the beginning") }
        assertIdle(engine.sync())
        assertEquals(listOf("account"), h.transport.resets)
        val sent = h.transport.batches.single().single()
        assertNull(sent.recordVersion)
        assertEquals(latest, open(sent))
    }

    // An unreadable checkpoint

    @Test fun reviewedUnreadableCheckpointUsesJournalFirstSameAccountResetAndFullFetch() = engineTest {
        val confirmed = edit("confirmed", 1_000)
        val latest = edit("latest", 2_000)
        val base = checkpoint(confirmed)
        val (h, engine) = stopped(HaltReason.CHECKPOINT_UNREADABLE, base, confirmed) {
            fetchFailure = SyncTransportFailure.CheckpointUnreadable("damaged")
        }
        assertEquals("damaged", h.device.halt?.detail?.arguments?.get("detail"))
        assertEquals(base, h.device.base)
        h.device.library.put(latest)
        h.transport.fetchFailure = null
        h.transport.nextCursor = SyncCursor("fresh")
        h.transport.beforeFetch = { assertNull(it) }
        h.transport.beforeReset = {
            assertEquals(base, h.device.base)
            assertEquals(latest, h.device.journal.entry(id)?.desired)
        }
        engine.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
        assertIdle(engine.sync())
        assertEquals(listOf("checkpoint"), h.transport.resets)
        assertEquals(latest, h.device.base.envelope(id))
        assertEquals(SyncCursor("fresh"), h.device.base.cursor)
        assertNull(h.device.halt)
    }

    @Test fun anUnreadableCheckpointSeenByThePreflightStopsBeforeTheLibraryIsRead() = engineTest {
        val base = checkpoint(edit("confirmed", 1_000))
        val (h, engine) = stopped(HaltReason.CHECKPOINT_UNREADABLE, base, null) { issue = SyncScopePreflight.CheckpointIssue.UNREADABLE }
        h.assertUntouched(base)
        engine.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
        assertIdle(engine.sync())
        assertEquals(listOf("checkpoint"), h.transport.resets)

        val other = stopped(HaltReason.ACCOUNT_CHANGED, base, null) { issue = SyncScopePreflight.CheckpointIssue.ACCOUNT_CHANGED }.first
        other.assertUntouched(base)
    }

    @Test fun failedCheckpointReviewResetConsumesApprovalBeforeAnyDataPlaneRetry() = engineTest {
        val confirmed = edit("confirmed", 1_000)
        val base = checkpoint(confirmed)
        val (h, engine) = stopped(HaltReason.CHECKPOINT_UNREADABLE, base, confirmed) {
            fetchFailure = SyncTransportFailure.CheckpointUnreadable("damaged")
        }
        h.device.library.put(edit("latest", 2_000))
        engine.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
        h.transport.resetFailure = SyncTransportFailure.Unreachable("no")
        assertHalted(engine.sync(), HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.CHECKPOINT_RESET_NOT_FINISHED)
        h.transport.resetFailure = null
        assertHalted(engine.sync(), HaltReason.CHECKPOINT_UNREADABLE)
        assertEquals(1, h.transport.resets.size)
        assertTrue(h.transport.batches.isEmpty())
        assertEquals(1, h.transport.fetches)
        assertEquals(base, h.device.base)
        assertEquals(edit("latest", 2_000), h.device.journal.entry(id)?.desired)
    }

    // A reset or replaced dataset

    private suspend fun EngineTestScope.remoteReset(): Triple<Scoped, SyncEngine, SyncBase> {
        val confirmed = edit("must remain", 1_000)
        val base = checkpoint(confirmed, dataset = datasetA)
        val (h, engine) = stopped(HaltReason.REMOTE_DATA_RESET, base, confirmed, dataset = datasetA) {
            fetchFailure = SyncTransportFailure.RemoteDataReset("zone_was_deleted")
        }
        h.transport.fetchFailure = null
        h.transport.nextCursor = SyncCursor("restored")
        return Triple(h, engine, base)
    }

    @Test fun reviewedRemoteDataResetRestoresCloudFromCurrentLocalLibrary() = engineTest {
        val (h, engine, _) = remoteReset()
        assertTrue(h.transport.resets.isEmpty())
        engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        assertIdle(engine.sync())
        assertEquals(listOf("remote"), h.transport.resets)
        assertEquals(edit("must remain", 1_000), open(h.transport.batches.single().single()))
        assertEquals(2, h.transport.fetches)
        assertNull(h.device.halt)
    }

    @Test fun staleRemoteResetReviewCannotResurrectAPeerClearedHalt() = engineTest {
        val (h, _, _) = remoteReset()
        val first = h.device.engine()
        val stale = h.device.engine()
        first.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        assertIdle(first.sync())
        val fetches = h.transport.fetches
        stale.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        stale.sync()
        assertEquals(listOf("remote"), h.transport.resets)
        assertTrue(stale.requiresTransportRestart)
        assertEquals(SyncEngineState.NeedsAttention(SyncEngineState.NeedsAttention.Cause.TransportRestartRequired), stale.state.value)
        assertEquals(fetches, h.transport.fetches)
        assertNull(h.device.halt)
    }

    @Test fun overlappingRemoteResetReviewsClaimOneDurableAttempt() = engineTest {
        val (h, _, _) = remoteReset()
        val first = h.device.engine()
        val overlapping = h.device.engine()
        first.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        assertNotNull(h.device.halt?.recoveryClaim)
        overlapping.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        assertHalted(overlapping.state.value, HaltReason.REMOTE_DATA_RESET)
        assertNull(overlapping.recoveryAction, "somebody is at it")
        assertHalted(overlapping.sync(), HaltReason.REMOTE_DATA_RESET)

        assertIdle(first.sync())
        assertTrue(!overlapping.sync().isHalted, "the other one notices that it is done")
        assertTrue(overlapping.requiresTransportRestart)
        overlapping.sync()
        assertEquals(1, h.transport.resets.size)
        assertNull(h.device.halt)
    }

    @Test fun aClaimOfAnotherLaunchRequiresExplicitTwoStepTakeover() = engineTest {
        val (h, _, _) = remoteReset()
        h.device.halt = h.device.halt!!.claimedBy(RecoveryClaim(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
        val engine = h.device.relaunched()
        assertEquals(SyncRecoveryAction.RECLAIM_RECOVERY, engine.recoveryAction)
        engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        engine.sync()
        assertTrue(h.transport.resets.isEmpty())
        engine.performRecovery(SyncRecoveryAction.RECLAIM_RECOVERY)
        assertEquals(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE, engine.recoveryAction)
        engine.sync()
        assertTrue(h.transport.resets.isEmpty(), "taking over does not carry anything out")
    }

    @Test fun crashAfterReviewedRemoteResetKeepsItsExactDurableReviewFence() = engineTest {
        val (h, engine, base) = remoteReset()
        engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        h.transport.beforeReset = { h.device.disk.failing = { it.startsWith("write:") } }
        assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET, SyncHaltCode.BASE_NOT_SAVED)
        h.device.disk.failing = { false }
        h.transport.beforeReset = {}
        assertEquals(base, h.device.base)
        assertEquals(HaltReason.REMOTE_DATA_RESET, h.device.halt?.reason)

        val restarted = h.device.relaunched()
        assertHalted(restarted.sync(), HaltReason.REMOTE_DATA_RESET)
        assertEquals(1, h.transport.resets.size)
        assertTrue(h.transport.batches.isEmpty())
        restarted.performRecovery(SyncRecoveryAction.RECLAIM_RECOVERY)
        restarted.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        assertIdle(restarted.sync())
        assertEquals(2, h.transport.resets.size)
        assertEquals(edit("must remain", 1_000), open(h.transport.batches.single().single()))
    }

    @Test fun datasetGenerationChangeHaltsBeforeProjectionAndSurvivesRestart() = engineTest {
        val confirmed = edit("old dataset", 1_000)
        val base = checkpoint(confirmed, dataset = datasetA)
        val (h, engine) = stopped(HaltReason.REMOTE_DATA_RESET, base, confirmed, dataset = datasetB)
        assertHalted(engine.state.value, HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_LIBRARY_REPLACED)
        h.assertUntouched(base)
        assertHalted(h.device.relaunched().sync(), HaltReason.REMOTE_DATA_RESET)
        assertEquals(1, h.transport.preflights)

        engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
        assertIdle(engine.sync())
        assertEquals(listOf("remote"), h.transport.resets)
        assertEquals(1, h.transport.batches.size)
        assertEquals(datasetB, h.device.base.datasetIdentity)
    }

    @Test fun accountReviewCannotAbsorbAConcurrentDatasetReplacement() = engineTest {
        val h = scoped(accountA, datasetB)
        val base = checkpoint(edit("local", 2_000), dataset = datasetA)
        h.device.base = base
        h.device.journal = SyncJournal.EMPTY
        val engine = h.device.engine()
        engine.halt(HaltReason.ACCOUNT_CHANGED, testDetail)
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_LIBRARY_REPLACED_DURING_ACCOUNT_REVIEW)
        assertTrue(h.transport.resets.isEmpty())
        h.assertUntouched(base)
    }

    @Test fun aMeaningfulBaseCannotSilentlyLoseItsDatasetFence() = engineTest {
        val base = checkpoint(edit("confirmed", 1_000))
        val (h, engine) = stopped(HaltReason.REMOTE_DATA_RESET, base, null, dataset = datasetB)
        assertHalted(engine.state.value, HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_CHECKPOINT_UNBOUND)
        h.assertUntouched(base)
    }

    @Test fun fetchFromAChangedDatasetCannotApplyOrAdvanceTheOldBase() = engineTest {
        val base = checkpoint(null, dataset = datasetA)
        val (h, _) = stopped(HaltReason.REMOTE_DATA_RESET, base, null, dataset = datasetA) {
            records = listOf(seal(edit("other dataset", 2_000)).copy(recordVersion = version("other")))
            nextCursor = SyncCursor("other")
            beforeFetch = { dataset = datasetB }
        }
        assertTrue(h.device.library.envelopes.isEmpty())
        assertEquals(base, h.device.base)
    }

    // An account that cannot be resolved

    @Test fun signedOutAccountCanRecoverWithoutDeletingOrRebindingCheckpoint() = engineTest {
        val h = scoped()
        h.transport.accountFailure = SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("sign in"))
        val engine = h.device.engine()
        assertEquals(SyncEngineState.NeedsAuthentication("sign in"), engine.sync())
        assertTrue(!h.device.hasBase, "a first launch that is signed out leaves nothing behind")
        h.transport.accountFailure = null
        assertIdle(engine.sync())
        assertEquals(accountA, h.device.base.accountIdentity)
    }

    @Test fun temporarilyUnavailableAccountRetriesWithoutDestroyingBinding() = engineTest {
        val h = scoped()
        h.device.base = SyncBase(journalEstablished = true, accountIdentity = accountA)
        h.device.journal = SyncJournal.EMPTY
        h.transport.accountFailure = SyncTransportFailure.Unreachable("not now")
        val engine = h.device.engine()
        val offline = assertIs<SyncEngineState.Offline>(engine.sync())
        assertEquals(accountA, h.device.base.accountIdentity)
        h.transport.accountFailure = null
        h.device.clock.time = offline.retryAfter
        assertIdle(engine.sync())
    }

    // Answers of somebody else

    @Test fun repliesFromAnotherOrUnknownAccountAreNotTrusted() {
        for (reply in listOf(accountB, null)) engineTest {
            val base = checkpoint(edit("confirmed", 1_000))
            val offered = journal(edit("offered", 2_000), edit("offered", 2_000))
            val (submit, _) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("offered", 2_000), offered) { answersAs = { reply } }
            assertEquals(1, submit.transport.batches.size)
            assertEquals(0, submit.transport.fetches)
            assertEquals(base, submit.device.base)
            assertEquals(offered, submit.device.journal)

            val (fetch, _) = stopped(HaltReason.ACCOUNT_CHANGED, base, edit("confirmed", 1_000)) {
                records = listOf(seal(edit("must not mix", 2_000, MergeFixtures.id(9))).copy(recordVersion = version("foreign")))
                nextCursor = SyncCursor("foreign")
                answersAs = { reply }
            }
            assertEquals(1, fetch.transport.fetches)
            assertEquals(libraryOf(edit("confirmed", 1_000)), fetch.device.library.envelopes)
            assertEquals(base, fetch.device.base)
        }
    }

    @Test fun failedBindingWriteStopsBeforeFetchAndLeavesCheckpointUnbound() = engineTest {
        val h = scoped()
        val unbound = SyncBase(journalEstablished = true)
        h.device.base = unbound
        h.device.journal = SyncJournal.EMPTY
        h.device.disk.failing = { it == "write:base.json" }
        assertHalted(h.device.engine().sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.BASE_NOT_SAVED)
        h.assertUntouched(unbound)
    }
}
