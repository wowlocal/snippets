package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.PlainConflict
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The histories in which the shipping Swift engine loses an edit, run on the real Swift
 * code by a separate reproduction. Here every edit has to survive.
 */
class SyncRegressionTest {

    private val id = UUID.fromString("30000000-0000-4000-8000-000000000001")
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"

    private fun version(device: String, ms: Long, body: String): SyncEnvelope =
        MergeFixtures.plainEnvelope(id, ms, device, body)

    private fun bodies(envelopes: Collection<SyncEnvelope>) = envelopes.filter { !it.deleted }.mapNotNull(::contentOf).sorted()

    /** Both devices edit the same body; B's round then stops between staging the conflict copy and the library. */
    private fun conflict(name: String, interrupt: suspend (TestDevice<ValueLibrary>) -> Unit) = engineTest {
        val backend = InMemoryTransport()
        val deviceA = valueDevice(a, backend)
        val deviceB = valueDevice(b, backend)
        deviceA.library.put(version(a, 100, "ancestor"))
        deviceA.engine().sync()
        deviceB.engine().sync()
        deviceA.library.put(version(a, 300, "edit on A"))
        deviceB.library.put(version(b, 200, "edit on B"))
        deviceA.engine().sync()

        interrupt(deviceB)
        repeat(6) {
            deviceB.relaunched().sync()
            deviceA.relaunched().sync()
        }
        val expected = listOf("edit on A", "edit on B")
        assertEquals(expected, bodies(backend.held().values), name)
        assertEquals(expected, bodies(deviceA.library.envelopes.values), name)
        assertEquals(expected, bodies(deviceB.library.envelopes.values), name)
        assertTrue(deviceB.journal.isEmpty, "$name: ${deviceB.journal}")
    }

    @Test fun aCrashBeforeTheMergeReachesTheLibraryKeepsBothEdits() = conflict("crash") { device ->
        device.disk.beforeStep = { if (it == "library:apply") throw ProcessDeath() }
        val engine = device.engine()
        assertFailsWith<ProcessDeath> { engine.sync() }
        device.disk.beforeStep = {}
    }

    @Test fun aFailedApplyKeepsBothEdits() = conflict("failure") { device ->
        device.disk.failing = { it == "library:apply" }
        device.engine().sync()
        device.disk.failing = { false }
    }

    @Test fun aLibraryThatChangedUnderTheMergeKeepsBothEdits() = conflict("compare-and-swap miss") { device ->
        device.library.missNext = 2
        device.engine().sync()
    }

    /** An edit is sent while the backend is away, and then the checkpoint is repaired. */
    @Test fun anEditOfferedBeforeARepairSurvivesTheRepair() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        device.library.put(version(a, 100, "confirmed"))
        device.engine().sync()
        device.library.put(version(a, 200, "edited offline"))
        backend.configure { unreachable = true }
        device.engine().sync()
        backend.configure { unreachable = false }

