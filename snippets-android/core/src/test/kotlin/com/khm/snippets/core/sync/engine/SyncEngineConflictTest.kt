package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.PlainConflict
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.libraryOf
import com.khm.snippets.core.sync.journal.version
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Conflicts through the engine: the rounds of `SyncConflictDependencyTests.swift` (its
 * journal half is `sync.journal.SyncConflictDependencyTest`), `SyncConflictOrderingTests.swift`
 * and `SyncRestoredConflictCopyTests.swift`.
 */
class SyncEngineConflictTest {

    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val sourceId = UUID.fromString("30000000-0000-4000-8000-000000000001")

    private fun edit(device: String, ms: Long, body: String, id: UUID = sourceId) = MergeFixtures.plainEnvelope(id, ms, device, body)

    // Copies before sources

    private class Conflicted(
        val backend: InMemoryTransport,
        val deviceA: TestDevice<ValueLibrary>,
        val deviceB: TestDevice<ValueLibrary>,
        val engineA: SyncEngine,
        val engineB: SyncEngine,
        val copyId: UUID,
    )

    /** Both edited; B has merged and made the copy of A's losing body, and nothing of that is sent yet. */
    private suspend fun EngineTestScope.conflicted(): Conflicted {
        val backend = InMemoryTransport()
        val deviceA = valueDevice(a, backend)
        val deviceB = valueDevice(b, backend)
        val engineA = deviceA.engine()
        val engineB = deviceB.engine()
        deviceA.library.put(edit(a, 100, "ancestor"))
        engineA.sync()
        engineB.sync()
        deviceA.library.put(edit(a, 200, "edit on A"))
        deviceB.library.put(edit(b, 300, "edit on B"))
        engineA.sync()
        engineB.sync()
        return Conflicted(backend, deviceA, deviceB, engineA, engineB, deviceB.library.envelopes.keys.single { it != sourceId })
    }

    /** What the next round of [engine] sends, in its one batch. */
    private suspend fun EngineTestScope.nextBatch(backend: InMemoryTransport, engine: SyncEngine): List<SyncEnvelope> {
        val before = backend.submittedBatches.size
        engine.sync()
        return backend.submitted(before).single()
    }

    @Test fun sourceIsSubmittedOnlyAfterCopyAcceptance() = engineTest {
        val c = conflicted()
        assertEquals(listOf(c.copyId), nextBatch(c.backend, c.engineB).map { it.id })
        val source = nextBatch(c.backend, c.engineB).single()
        assertEquals(sourceId, source.id)
        assertTrue(source.x.isEmpty(), "the edge belongs to the journal, not to the wire")
        assertEquals("edit on B", contentOf(source))
        repeat(2) {
            c.engineA.sync()
            c.engineB.sync()
        }
        assertEquals(c.backend.held(), c.deviceA.library.envelopes)
        assertEquals(c.backend.held(), c.deviceB.library.envelopes)
        assertTrue(c.deviceB.journal.isEmpty)
    }

    @Test fun editingGeneratedCopyBeforeFirstAckDoesNotReplaceFrozenLosingSnapshot() = engineTest {
        val c = conflicted()
        val generated = c.deviceB.library.envelopes.getValue(c.copyId)
        val edited = MergeFixtures.plainEnvelope(c.copyId, 400, b, "written before the first reply", name = "Edited copy", x = generated.x)
        c.deviceB.library.put(edited)
        assertEquals("edit on A", contentOf(nextBatch(c.backend, c.engineB).single()))
        repeat(4) { c.engineB.sync() }
        assertEquals("written before the first reply", contentOf(c.backend.held()[c.copyId]))
    }

    @Test fun restartAfterPartialAcceptanceStillOffersCopyBeforeSource() = engineTest {
        val c = conflicted()
        val unrelated = UUID.fromString("10000000-0000-4000-8000-000000000001")
        c.deviceB.library.put(edit(b, 400, "independent", unrelated))
        c.backend.configure { acceptAtMostPerBatch = 1 }
        assertEquals(listOf(unrelated, c.copyId), nextBatch(c.backend, c.engineB).map { it.id })
        c.backend.configure { acceptAtMostPerBatch = null }
        val restarted = c.deviceB.relaunched()
        assertEquals(listOf(c.copyId), nextBatch(c.backend, restarted).map { it.id })
        assertEquals(listOf(sourceId), nextBatch(c.backend, restarted).map { it.id })
    }

