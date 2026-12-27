package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.SyncEngineState.NeedsAttention.Cause
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.version
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncCursorKind
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireRecord
import org.junit.Test
import java.io.IOException
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `SyncEngineFaultInjectionTests.swift`, `SyncRecoveryFollowUpTests.swift`, the engine half of
 * `SyncRecordCASTests.swift` and `SyncOpaqueGenerationOrderingTests.swift`: crashes, lost
 * replies and stale generations in a fixed order.
 */
class SyncEngineFaultInjectionTest {

    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"

    private fun id(value: Int): UUID = MergeFixtures.id(value)

    private fun edit(id: UUID, device: String, ms: Long, content: String = "body", name: String = "name"): SyncEnvelope =
        MergeFixtures.plainEnvelope(id, ms, device, content, name = name, keyword = "keyword")

    // A library that has more than the base knows

    /**
     * The process died after filing a record and before confirming it, and the round after that
     * has to be repeated because the user changed something meanwhile. What arrived in the first
     * one is still no edit of the user's: its deletion counts, and a later version makes no conflict.
     */
    @Test fun aDeletionOfWhatArrivedBeforeACrashIsNotUndoneByARepeatedRound() = engineTest {
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(edit(id(1), b, 1_000)), seal(edit(id(3), b, 1_000, "first"))))
        val device = valueDevice(a, backend)
        device.library.afterApply = { device.disk.dieAt(1, after = false) }
        try {
            device.engine().sync()
            error("the round went on")
        } catch (_: ProcessDeath) {
        }
        device.library.afterApply = {}
        assertEquals(setOf(id(1), id(3)), device.library.envelopes.keys)

        backend.seed(listOf(seal(tombstone(id(1), 2_000, b)), seal(edit(id(2), b, 2_000)), seal(edit(id(3), b, 2_000, "second"))))
        val engine = device.relaunched()
        device.library.missNext = 1
        repeat(3) { engine.sync(bypassingBackoff = true) }
        assertIdle(engine.state.value)
        assertEquals(mapOf(id(2) to "body", id(3) to "second"), device.library.envelopes.mapValues { contentOf(it.value) })
        assertTrue(backend.held().getValue(id(1)).deleted)
    }

    /** The same, and the process dies a second time, at any step of the round that brings the deletion. */
    @Test fun aDeletionOfWhatArrivedBeforeACrashSurvivesASecondCrash() = engineTest {
        var step = 0
        var isOver = false
        while (!isOver) {
            step += 1
            for (after in listOf(false, true)) {
                val backend = InMemoryTransport()
                backend.seed(listOf(seal(edit(id(1), b, 1_000))))
                val device = valueDevice(a, backend)
                device.library.afterApply = { device.disk.dieAt(1, after = false) }
                assertFailsWith<ProcessDeath> { device.engine().sync() }
                device.library.afterApply = {}
                assertEquals(setOf(id(1)), device.library.envelopes.keys)

                backend.seed(listOf(seal(tombstone(id(1), 2_000, b))))
                val second = device.relaunched()
                device.disk.dieAt(step, after)
                try {
                    second.sync()
                    isOver = true
                } catch (_: ProcessDeath) {
                }
                val engine = device.relaunched()
                repeat(3) { engine.sync(bypassingBackoff = true) }
                assertIdle(engine.state.value)
                assertEquals(emptySet(), device.library.envelopes.keys, "step $step, after: $after")
                assertTrue(backend.held().getValue(id(1)).deleted, "step $step, after: $after")
                assertTrue(device.journal.isEmpty, "step $step, after: $after")
            }
        }
        assertTrue(step > 6, "died at $step steps")
    }

    // A commit whose reply was lost

    private fun afterLostReply(ancestor: String?, sent: String, then: (ValueLibrary, UUID) -> Unit, check: suspend EngineTestScope.(SyncEnvelope?, SyncEnvelope) -> Unit) =
        engineTest {
            val backend = InMemoryTransport()
            val transport = HookedTransport(backend)
            val device = valueDevice(a, transport)
            val id = id(1)
            if (ancestor != null) {
                device.library.put(edit(id, a, 100, ancestor))
                device.engine().sync()
            }
            device.library.put(edit(id, a, 200, sent))
            transport.loseNextReply()
            assertFailsWith<ProcessDeath> { device.engine().sync() }
            assertEquals(sent, contentOf(backend.held()[id]), "the server took it before the reply got lost")

            then(device.library, id)
            val restarted = device.relaunched()
            assertEquals(ancestor, contentOf(restarted.confirmedBase.envelope(id)))
            repeat(2) { restarted.sync() }
            check(device.library.envelopes[id], backend.held().getValue(id))
        }

    @Test fun newerEditAfterLostCreateAcknowledgementSurvivesRestart() =
        afterLostReply(null, "created", { library, id -> library.put(edit(id, a, 300, "newer")) }) { here, there ->
            assertEquals("newer", contentOf(here))
            assertEquals("newer", contentOf(there))
        }

    @Test fun newerEditAfterLostUpdateAcknowledgementSurvivesRestart() =
        afterLostReply("ancestor", "committed", { library, id -> library.put(edit(id, a, 300, "newest")) }) { here, there ->
            assertEquals("newest", contentOf(here))
            assertEquals("newest", contentOf(there))
        }

    @Test fun deleteAfterLostUpdateAcknowledgementSurvivesRestart() =
        afterLostReply("ancestor", "committed", { library, id -> library.remove(id) }) { here, there ->
            assertNull(here)
            assertTrue(there.deleted)
        }

    @Test fun deleteAfterLostCreateAcknowledgementSurvivesRestart() =
        afterLostReply(null, "short lived", { library, id -> library.remove(id) }) { here, there ->
            assertNull(here)
            assertTrue(there.deleted)
        }

    // Rejections and stale offers

    @Test fun permanentRejectionDoesNotPinOldOfferAfterPayloadIsFixed() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val refused = edit(id(6), a, 100, "refused")
        val fixed = edit(id(6), a, 200, "fixed")
        device.library.put(refused)
        backend.configure { rejectRecords[refused.id] = SyncRejection.Permanent("must be fixed") }
        val engine = device.engine()
        assertEquals(SyncEngineState.NeedsAttention(Cause.BackendRefused("must be fixed")), engine.sync())
        assertEquals(1, backend.fetchAttempts, "the fetch settles the offer before the refusal is reported")

        device.library.put(fixed)
        backend.configure { rejectRecords.clear() }
        assertIdle(engine.sync())
        assertEquals(listOf(refused, fixed), backend.submitted().flatten())
        assertEquals("fixed", contentOf(backend.held()[fixed.id]))
        engine.sync()
        assertEquals(2, backend.submittedBatches.size)
    }

    /** The rename has happened and forcing the folder fails: the offer is in the file, and not known to be there tomorrow. */
    @Test fun anOfferThatWasNeverForcedIsNotSent() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        assertIdle(device.engine().sync())
        val mine = edit(id(7), a, 200, "body", "name")
        device.library.put(mine)
        var isPending = false
        device.disk.afterStep = {
            if (it == "write:journal.json" && device.journal.entry(mine.id)?.offered != null && !isPending) {
                isPending = true
                throw IOException("the folder could not be forced")
            }
        }
        assertHalted(device.engine().sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.JOURNAL_NOT_SAVED)
        device.disk.afterStep = {}
        assertEquals(mine, device.journal.entry(mine.id)?.offered?.envelope, "the file has it already")

        device.disk.failing = { it == "force:journal.json" }
        val engine = device.relaunched()
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        assertTrue(backend.submittedBatches.isEmpty())

        device.disk.failing = { false }
        assertIdle(engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        assertIdle(engine.sync())
        assertEquals(listOf(mine), backend.held().values.toList())
    }

    @Test fun journalResolutionFailureRetainsOldCursorSoRestartCannotOverwriteRemote() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val device = valueDevice(a, transport)
        val ancestor = edit(id(7), a, 100, "ancestor", "ancestor name")
        val mine = edit(id(7), a, 200, "local body", "ancestor name")
        val theirs = edit(id(7), b, 300, "ancestor", "remote name")
        backend.seed(listOf(seal(ancestor)))
        val oldCursor = backend.currentCursor
        device.base = SyncBase(cursor = oldCursor, journalEstablished = true).recording(ancestor)
        device.journal = SyncJournal.EMPTY.reconcile(mapOf(mine.id to mine), device.base, a, 1.0).let { it.markOffered(it.pending(device.base)) }
        backend.seed(listOf(seal(theirs)))
        device.library.put(mine)
        // The journal cannot be written any more once the merge is in the library.
        device.disk.beforeStep = { if (it == "library:apply") device.disk.failing = { step -> step == "write:journal.json" } }
        assertHalted(device.engine().sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.JOURNAL_NOT_SAVED)
        device.disk.beforeStep = {}
        device.disk.failing = { false }

        assertEquals(theirs, device.base.envelope(mine.id))
        assertEquals(oldCursor, device.base.cursor, "the cursor waits for the stale offer to be settled")
        assertEquals(mine, device.journal.entry(mine.id)?.offered?.envelope)
        val merged = device.library.envelopes.getValue(mine.id)
        assertEquals("remote name" to "local body", merged.fields?.name to contentOf(merged))

        val restarted = device.relaunched()
        assertIdle(restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        transport.submissions.clear()
        restarted.sync()
        val replay = transport.submissions.single()
        assertTrue(replay.acceptedIds.isEmpty())
        assertIs<SyncRejection.Conflict>(replay.rejections.single().rejection)
        assertEquals(theirs, backend.held()[mine.id])

        restarted.sync()
        val there = backend.held().getValue(mine.id)
        assertEquals("remote name" to "local body", there.fields?.name to contentOf(there))
    }

    // Two devices with one ancestor

    @Test fun staleDisjointUpdateConflictsThenMergesWithoutLosingEitherField() = engineTest {
        val backend = InMemoryTransport()
        val deviceA = valueDevice(a, backend)
        val seenByB = HookedTransport(backend)
        val deviceB = valueDevice(b, seenByB)
        val engineA = deviceA.engine()
        val engineB = deviceB.engine()
        val id = id(10)
        deviceA.library.put(edit(id, a, 100, "original body", "original name"))
        engineA.sync()
        engineB.sync()
        deviceA.library.put(edit(id, a, 200, "original body", "renamed on A"))
        deviceB.library.put(edit(id, b, 300, "rewritten on B", "original name"))
        engineA.sync()
        engineB.sync()
        assertIs<SyncRejection.Conflict>(seenByB.submissions.last().rejections.single().rejection)

        engineB.sync()
        engineA.sync()
        for (held in listOf(deviceA.library.envelopes, deviceB.library.envelopes, backend.held())) {
            assertEquals("renamed on A" to "rewritten on B", held.getValue(id).fields?.name to contentOf(held[id]))
        }
    }

    // Tombstones and partial batches

    @Test fun createThenDeleteBeforeRestartStillUploadsATombstoneExactlyOnce() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val id = id(20)
        device.library.put(edit(id, a, 100, "doomed"))
        device.engine().sync()
        device.library.remove(id)
        device.relaunched().sync()
        assertTrue(backend.held().getValue(id).deleted)
        val batches = backend.submittedBatches.size
        device.relaunched().sync()
        assertEquals(batches, backend.submittedBatches.size)
        assertNull(device.library.envelopes[id])
    }

    @Test fun partialBatchRetryOnlyResubmitsRejectedTailAndIsIdempotent() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        backend.configure { acceptAtMostPerBatch = 1 }
        val ids = listOf(id(30), id(31), id(32))
        device.library.put(*ids.mapIndexed { index, id -> edit(id, a, 100L + index, "body $index") }.toTypedArray())
        val engine = device.engine(followUpRounds = 2)
        engine.sync()
        assertEquals(1, backend.submittedBatches.size, "a busy backend is not asked again at once")
        assertEquals(setOf(ids[0]), engine.confirmedBase.envelopes.keys)

        backend.configure { acceptAtMostPerBatch = null }
        repeat(2) { device.relaunched().sync() }
        assertEquals(listOf(ids, ids.drop(1)), backend.submittedBatches.map { batch -> batch.map { it.id } })
        assertEquals(ids.toSet(), backend.held().keys)
    }

    // `SyncRecoveryFollowUpTests`: a settled offer does not leave newer intent for the next poll

    /** What the coordinator writes when the transport key changes. */
    private fun TestDevice<ValueLibrary>.stageRekey() {
        val current = library.envelopes
        val confirmed = base
        journal = journal.reconcileDependencies(current, confirmed).reconcile(current, confirmed, name, clock())
            .prepareForTransportRekey(current, confirmed)
        base = confirmed.stagingTransportRekey()
    }

    @Test fun resealRecoveryUploadsTheEditBeforeAnotherDeviceBuildsOnIt() {
        for (isStagedAgain in listOf(false, true)) engineTest {
            val backend = InMemoryTransport()
            val transport = HookedTransport(backend)
            val deviceA = valueDevice(a, transport)
            val deviceB = valueDevice(b, backend)
            val id = id(40)
            deviceA.library.put(edit(id, a, 1_000, "first"))
            deviceA.engine().sync()
            deviceB.engine().sync()
            deviceA.library.put(edit(id, a, 2_000, "edit on A"))
            deviceA.stageRekey()
            transport.loseNextReply()
            assertFailsWith<ProcessDeath> { deviceA.relaunched(followUpRounds = 2).sync() }
            assertEquals("first", contentOf(backend.held()[id]), "the lost batch was the old version under the new key")

            if (isStagedAgain) deviceA.stageRekey()
            val engineA = deviceA.relaunched(followUpRounds = 2)
            assertIdle(engineA.sync())
            assertEquals("edit on A", contentOf(backend.held()[id]))

            val engineB = deviceB.engine(followUpRounds = 2)
            engineB.sync()
            deviceB.library.put(edit(id, b, 3_000, "edit on B"))
            engineB.sync()
            engineA.sync()
            assertEquals(listOf("edit on B"), deviceA.library.envelopes.values.map(::contentOf), "a sequence of edits is no conflict")
            assertEquals(1, backend.held().size)
        }
    }

    @Test fun lostAcknowledgementRecoveryAndNewerEditFinishInOneSync() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val device = valueDevice(a, transport)
        val id = id(41)
        device.library.put(edit(id, a, 100, "ancestor"))
        device.engine().sync()
        device.library.put(edit(id, a, 200, "committed"))
        transport.loseNextReply()
        assertFailsWith<ProcessDeath> { device.engine().sync() }
        device.library.put(edit(id, a, 300, "newer"))
        val engine = device.relaunched(followUpRounds = 2)
        assertIdle(engine.sync())
        assertEquals("newer", contentOf(backend.held()[id]))
        val submissions = backend.submittedBatches.size
        engine.sync()
        assertEquals(submissions, backend.submittedBatches.size)
    }

    // `SyncRecordCASTests`: generations

    /** One stored record, a compare-and-swap that may keep its reasons to itself, and a feed that can stay silent. */
    private class OneRecordBackend(var stored: WireRecord?) : SyncTransport by InMemoryTransport() {
        var explainsConflicts = true
        var deliversStored = false
        val batches = ArrayList<List<WireRecord>>()
        private var writes = 0

        override suspend fun fetchChanges(since: SyncCursor?) = SyncFetch(
            if (deliversStored) listOfNotNull(stored) else emptyList(),
            if (deliversStored) SyncCursor("after-stored") else since,
        )

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            batches.add(records)
            return SyncSubmission(
                records.map { record ->
                    val current = stored
                    val outcome = if (current != null && current.recordVersion != record.recordVersion) {
                        SyncSubmitOutcome.Rejected(SyncRejection.Conflict(current.takeIf { explainsConflicts }))
                    } else {
                        stored = record.copy(recordVersion = version("accepted-${++writes}"))
                        SyncSubmitOutcome.Accepted(record.rev, stored!!.recordVersion!!)
                    }
                    SyncSubmitResult(record.id, outcome)
                },
                at,
            )
        }
    }

    private class Generations(scope: EngineTestScope, id: UUID, a: String, b: String) {
        val ancestor = MergeFixtures.plainEnvelope(id, 100, a, "ancestor body", name = "ancestor name")
        val mine = MergeFixtures.plainEnvelope(id, 200, a, "local body", name = "ancestor name")
        val theirs = MergeFixtures.plainEnvelope(id, 300, b, "ancestor body", name = "remote name")
        val ancestorVersion = version("version-A")
        val theirVersion = version("version-B")
        val backend = OneRecordBackend(scope.seal(theirs).copy(recordVersion = theirVersion))
        val base = SyncBase(cursor = SyncCursor("before-B"), journalEstablished = true).recordingConfirmed(ancestor, ancestorVersion)
    }

    private fun assertMerged(envelope: SyncEnvelope?) =
        assertEquals("remote name" to "local body", envelope?.fields?.name to contentOf(envelope))

    @Test fun outgoingOfferCarriesAncestorVersionAndAcceptedVersionFencesJournalAck() = engineTest {
        val g = Generations(this, id(1), a, b)
        g.backend.stored = seal(g.ancestor).copy(recordVersion = g.ancestorVersion)
        val transport = HookedTransport(g.backend)
        val device = valueDevice(a, transport)
        device.base = g.base
        device.journal = SyncJournal.EMPTY
        device.library.put(g.mine)
        transport.afterSubmit = { reply -> reply.also { device.disk.failing = { it == "write:journal.json" } } }
        assertHalted(device.engine().sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.JOURNAL_NOT_SAVED)
        device.disk.failing = { false }

        assertEquals(g.ancestorVersion, g.backend.batches.single().single().recordVersion)
        assertEquals(g.mine, device.base.envelope(g.mine.id))
        assertEquals(version("accepted-1"), device.base.recordVersion(g.mine.id))
        assertEquals(g.mine, device.journal.entry(g.mine.id)?.offered?.envelope, "the base comes before forgetting the offer")
        assertEquals(g.ancestorVersion, device.journal.entry(g.mine.id)?.offered?.recordVersion)

        transport.afterSubmit = { it }
        val restarted = device.relaunched()
        restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        restarted.sync()
        assertEquals(1, g.backend.batches.size, "the acknowledgement is finished from the base, not by sending again")
        assertTrue(device.journal.isEmpty)
    }

    @Test fun staleOfferReplayCannotBorrowTheFetchedVersion() = engineTest {
        val g = Generations(this, id(2), a, b)
        g.backend.explainsConflicts = false
        g.backend.deliversStored = true
        val device = valueDevice(a, g.backend)
        device.base = g.base
        device.journal = SyncJournal.EMPTY.reconcile(mapOf(g.mine.id to g.mine), g.base, a, 1.0).let { it.markOffered(it.pending(g.base), g.base) }
        device.library.put(g.mine)
        device.disk.beforeStep = { if (it == "library:apply") device.disk.failing = { step -> step == "write:journal.json" } }
        assertHalted(device.engine().sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED)
        device.disk.beforeStep = {}
        device.disk.failing = { false }
        assertEquals(g.theirs, device.base.envelope(g.mine.id))
        assertEquals(g.theirVersion, device.base.recordVersion(g.mine.id))
        assertEquals(SyncCursor("before-B"), device.base.cursor)
        assertMerged(device.library.envelopes[g.mine.id])

        g.backend.explainsConflicts = true
        g.backend.deliversStored = false
        val restarted = device.relaunched()
        restarted.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        restarted.sync()
        assertEquals(g.ancestorVersion, g.backend.batches.last().single().recordVersion)
        assertEquals(g.theirs, open(g.backend.stored!!), "the replay did not overwrite what it had never seen")
        restarted.sync()
        assertMerged(open(g.backend.stored!!))
        assertEquals(g.theirVersion, g.backend.batches.last().single().recordVersion)
    }

    @Test fun conflictWithoutRemoteIsResolvedByNormalFetchAndMergedRetryUsesFetchedVersion() = engineTest {
        val g = Generations(this, id(4), a, b)
        g.backend.explainsConflicts = false
        g.backend.deliversStored = true
        val device = valueDevice(a, g.backend)
        device.base = g.base
        device.journal = SyncJournal.EMPTY
        device.library.put(g.mine)
        val engine = device.engine()
        assertIdle(engine.sync())
        assertEquals(g.theirs, open(g.backend.stored!!))
        assertEquals(g.theirVersion, device.base.recordVersion(g.mine.id))
        assertEquals(SyncCursor("after-stored"), device.base.cursor)
        assertNull(device.journal.entry(g.mine.id)?.offered)
        assertMerged(device.journal.entry(g.mine.id)?.desired)
        g.backend.deliversStored = false
        assertIdle(engine.sync())
        assertEquals(g.theirVersion, g.backend.batches.last().single().recordVersion)
        assertMerged(open(g.backend.stored!!))
    }

    @Test fun conflictWithoutRemoteAndEmptyFetchRetainsOfferCursorAndRetryableState() = engineTest {
        val g = Generations(this, id(5), a, b)
        g.backend.explainsConflicts = false
        val device = valueDevice(a, g.backend)
        device.base = g.base
        device.journal = SyncJournal.EMPTY
        device.library.put(g.mine)
        assertIs<SyncEngineState.Offline>(device.engine().sync())
        assertEquals(g.base, device.base)
        val offered = device.journal.entry(g.mine.id)?.offered
        assertEquals(g.mine, offered?.envelope)
        assertEquals(g.ancestorVersion, offered?.recordVersion)
        assertEquals(g.theirs, open(g.backend.stored!!))
        assertTrue(device.events.unexpected.isEmpty())
    }

    @Test fun authoritativeConflictRecordRebasesABaseWithoutVersionsAndRetriesWithItsVersion() = engineTest {
        val g = Generations(this, id(3), a, b)
        val device = valueDevice(a, g.backend)
        device.base = SyncBase(cursor = SyncCursor("old"), journalEstablished = true).recording(g.ancestor)
        device.journal = SyncJournal.EMPTY
        device.library.put(g.mine)
        val engine = device.engine()
        engine.sync()
        assertNull(g.backend.batches.single().single().recordVersion)
        assertEquals(g.theirs, open(g.backend.stored!!))
        assertEquals(g.theirVersion, engine.confirmedBase.recordVersion(g.mine.id))
        engine.sync()
        assertEquals(g.theirVersion, g.backend.batches.last().single().recordVersion)
        assertMerged(open(g.backend.stored!!))
    }

    // `SyncOpaqueGenerationOrderingTests`, and the other order

    private fun EngineTestScope.unreadable(id: UUID, version: String) =
        WireRecord(id, "unreadable", false, "not an envelope".toByteArray(), version(version))

    @Test fun opaqueThenValidForSameIDAppliesLatestAndAdvancesDurableCursorBeforeACK() = engineTest {
        val latest = edit(id(31), a, 200, "latest")
        val transport = HookedTransport(InMemoryTransport())
        val cursor = SyncCursor("delivered")
        transport.afterFetch = {
            SyncFetch(listOf(unreadable(latest.id, "earlier"), seal(latest).copy(recordVersion = version("latest"))), cursor, SyncCursorKind.LEGACY)
        }
        val device = valueDevice(a, transport)
        transport.beforeAcknowledge = { assertEquals(it, device.base.cursor, "the cursor is durable before the transport forgets") }
        val engine = device.engine()
        assertIdle(engine.sync())
        assertEquals(listOf(listOf(latest)), device.library.applied)
        assertEquals(version("latest"), engine.confirmedBase.recordVersion(latest.id))
        assertEquals(cursor, engine.confirmedBase.cursor)
        assertEquals(listOf<SyncCursor?>(cursor), transport.acknowledged)
    }

    @Test fun aNewerUnreadableGenerationIsNotReplacedByTheOlderOne() = engineTest {
        val older = edit(id(32), a, 200, "older")
        val withoutVersion = edit(id(33), a, 200, "no generation")
        val transport = HookedTransport(InMemoryTransport())
        transport.afterFetch = {
            SyncFetch(
                listOf(seal(older).copy(recordVersion = version("1")), unreadable(older.id, "2"), seal(withoutVersion)), SyncCursor("delivered"),
            )
        }
        val device = valueDevice(a, transport)
        val engine = device.engine()
        assertIdle(engine.sync())
        assertTrue(device.library.envelopes.isEmpty())
        assertNull(engine.confirmedBase.cursor)
        assertTrue(transport.acknowledged.isEmpty())
        assertEquals(2, device.events.reports.single().quarantined)
    }

    /** Only the disk of the device decides what survives; nothing of the failed launch does. */
    @Test fun anUnreadableProtocolFileIsLeftAsItIs() = engineTest {
        val device = valueDevice(a)
        val damaged = "{".toByteArray()
        device.disk.put(device.provider.baseFile, damaged)
        val engine = device.engine()
        assertHalted(engine.state.value, HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.BASE_UNREADABLE)
        engine.sync()
        assertContentEquals(damaged, device.disk.bytes(device.provider.baseFile))
        assertNotNull(engine.recoveryAction)
    }
}