        // What the coordinator writes for a repair.
        val repaired = SyncBase.repairingCheckpoint(device.base, device.library.envelopes, UUID.randomUUID())
        val journal = device.journal.reconcileAfterReviewedLocalSnapshot(device.library.envelopes, repaired, a, device.clock())
        device.base = repaired
        device.journal = journal
        repeat(4) { assertIdle(device.relaunched().sync()) }
        assertEquals(listOf("edited offline"), bodies(backend.held().values))
        assertEquals(listOf("edited offline"), bodies(device.library.envelopes.values))
    }

    /** A record is fetched again with a new generation and the same bytes. Without the generation no later edit of it is ever accepted. */
    @Test fun aRecordThatOnlyChangedItsGenerationCanStillBeEdited() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val confirmed = version(a, 100, "confirmed")
        device.library.put(confirmed)
        val engine = device.engine()
        engine.sync()
        backend.seed(listOf(seal(confirmed)))
        engine.sync()
        assertEquals(backend.snapshot.single().recordVersion, device.base.recordVersion(id))
        val conflicts = backend.submittedBatches.size
        device.library.put(version(a, 200, "edited"))
        engine.sync()
        assertEquals(listOf("edited"), bodies(backend.held().values))
        assertEquals(conflicts + 1, backend.submittedBatches.size, "accepted at the first try")
    }

    /** Not from the reproduction: found by the simulation. */
    @Test fun aDeletionOfAVersionWhoseReplyWasLostIsNotUndone() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val deviceA = valueDevice(a, transport)
        val deviceB = valueDevice(b, backend)
        deviceA.library.put(version(a, 100, "first"))
        deviceA.engine().sync()
        deviceA.library.put(version(a, 200, "second"))
        transport.loseNextReply()
        assertFailsWith<ProcessDeath> { deviceA.engine().sync() }

        val engineB = deviceB.engine()
        engineB.sync()
        assertEquals(listOf("second"), bodies(deviceB.library.envelopes.values))
        deviceB.library.remove(id)
        engineB.noteUserDeletions(setOf(id))
        engineB.sync()

        repeat(2) { assertIdle(deviceA.relaunched().sync()) }
        assertTrue(deviceA.library.envelopes.isEmpty(), "the other user deleted exactly this version")
        assertTrue(backend.held().getValue(id).deleted)
    }

    /** Found by the simulation: B writes on top of A's deletion, whose reply is lost, and then the user of A undoes it. */
    @Test fun aRestoredTextTheOtherDeviceNeverSawIsKept() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val deviceA = valueDevice(a, transport)
        val deviceB = valueDevice(b, backend)
        deviceA.library.put(version(a, 100, "first"))
        deviceA.engine().sync()
        deviceB.engine().sync()
        val restored = version(a, 200, "edit on A")
        deviceA.library.put(restored)
        deviceA.engine().sync()

        deviceA.library.remove(id)
        deviceA.engine().noteUserDeletions(setOf(id))
        transport.loseNextReply()
        assertFailsWith<ProcessDeath> { deviceA.engine().sync() }
        deviceB.library.put(version(b, 2_000_000, "edit on B"))
        repeat(2) { assertIdle(deviceB.engine().sync()) }
        assertEquals(listOf("edit on B"), bodies(backend.held().values), "an edit beats a deletion")

        deviceA.library.put(restored)
        repeat(3) {
            assertIdle(deviceA.relaunched().sync())
            assertIdle(deviceB.engine().sync())
        }
        val expected = listOf("edit on A", "edit on B")
        assertEquals(expected, bodies(backend.held().values))
        assertEquals(expected, bodies(deviceA.library.envelopes.values))
        assertEquals(expected, bodies(deviceB.library.envelopes.values))
    }

    /** The same with an edit instead of the deletion: it arrives without A knowing, B goes on from it, and A's user undoes it. */
    @Test fun aTextRestoredOverAnEditThatMayHaveArrivedIsKept() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val deviceA = valueDevice(a, transport)
        val deviceB = valueDevice(b, backend)
        val first = version(a, 100, "first")
        deviceA.library.put(first)
        deviceA.engine().sync()
        deviceA.library.put(version(a, 200, "second"))
        transport.loseNextReply()
        assertFailsWith<ProcessDeath> { deviceA.engine().sync() }
        deviceB.engine().sync()
        assertEquals(listOf("second"), bodies(deviceB.library.envelopes.values), "B never saw the first text")
        deviceB.library.put(version(b, 300, "third"))
        deviceB.engine().sync()

        deviceA.library.put(first)
        repeat(3) {
            assertIdle(deviceA.relaunched().sync())
            assertIdle(deviceB.engine().sync())
        }
        val expected = listOf("first", "third")
        assertEquals(expected, bodies(backend.held().values))
        assertEquals(expected, bodies(deviceA.library.envelopes.values))
        assertEquals(expected, bodies(deviceB.library.envelopes.values))
    }

    /** Also found by the simulation: the clock of the device that edited is behind. */
    @Test fun takingOverAnEditIsNotAnEdit() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        fun at(ms: Long, updatedAt: Double, body: String) =
            MergeFixtures.plainEnvelope(id, ms, b, body, updatedAt = updatedAt)
        backend.seed(listOf(seal(at(100, updatedAt = 50.0, body = "first"))))
        val engine = device.engine()
        engine.sync()
        val edited = at(200, updatedAt = 20.0, body = "second")
        backend.seed(listOf(seal(edited)))
        repeat(2) { engine.sync() }
        assertEquals(edited, device.library.envelopes[id])
        assertTrue(backend.submittedBatches.isEmpty(), "nobody changed anything on this device")
    }

    /** Kills [device] once it has written a merge to its library, before anything says so. */
    private suspend fun dieAfterApplying(device: SimpleFileDevice) {
        device.disk.beforeStep = { if (it == "library:sidecar" && "library:apply" in device.disk.log.takeLast(1)) throw ProcessDeath() }
        assertFailsWith<ProcessDeath> { device.engine().sync() }
        device.disk.beforeStep = {}
    }

    /**
     * Also found by the simulation. `snippets.json` cannot hold where a conflict copy came
     * from. A device that died right after receiving one used to publish it without, once
     * somebody had deleted the original, and every other device then stopped for good.
     */
    @Test fun aConflictCopyThatWasJustAppliedKeepsItsProvenance() = engineTest {
        val backend = InMemoryTransport()
        val conflict = PlainConflict()
        backend.seed(listOf(seal(conflict.source), seal(conflict.copy)))
        val device = fileDevice(a, backend)
        dieAfterApplying(device)
        assertEquals(setOf(conflict.source.id, conflict.copy.id), device.library.liveIds)

        backend.seed(listOf(seal(tombstone(conflict.copy.id, 5_000, b))))
        device.library.edit(conflict.copy.id, name = "kept")
        val engine = device.relaunched()
        repeat(3) { assertIdle(engine.sync()) }
        val published = backend.held().getValue(conflict.copy.id)
        assertEquals("kept", published.fields?.name)
        assertTrue(ConflictCopies.hasValidConflictCopyIdentity(published))
    }

    /** What arrived unchanged before the process died is not an edit that wins over a deletion. */
    @Test fun aRecordThatWasJustAppliedIsNotAnEdit() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        backend.seed(listOf(seal(version(b, 100, "arrives"))))
        dieAfterApplying(device)
        assertEquals(setOf(id), device.library.liveIds)
        backend.seed(listOf(seal(tombstone(id, 5_000, b))))
        val engine = device.relaunched()
        repeat(2) { assertIdle(engine.sync()) }
        assertTrue(device.library.liveIds.isEmpty())
        assertTrue(backend.held().getValue(id).deleted)
        assertTrue(device.journal.isEmpty)
    }

    /** Two devices seal the same conflict copy. The second one must not publish its own seal as an edit. */
    @Test fun aCopyAnotherDeviceHasSealedIsNotSealedAgain() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        backend.seed(listOf(seal(conflict.survivor)))
        val devices = listOf(a, b).map { fileDevice(it, backend, TestVault.SHARED) }
        val engines = devices.map { it.engine() }
        // Both have sealed a copy of their own before either is published.
        engines.forEach { assertIdle(it.sync()) }
        fun published() = backend.snapshot.firstOrNull { it.id == conflict.variant.copyId }?.recordVersion
        assertIdle(engines[0].sync())
        val first = published()
        assertNotNull(first)
        repeat(4) { engines.forEach { engine -> assertIdle(engine.sync()) } }
        assertEquals(first, published(), "the second device took over the copy of the first")
        for (device in devices) assertEquals(2, device.library.liveIds.size)
    }

    /** The backend has the pair already, so changes of both are ordinary changes and are sent once. */
    @Test fun editsOfAFinishedConflictPairAreSentOnce() = engineTest {
        val backend = InMemoryTransport()
        val conflict = PlainConflict()
        backend.seed(listOf(seal(conflict.source), seal(conflict.copy)))
        val device = valueDevice(b, backend)
        val engine = device.engine(followUpRounds = 2)
        repeat(2) { assertIdle(engine.sync()) }
        val source = MergeFixtures.plainEnvelope(conflict.source.id, 900, b, "source, edited")
        val copy = conflict.editedCopy(revision = 950)
        device.library.put(source, copy)
        val before = backend.submittedBatches.size
        repeat(3) { assertIdle(engine.sync()) }
        assertEquals(setOf(source, copy), backend.held().values.toSet())
        assertEquals(listOf(source, copy), backend.submitted(before).flatten(), "each once")
    }

    /** A saw the conflict only with its vault locked. By the time it can seal the copy, B's user has deleted B's. */
    @Test fun aCopyDeletedWhileTheVaultWasLockedDoesNotComeBack() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val deviceA = fileDevice(a, transport, TestVault.SHARED)
        val deviceB = fileDevice(b, backend, TestVault.SHARED)
        deviceA.library.add(id, "ancestor", secure = true)
        assertIdle(deviceA.engine().sync())
        assertIdle(deviceB.engine().sync())
        deviceA.library.edit(id, body = "edit on A")
        transport.loseNextReply()
        assertFailsWith<ProcessDeath> { deviceA.engine().sync() }
        deviceB.library.edit(id, body = "edit on B")
        val engineB = deviceB.engine(followUpRounds = 2)
        repeat(3) { assertIdle(engineB.sync()) }
        assertEquals(setOf("edit on A", "edit on B"), deviceB.library.bodies().values.toSet())
        val copy = deviceB.library.bodies().entries.single { it.value == "edit on A" && it.key != id }.key
        deviceB.library.delete(copy)
        engineB.noteUserDeletions(setOf(copy))
        repeat(2) { assertIdle(engineB.sync()) }
        assertTrue(backend.held().getValue(copy).deleted)

        deviceA.library.isUnlocked = false
        val engineA = deviceA.relaunched(followUpRounds = 2)
        engineA.sync()
        deviceA.library.isUnlocked = true
        repeat(3) {
            assertIdle(engineA.sync())
            assertIdle(engineB.sync())
        }
        for (device in listOf(deviceA, deviceB)) assertEquals(mapOf(id to "edit on B"), device.library.bodies(), device.name)
        assertTrue(backend.held().getValue(copy).deleted)
        assertTrue(deviceA.journal.isEmpty && deviceB.journal.isEmpty)
    }

    /** The same when the deletion is known here before the conflict comes by again, in another device's version of the record. */
    @Test fun aCopyWhoseDeletionIsConfirmedIsNotInstalledAgain() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        val copy = conflict.variant.copyId
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.ancestor), seal(tombstone(copy, 5_000, b))))
        assertIdle(device.engine().sync())
        assertTrue(device.base.envelope(copy)!!.deleted)
        device.library.isUnlocked = false
        backend.seed(listOf(seal(conflict.survivor)))
        val engine = device.relaunched(followUpRounds = 2)
        engine.sync()
        device.library.isUnlocked = true
        repeat(3) { assertIdle(engine.sync()) }
        assertEquals(setOf(conflict.survivor.id), device.library.liveIds)
        assertTrue(backend.held().getValue(copy).deleted)
        assertTrue(device.journal.isEmpty)
    }

    /** The user deletes the record between the fetch and the apply, and takes it back later. */
    @Test fun aRecordRestoredAfterARefusedApplyIsKept() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val device = valueDevice(a, transport)
        val mine = version(a, 100, "kept")
        device.library.put(mine)
        val engine = device.engine(followUpRounds = 2)
        // The echo of the first upload is about to be applied.
        device.disk.afterStep = {
            if (it == "write:journal.json" && device.journal.arrivals.isNotEmpty()) {
                device.disk.afterStep = {}
                device.library.remove(id)
                engine.noteUserDeletions(setOf(id))
                device.library.missNext = 1
            }
        }
        // The deletion goes out, and the connection is lost before the fetch.
        transport.beforeFetch = { if (device.library.envelopes.isEmpty()) throw SyncTransportFailure.Unreachable("gone") }
        engine.sync()
        transport.beforeFetch = {}
        assertTrue(backend.held().getValue(id).deleted)
        engine.cancelUserDeletions(setOf(id))
        device.library.put(mine)
        // The restored text cannot be sent yet, and the deletion comes by again.
        backend.configure { acceptAtMostPerBatch = 0 }
        engine.sync(bypassingBackoff = true)
        backend.configure { acceptAtMostPerBatch = null }
        repeat(3) { assertIdle(engine.sync(bypassingBackoff = true)) }
        assertEquals(listOf("kept"), bodies(device.library.envelopes.values))
        assertEquals(listOf("kept"), bodies(backend.held().values))
    }

    /** Out of the vault, deleted and taken back, all between two rounds. Without its provenance it would stop every other device. */
    @Test fun aDemotedCopyThatIsDeletedAndRestoredKeepsItsProvenance() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        val deviceA = fileDevice(a, backend, TestVault.SHARED)
        val deviceB = fileDevice(b, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.survivor)))
        val engineA = deviceA.engine(followUpRounds = 2)
        val engineB = deviceB.engine(followUpRounds = 2)
        repeat(3) {
            assertIdle(engineA.sync())
            assertIdle(engineB.sync())
        }
        val copy = conflict.variant.copyId
        deviceA.library.demote(copy)
        val deleted = deviceA.library.delete(copy)
        engineA.noteUserDeletions(setOf(copy))
        assertIdle(engineA.sync())
        engineA.cancelUserDeletions(setOf(copy))
        deviceA.library.restore(deleted)
        repeat(2) { assertIdle(engineA.sync()) }
        repeat(2) { assertIdle(engineB.sync()) }
        val published = backend.held().getValue(copy)
        assertFalse(published.deleted || published.secure)
        assertTrue(ConflictCopies.hasValidConflictCopyIdentity(published))
        assertEquals(deviceA.library.bodies(), deviceB.library.bodies())
    }

    /** A restored library brings back a record that still carries a losing version. It has to be sealed before the review. */
    @Test fun aRecoveredLibraryWithAnUnsealedConflictIsReviewed() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.survivor)))
        assertIdle(device.engine().sync())
        val carrying = device.library.delete(conflict.survivor.id)
        assertTrue(conflict.carrierKey in carrying.record!!.x, "it still carries the losing version")
        device.library.restore(carrying)
        val engine = device.engine(followUpRounds = 2)
        repeat(3) { assertIdle(engine.sync()) }
        val bodies = device.library.bodies()
        assertEquals(2, bodies.size)
        engine.close()

        device.marker.write()
        device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
        device.library.delete(conflict.survivor.id)
        device.library.restore(carrying)
        val recovered = device.relaunched(followUpRounds = 2)
        assertIdle(recovered.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        repeat(4) { assertIdle(recovered.sync()) }
        assertEquals(bodies, device.library.bodies())
        assertTrue(device.journal.isEmpty)
    }

    /**
     * A shipping Swift device can publish a record with a losing version attached again whose
     * copy exists already, and has been edited since. The edit must stay.
     */
    @Test fun aLosingVersionThatComesBackDoesNotReplaceItsEditedCopy() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.survivor)))
        val engine = device.engine(followUpRounds = 2)
        repeat(3) { assertIdle(engine.sync()) }
        val copyId = conflict.variant.copyId
        val copy = backend.held().getValue(copyId)
        val edited = TestVault.SHARED.envelope(copyId, "edited elsewhere", 5_000, b, name = copy.fields!!.name, x = copy.x)
        for (together in listOf(true, false)) {
            backend.seed(if (together) listOf(seal(edited), seal(conflict.survivor)) else listOf(seal(conflict.survivor)))
            val before = backend.submittedBatches.size
            repeat(4) { assertIdle(engine.sync()) }
            assertEquals("edited elsewhere", device.library.body(copyId))
            val sent = backend.submitted(before).flatten()
            assertTrue(sent.none { it.id == copyId }, "the copy needs nothing: $sent")
            assertEquals(edited, backend.held().getValue(copyId))
            assertTrue(sent.isEmpty(), "nor does its source: a Swift device would only attach the losing version again")
            assertFalse(ConflictCopies.hasUnresolvedContentConflict(device.library.project(device.base.envelopes).envelopes.getValue(conflict.survivor.id)))
        }
    }

    /**
     * The same, while the user of this device has deleted the copy and taken it back: the journal
     * holds the restored copy as the one to publish, which is not what the losing version says.
     * The shipping Swift engine stops for good at that ("prepared conflict-copy evidence was
     * malformed or unauthenticated").
     */
    @Test fun aLosingVersionThatComesBackToARestoredCopyStopsNothing() = engineTest {
        for (body in listOf(null, "edited after the restoration")) {
            val backend = InMemoryTransport()
            val conflict = SecureConflict()
            val device = fileDevice(a, backend, TestVault.SHARED)
            backend.seed(listOf(seal(conflict.survivor)))
            val engine = device.engine(followUpRounds = 2)
            repeat(3) { assertIdle(engine.sync()) }
            val copy = conflict.variant.copyId
            val before = device.library.bodies()
            val deleted = device.library.delete(copy)
            engine.noteUserDeletions(setOf(copy))
            assertIdle(engine.sync())
            engine.cancelUserDeletions(setOf(copy))
            device.library.restore(deleted)
            if (body != null) device.library.edit(copy, body = body)
            // The round that sends the restored copy meets the source with its losing version.
            backend.seed(listOf(seal(conflict.survivor)))
            repeat(4) { assertIdle(engine.sync()) }
            assertEquals(if (body == null) before else before + (copy to body), device.library.bodies())
            assertEquals(body ?: before.getValue(copy), TestVault.SHARED.reveal(device.library.files.vault!!.record(copy)!!))
            assertFalse(backend.held().getValue(copy).deleted)
            assertTrue(device.journal.isEmpty, "${device.journal}")
        }
    }

    /**
     * Another app attaches a losing version to the record the user has just deleted here. Is its
     * copy on the backend already, the deletion stands. If not, this is the only place that has
     * that text, and the shared merge rule keeps the record: it is another version than the one
     * that was deleted. The text gets its copy and the deleted snippet is back, on Swift and Linux too.
     */
    @Test fun aLosingVersionNobodyHasSavedYetTakesBackTheDeletion() = engineTest {
        for (isSaved in listOf(true, false)) {
            val backend = InMemoryTransport()
            val conflict = SecureConflict()
            val source = conflict.survivor.id
            val copy = conflict.variant.copyId
            val deleted = ConflictCopies.withoutSecureVariants(conflict.survivor)
            if (isSaved) {
                val other = fileDevice(b, backend, TestVault.SHARED)
                backend.seed(listOf(seal(conflict.survivor)))
                repeat(3) { assertIdle(other.engine(followUpRounds = 2).sync()) }
                assertTrue(copy in backend.held())
            }
            backend.seed(listOf(seal(deleted)))
            val device = fileDevice(a, backend, TestVault.SHARED)
            val engine = device.engine(followUpRounds = 2)
            assertIdle(engine.sync())
            device.library.delete(source)
            engine.noteUserDeletions(setOf(source))
            backend.seed(listOf(seal(conflict.survivor)))
            repeat(4) { assertIdle(engine.sync()) }
            assertEquals(if (isSaved) setOf(copy) else setOf(copy, source), device.library.liveIds.toSet(), "saved: $isSaved")
            assertEquals(isSaved, backend.held().getValue(source).deleted)
            assertFalse(backend.held().getValue(copy).deleted)
            assertTrue(device.journal.isEmpty)
        }
    }

    /**
     * Every device that meets a conflict seals the same copy for itself. The user of this one
     * deletes it before it was sent, and another device has published its own meanwhile. That is
     * the version that was deleted, under another seal.
     */
    @Test fun theDeletionOfACopyIsNotUndoneByTheSameCopyOfAnotherDevice() = engineTest {
        for (isRelaunched in listOf(false, true)) {
            val backend = InMemoryTransport()
            val conflict = SecureConflict()
            val copy = conflict.variant.copyId
            val offline = HookedTransport(backend)
            val device = fileDevice(a, offline, TestVault.SHARED)
            backend.seed(listOf(seal(conflict.survivor)))
            // It takes in the source and makes the copy, and gets no further.
            var engine = device.engine(followUpRounds = 0)
            engine.sync()
            assertTrue(copy in device.library.liveIds)
            assertFalse(copy in backend.held())
            val other = fileDevice(b, backend, TestVault.SHARED).engine(followUpRounds = 2)
            repeat(3) { assertIdle(other.sync()) }
            assertTrue(copy in backend.held())

            device.library.delete(copy)
            if (isRelaunched) engine = device.relaunched() else engine.noteUserDeletions(setOf(copy))
            repeat(4) { engine.sync() }
            assertEquals(setOf(conflict.survivor.id), device.library.liveIds.toSet(), "relaunched: $isRelaunched")
            assertTrue(backend.held().getValue(copy).deleted)
            assertTrue(device.journal.isEmpty)
        }
    }
}