    @Test fun deletingSourceAndCopyBeforeCopyAckPreservesCopyThenUploadsTombstones() = engineTest {
        val c = conflicted()
        c.deviceB.library.remove(sourceId, c.copyId)
        val preserved = nextBatch(c.backend, c.engineB).single()
        assertEquals(c.copyId, preserved.id)
        assertEquals("edit on A", contentOf(preserved), "the only copy of the losing body goes out first")
        assertEquals(sourceId to true, nextBatch(c.backend, c.engineB).single().let { it.id to it.deleted })
        assertEquals(c.copyId to true, nextBatch(c.backend, c.engineB).single().let { it.id to it.deleted })
        repeat(3) {
            c.engineA.sync()
            c.engineB.sync()
        }
        assertEquals(setOf(sourceId, c.copyId), c.backend.held().keys)
        assertTrue(c.backend.held().values.all { it.deleted })
        assertTrue(c.deviceA.library.envelopes.isEmpty())
        assertTrue(c.deviceB.library.envelopes.isEmpty())
    }

    @Test fun engineCrashAfterIdenticalConflictV2RebasesAndRequiresAcceptedV3Receipt() = engineTest {
        val conflict = PlainConflict(sourceId)
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(conflict.copy), seal(conflict.source)))
        fun versionOf(id: UUID) = backend.snapshot.single { it.id == id }.recordVersion
        val transport = HookedTransport(backend)
        val device = valueDevice(b, transport)
        device.base = SyncBase(cursor = backend.currentCursor, journalEstablished = true).recordingConfirmed(
            listOf(
                SyncBase.Confirmation(conflict.copy, versionOf(conflict.copy.id)),
                SyncBase.Confirmation(conflict.source, versionOf(sourceId)),
            ),
        )
        val first = versionOf(sourceId)
        device.journal = SyncJournal.EMPTY.stageConflictDependency(conflict.source, listOf(conflict.copy))
            .reconcileDependencies(conflict.both, device.base).let { it.markOffered(it.pending(device.base), device.base) }
        assertEquals(conflict.source, device.journal.dependency(sourceId)?.sourceOffered?.envelope)
        device.library.put(conflict.source, conflict.copy)

        // Somebody writes the same bytes again, so the offer can never land.
        backend.seed(listOf(seal(conflict.source)))
        val second = versionOf(sourceId)
        device.disk.beforeStep = { if (it == "library:apply") device.disk.failing = { step -> step == "write:journal.json" } }
        device.engine().sync()
        device.disk.beforeStep = {}
        device.disk.failing = { false }
        assertEquals(second, device.base.recordVersion(sourceId))
        assertEquals(first, device.journal.dependency(sourceId)?.sourceOffered?.recordVersion)

        // The next offer is made against the new generation, and the edge still needs its own acceptance.
        val restarted = device.relaunched()
        restarted.recoveryAction?.let { restarted.performRecovery(it) }
        transport.loseNextReply()
        transport.beforeSubmit = { records, _ ->
            assertEquals(second, records.single().recordVersion)
            assertEquals(conflict.source, open(records.single()))
            throw ProcessDeath()
        }
        assertFailsWith<ProcessDeath> { restarted.sync() }
        assertEquals(second, device.journal.dependency(sourceId)?.sourceOffered?.recordVersion)
        transport.beforeSubmit = { _, _ -> }
        transport.afterSubmit = { it }
        val accepting = device.relaunched()
        accepting.sync()
        assertEquals(versionOf(sourceId), accepting.confirmedBase.recordVersion(sourceId))
        assertFalse(versionOf(sourceId) == second)
        assertTrue(device.journal.isEmpty)
    }

    // Something unrelated on a reserved id

    @Test fun mismatchedLiveOccupantAtDeterministicCopyIDHaltsWithoutCASOverwrite() = engineTest {
        val backend = InMemoryTransport()
        val deviceA = valueDevice(a, backend)
        val deviceB = valueDevice(b, backend)
        val ancestor = edit(a, 100, "ancestor")
        deviceA.library.put(ancestor)
        val engineB = deviceB.engine()
        deviceA.engine().sync()
        engineB.sync()
        val editA = edit(a, 200, "edit on A")
        val editB = edit(b, 300, "edit on B")
        val generated = EnvelopeMerge.merge(ancestor, editB, editA).conflictCopies.single()
        val occupant = edit(b, 250, "unrelated", generated.id)
        deviceA.library.put(editA)
        deviceA.relaunched().sync()
        deviceB.library.put(editB, occupant)
        assertHalted(engineB.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.CONFLICT_COPY_COLLISION)
        assertEquals(occupant, deviceB.library.envelopes[generated.id])
        assertEquals(occupant, backend.held()[generated.id])
    }

    @Test fun unseenBackendOccupantAtPendingCopyIDQuarantinesBeforeLocalApply() = engineTest {
        val conflict = PlainConflict(sourceId)
        val occupant = edit("ccccccc3", 900, "unrelated backend occupant", conflict.copy.id)
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(conflict.ancestor)))
        val device = valueDevice(b, backend)
        device.base = SyncBase(cursor = backend.currentCursor, journalEstablished = true)
            .recordingConfirmed(conflict.ancestor, backend.snapshot.single().recordVersion)
        backend.seed(listOf(seal(occupant)))
        device.journal = SyncJournal.EMPTY.stageConflictDependency(conflict.source, listOf(conflict.copy))
        device.library.put(conflict.source, conflict.copy)
        val engine = device.engine()
        val stopped = assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.CONFLICT_COPY_COLLISION)
        assertEquals(conflict.both, device.library.envelopes)
        assertNull(engine.confirmedBase.envelope(conflict.copy.id))
        assertEquals(occupant, backend.held()[conflict.copy.id])
        assertEquals(conflict.ancestor, backend.held()[sourceId])
        val attempted = backend.submittedBatches.single().single()
        assertEquals(conflict.copy, open(attempted))
        assertNull(attempted.recordVersion)
        assertEquals(conflict.copy, device.journal.dependency(sourceId)?.requirements?.values?.single()?.snapshot)
        assertEquals<SyncEngineState>(stopped, engine.sync())
        assertEquals(1, backend.submittedBatches.size)
    }

    private fun occupants(copyId: UUID): List<SyncEnvelope> {
        val foreign = ConflictCopies.conflictCopyProvenance(UUID.fromString("39999999-0000-4000-8000-000000000001"), "f".repeat(64))
        val plain = edit("ccccccc3", 900, "independent occupant", copyId)
        return listOf(plain, plain.withExtension(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY, foreign))
    }

    @Test fun backendOccupantCannotReplaceCompletedPlainCopyAfterDependencyPrune() {
        val conflict = PlainConflict(sourceId)
        for (occupant in occupants(conflict.copy.id)) for (isDeletedHere in listOf(false, true)) engineTest {
            val backend = InMemoryTransport()
            backend.seed(listOf(seal(conflict.source), seal(conflict.copy)))
            val device = valueDevice(b, backend)
            device.base = SyncBase(cursor = backend.currentCursor, journalEstablished = true)
                .recordingConfirmed(backend.snapshot.map { SyncBase.Confirmation(open(it), it.recordVersion) })
            device.journal = SyncJournal.EMPTY
            // The tombstone of a deleted copy has no provenance. The id stays reserved all the same.
            device.library.envelopes = if (isDeletedHere) libraryOf(conflict.source) else conflict.both
            backend.seed(listOf(seal(occupant)))
            val before = device.library.envelopes
            val cursor = device.base.cursor
            val engine = device.engine()
            assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.CONFLICT_COPY_COLLISION)
            assertEquals(before, device.library.envelopes)
            assertEquals(conflict.copy, engine.confirmedBase.envelope(conflict.copy.id))
            assertEquals(cursor, engine.confirmedBase.cursor)
            assertEquals(occupant, backend.held()[conflict.copy.id])
            if (isDeletedHere) {
                val tombstone = backend.submitted().single().single()
                assertTrue(tombstone.deleted)
                assertTrue(tombstone.x.isEmpty())
                assertEquals(tombstone, device.journal.entry(conflict.copy.id)?.desired)
            } else {
                assertTrue(backend.submittedBatches.isEmpty())
            }
        }
    }

    // `SyncConflictOrderingTests`: one fetch, several generations

    private class OneFetch(val state: SyncEngineState, val device: TestDevice<ValueLibrary>, val engine: SyncEngine)

    /** A device with [ancestor] confirmed fetches [incoming] in one page; its own offers are put off. */
    private suspend fun EngineTestScope.fetch(ancestor: SyncEnvelope, local: SyncEnvelope, incoming: List<SyncEnvelope>): OneFetch {
        val transport = HookedTransport(InMemoryTransport())
        transport.afterSubmit = { reply ->
            SyncSubmission(reply.results.map { SyncSubmitResult(it.id, SyncSubmitOutcome.Rejected(SyncRejection.RateLimited(1.0))) }, null)
        }
        transport.afterFetch = {
            SyncFetch(incoming.mapIndexed { index, envelope -> seal(envelope).copy(recordVersion = version("incoming-$index")) }, SyncCursor("1"))
        }
        val device = valueDevice(a, transport)
        device.base = SyncBase(cursor = SyncCursor("0"), journalEstablished = true).recordingConfirmed(ancestor, version("ancestor"))
        device.journal = SyncJournal.EMPTY
        device.library.put(local)
        val engine = device.engine()
        return OneFetch(engine.sync(), device, engine)
    }

    @Test fun laterGenerationOfOneIDSupersedesEarlierGenerationWithoutAConflictCopy() = engineTest {
        val ancestor = edit(a, 100, "ancestor")
        val latest = edit(b, 300, "remote latest")
        val result = fetch(ancestor, ancestor, listOf(edit(b, 200, "remote intermediate"), latest))
        assertIdle(result.state)
        assertEquals(listOf(listOf(latest)), result.device.library.applied)
        assertEquals(libraryOf(latest), result.device.library.envelopes)
        assertEquals(version("incoming-1"), result.engine.confirmedBase.recordVersion(sourceId))
    }

    @Test fun editedRemoteConflictCopyIsNotTreatedAsConcurrentWithItsGeneratedAncestor() = engineTest {
        val conflict = PlainConflict(sourceId)
        val edited = conflict.editedCopy()
        for (incoming in listOf(listOf(conflict.winning, edited), listOf(edited, conflict.winning))) {
            val result = fetch(conflict.ancestor, conflict.losing, incoming)
            // The copy goes out once more before its edit is taken for known, and all offers were put off.
            assertIs<SyncEngineState.Offline>(result.state)
            assertEquals(libraryOf(conflict.winning, edited), result.device.library.envelopes, "the order of arrival decides nothing")
        }
    }

    /** The same as the app runs it: nothing of it is left to be sent, and no pause is needed to find out. */
    @Test fun anEditedCopyIsTakenForKnownInTheSameSync() = engineTest {
        val conflict = PlainConflict(sourceId)
        for (isCopyFirst in listOf(false, true)) {
            val backend = InMemoryTransport()
            backend.seed(listOf(seal(conflict.ancestor)))
            val device = valueDevice(a, backend)
            val engine = device.engine(followUpRounds = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS)
            assertIdle(engine.sync())
            device.library.put(conflict.losing)
            val incoming = listOf(conflict.winning, conflict.editedCopy())
            backend.seed((if (isCopyFirst) incoming.reversed() else incoming).map { seal(it) })
            assertIdle(engine.sync())
            assertEquals(incoming.toSet(), backend.held().values.toSet())
            assertEquals(libraryOf(conflict.winning, conflict.editedCopy()), device.library.envelopes)
            assertTrue(device.journal.isEmpty)
        }
    }

    @Test fun unrelatedRecordAtGeneratedCopyIDHaltsBeforeApplyInEitherArrivalOrder() = engineTest {
        val conflict = PlainConflict(sourceId)
        val unrelated = edit(b, 500, "unrelated", conflict.copy.id)
        for (incoming in listOf(listOf(conflict.winning, unrelated), listOf(unrelated, conflict.winning))) {
            val result = fetch(conflict.ancestor, conflict.losing, incoming)
            assertHalted(result.state, HaltReason.LOCAL_LIBRARY_QUARANTINED)
            assertEquals(libraryOf(conflict.losing), result.device.library.envelopes)
            assertTrue(result.device.library.applied.isEmpty())
        }
    }

    /** Not in Swift, which stops here for good: the copy was made elsewhere, seen there, and deleted. */
    @Test fun aCopyThatWasDeletedElsewhereIsNotMadeAgain() = engineTest {
        val conflict = PlainConflict(sourceId)
        val deletion = tombstone(conflict.copy.id, 600, b)
        for (incoming in listOf(listOf(conflict.winning, deletion), listOf(deletion, conflict.winning))) {
            val result = fetch(conflict.ancestor, conflict.losing, incoming)
            assertIdle(result.state)
            assertEquals(libraryOf(conflict.winning), result.device.library.envelopes)
        }
    }

    // `SyncRestoredConflictCopyTests`: a copy that is deleted and restored

    @Test fun aCopyRestoredAfterItsConfirmedDeletionKeepsItsIdentityOnEveryPeer() {
        for (peerAppliedTheDeletion in listOf(false, true)) engineTest {
            val conflict = PlainConflict(sourceId)
            val backend = InMemoryTransport()
            backend.seed(listOf(seal(conflict.source), seal(conflict.copy)))
            val mac = fileDevice(a, backend)
            val phone = fileDevice(b, backend)
            val macEngine = mac.engine()
            val phoneEngine = phone.engine()
            assertIdle(macEngine.sync())
            assertIdle(phoneEngine.sync())

            val copyId = conflict.copy.id
            val deleted = mac.library.delete(copyId)
            macEngine.noteUserDeletions(setOf(copyId))
            assertIdle(macEngine.sync())
            val tombstone = backend.held().getValue(copyId)
            assertTrue(tombstone.deleted)
            assertFalse(ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY in tombstone.x)
            if (peerAppliedTheDeletion) {
                assertIdle(phoneEngine.sync())
                assertFalse(copyId in phone.library.liveIds)
            }

            macEngine.cancelUserDeletions(setOf(copyId))
            mac.library.restore(deleted)
            assertIdle(macEngine.sync())
            val restored = backend.held().getValue(copyId)
            assertEquals(conflict.copy.fields, restored.fields)
            assertEquals(conflict.copy.x, restored.x)
            assertTrue(restored.hlc > tombstone.hlc)

            assertIdle(phoneEngine.sync())
            assertTrue(copyId in phone.library.liveIds)
            assertEquals(restored, phoneEngine.confirmedBase.envelope(copyId))
            val before = backend.submittedBatches.size
            repeat(3) {
                assertIdle(macEngine.sync())
                assertIdle(phoneEngine.sync())
            }
            assertTrue(backend.submitted(before).flatten().all { it == conflict.source }, "only the unchanged source may follow its copy")
            assertTrue(mac.journal.isEmpty && phone.journal.isEmpty)
        }
    }

    /** A copy published without its provenance, by a build that forgot it, stops the others until it is deleted again. */
    @Test fun deletingAnUnmarkedRestorationAgainReleasesAHaltedPeer() = engineTest {
        val conflict = PlainConflict(sourceId)
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(conflict.source), seal(conflict.copy)))
        val phone = fileDevice(b, backend)
        val engine = phone.engine()
        assertIdle(engine.sync())
        backend.seed(listOf(seal(conflict.copy.copy(x = emptyMap()).copy(hlc = MergeFixtures.hlc(5_000)))))
        assertHalted(engine.sync(), HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.CONFLICT_COPY_COLLISION)
        assertEquals(SyncRecoveryAction.CHECK_AGAIN, engine.recoveryAction)
        backend.seed(listOf(seal(tombstone(conflict.copy.id, 6_000))))
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertIdle(engine.sync())
        assertEquals(setOf(sourceId), phone.library.liveIds)
        assertTrue(engine.confirmedBase.envelope(conflict.copy.id)!!.deleted)
    }

    // Sealed conflicts

    /** The vault is locked when the conflict arrives, and the source changes again before it is opened. Swift never seals the copy then. */
    @Test fun aSealedLosingVersionIsPreservedHoweverLateTheVaultOpens() = engineTest {
        val conflict = SecureConflict()
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.survivor)))
        device.library.isUnlocked = false
        val engine = device.engine(followUpRounds = 2)
        assertEquals(SyncEngineState.WaitingForVault(1), engine.sync())
        assertNotNull(device.journal.dependency(conflict.survivor.id))

        // Another device cleans the source up. The carrier is now nowhere but in this journal.
        val cleaned = ConflictCopies.resolvingContentConflicts(conflict.survivor, mapOf(conflict.variant.extensionKey to conflict.variantValue))!!
        backend.seed(listOf(seal(cleaned.copy(hlc = MergeFixtures.hlc(9_000)))))
        engine.sync()
        assertFalse(conflict.variant.copyId in device.library.liveIds)

        device.library.isUnlocked = true
        repeat(3) { assertIdle(engine.sync()) }
        assertEquals("losing secret from device A", device.library.body(conflict.variant.copyId))
        assertEquals(setOf(conflict.survivor.id, conflict.variant.copyId), backend.held().filterValues { !it.deleted }.keys)
        assertTrue(device.journal.isEmpty)
        assertTrue(backend.held().values.none(ConflictCopies::hasUnresolvedContentConflict))
    }

    @Test fun conflictDataOfANewerFormatWaits() = engineTest {
        val id = UUID.randomUUID()
        val newer = MergeFixtures.plainEnvelope(id, 100, b, "body", x = mapOf("contentConflict.v9." + "a".repeat(64) to JsonValue.of("later")))
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(newer), seal(edit(b, 100, "ordinary"))))
        val device = fileDevice(a, backend, TestVault.SHARED)
        val engine = device.engine()
        assertEquals(SyncEngineState.WaitingForVault(1), engine.sync())
        assertEquals(setOf(sourceId), device.library.liveIds)
        assertNull(engine.confirmedBase.cursor)
    }
}
