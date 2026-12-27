package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every kind of round, cut short at every point where something durable happens or the
 * backend is asked: once just before it and once just after. Then the app starts again, the
 * user confirms whatever is asked, and the outcome has to be the one of an undisturbed run.
 */
class EngineCrashTest : CrashHistories({ name, transport, vault -> fileDevice(name, transport, vault) })

/** One device with the library a kind of crash test is about. */
internal typealias UserDevice = TestDevice<out UserLibrary>

/** The crash tests, over whatever library a device is given. */
abstract class CrashHistories internal constructor(
    private val makeDevice: EngineTestScope.(String, SyncTransport, TestVault) -> UserDevice,
) {

    /** The backend of one device. Every call is a point to die at, and what comes back is another. */
    private class Connection(private val world: World) : SyncTransport by InMemoryTransport() {
        lateinit var disk: TestDisk
        private val account get() = SyncAccountIdentity(byteArrayOf(world.account.toByte()))
        private val dataset get() = SyncDatasetIdentity(byteArrayOf(world.dataset.toByte()))

        override suspend fun preflightScope(): SyncScopePreflight = disk.step("preflight") { SyncScopePreflight(account, dataset) }

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            disk.step("submit") {}
            if (world.submitsLeft-- <= 0) throw SyncTransportFailure.Unreachable("offline")
            for (record in records) world.onSubmitted(record)
            val reply = world.backend.submit(records, at)
            if (world.losesReply) throw SyncTransportFailure.Unreachable("no reply")
            return disk.step("submitted") { reply.copy(accountIdentity = account, datasetIdentity = dataset) }
        }

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            if (world.isDamaged) throw SyncTransportFailure.CheckpointUnreadable("damaged")
            val page = disk.step("fetch") {}.let { world.backend.fetchChanges(since) }
            return disk.step("fetched") { page.copy(accountIdentity = account, datasetIdentity = dataset) }
        }

        private fun reset() = disk.step("reset") { world.isDamaged = false }

        override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = reset()
        override suspend fun resetAfterCheckpointReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = reset()
        override suspend fun resetAfterRemoteDataResetReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset()

        override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = reset()
        override suspend fun acknowledgeFetched(through: SyncCursor?) = disk.step("acknowledge") {}
    }

    private class World(scope: EngineTestScope, private val makeDevice: EngineTestScope.(String, SyncTransport, TestVault) -> UserDevice) {
        var backend = InMemoryTransport()
        var account = 1
        var dataset = 1
        var isDamaged = false
        var submitsLeft = Int.MAX_VALUE
        var losesReply = false
        var onSubmitted: (WireRecord) -> Unit = {}
        val device = scope.connected("aaaaaaa1", TestVault.SHARED)
        val peer = scope.connected("bbbbbbb2", TestVault.SHARED)

        private fun EngineTestScope.connected(name: String, vault: TestVault): UserDevice {
            val connection = Connection(this@World)
            return makeDevice(name, connection, vault).also { connection.disk = it.disk }
        }

        /** Rounds, and whatever the stops ask for, until there is nothing left to do. */
        suspend fun finish(engine: SyncEngine, device: UserDevice) {
            repeat(25) {
                engine.recoveryAction?.let { engine.performRecovery(it) }
                val before = device.events.reports.size
                val state = engine.sync(bypassingBackoff = true)
                val report = device.events.reports.drop(before).lastOrNull()
                if (state is SyncEngineState.Idle && report?.uploaded == 0 && report.merged == 0 && device.journal.isEmpty) return
            }
            error("${device.name} never settles: ${engine.state.value} ${device.journal}")
        }

        suspend fun settleBoth() = repeat(3) {
            finish(device.relaunched(followUpRounds = 2), device)
            finish(peer.relaunched(followUpRounds = 2), peer)
        }
    }

    /**
     * @param prepare what has happened before; everything up to here is synced or not as it says.
     * @param expected the bodies everybody must have in the end.
     */
    private fun atEveryStep(expected: Set<String>, atLeast: Int, prepare: suspend EngineTestScope.(World) -> Unit) = engineTest {
        var step = 0
        var isDone = false
        while (!isDone) {
            step += 1
            for (after in listOf(false, true)) {
                val world = World(this, makeDevice)
                prepare(world)
                val device = world.device
                device.disk.log.clear()
                val engine = device.relaunched(followUpRounds = 2)
                device.disk.dieAt(step, after)
                try {
                    world.finish(engine, device)
                    isDone = true
                } catch (_: ProcessDeath) {
                }
                val point = "step $step ${if (after) "after" else "before"} ${device.disk.log.takeLast(3)}"
                try {
                    device.disk.revive()
                    world.settleBoth()
                    val held = world.backend.held(device.sealer).filterValues { !it.deleted }
                    assertEquals(expected, held.values.filter { !it.secure }.mapNotNull(::contentOf).toSet() + bodies(device, held.filterValues { it.secure }.keys))
                    assertEquals(expected.size, held.size)
                    for (each in listOf(device, world.peer)) {
                        assertEquals(expected, each.library.bodies().values.toSet(), each.name)
                        assertEquals(held.keys, each.library.liveIds, each.name)
                        assertTrue(each.events.unexpected.isEmpty())
                    }
                    assertTrue(held.values.none(ConflictCopies::hasUnresolvedContentConflict))
                } catch (failure: Throwable) {
                    throw AssertionError("$point: $failure", failure)
                }
            }
        }
        assertTrue(step > atLeast, "only $step steps")
    }

    private fun bodies(device: UserDevice, ids: Set<UUID>) = ids.map(device.library::body).toSet()

    private fun id(index: Int) = MergeFixtures.id(index)

    private suspend fun World.shared(vararg records: Pair<Int, String>, secure: Boolean = false) {
        for ((index, body) in records) device.library.add(id(index), body, name = "Record $index", secure = secure)
        settleBoth()
    }

    // Ordinary rounds

    @Test fun theFirstRound() = atEveryStep(setOf("one", "two", "three"), atLeast = 10) { world ->
        world.device.library.add(id(1), "one")
        world.device.library.add(id(2), "two", secure = true)
        world.peer.library.add(id(3), "three")
        world.finish(world.peer.engine(), world.peer)
    }

    @Test fun editsAndDeletionsOnBothSides() = atEveryStep(setOf("one, edited", "two, edited there", "new"), atLeast = 14) { world ->
        world.shared(1 to "one", 2 to "two", 3 to "deleted here", 4 to "deleted there")
        world.device.library.edit(id(1), body = "one, edited")
        world.device.library.delete(id(3))
        world.device.library.add(id(5), "new")
        world.peer.library.edit(id(2), body = "two, edited there")
        world.peer.library.delete(id(4))
        world.finish(world.peer.engine(), world.peer)
    }

    /** Merge, copy, source: the whole chain, with a new edit of the source on top. */
    @Test fun aConflict() = atEveryStep(setOf("here", "there"), atLeast = 25) { world ->
        world.shared(1 to "ancestor")
        world.device.library.edit(id(1), body = "here")
        world.peer.library.edit(id(1), body = "there")
        world.finish(world.peer.engine(), world.peer)
    }

    /** As [aConflict], and the losing body also has to be sealed, filed and taken out of its record. */
    @Test fun aSealedConflict() = atEveryStep(setOf("here", "there"), atLeast = 35) { world ->
        world.shared(1 to "ancestor", secure = true)
        world.device.library.edit(id(1), body = "here")
        world.peer.library.edit(id(1), body = "there")
        world.finish(world.peer.engine(), world.peer)
    }

    /** One device made the record secure while the other changed it. */
    @Test fun aConflictAcrossTheVault() = atEveryStep(setOf("ancestor", "there"), atLeast = 25) { world ->
        world.shared(1 to "ancestor")
        world.device.library.promote(id(1))
        world.peer.library.edit(id(1), body = "there")
        world.finish(world.peer.engine(), world.peer)
    }

    // Reviewed rounds

    @Test fun aReviewedMassDeletion() = atEveryStep(setOf("body 8", "body 9"), atLeast = 12) { world ->
        world.shared(*(1..9).map { it to "body $it" }.toTypedArray())
        // Gone from the file, and not by the user's hand: such a deletion has no mark.
        world.peer.library.replaceSnippets(world.peer.library.ordinary.filter { it.id in setOf(id(8), id(9)) })
        world.finish(world.peer.relaunched(), world.peer)
        assertHalted(world.device.relaunched().sync(), HaltReason.MASS_DELETION)
    }

    @Test fun anotherAccount() = atEveryStep(setOf("edited", "secret", "new"), atLeast = 18) { world ->
        world.shared(1 to "one", 2 to "deleted")
        world.shared(3 to "secret", secure = true)
        world.account += 1
        world.backend = InMemoryTransport()
        world.device.library.edit(id(1), body = "edited")
        world.device.library.delete(id(2))
        world.device.library.add(id(4), "new")
        // Nobody can tell in the new account what was deleted or replaced in the old one, so
        // the other device does not bring its own version of the library.
        for (index in 1..2) world.peer.library.delete(id(index))
    }

    @Test fun aRestoredRemoteLibrary() = atEveryStep(setOf("edited", "two", "new"), atLeast = 18) { world ->
        world.shared(1 to "one", 2 to "two")
        world.dataset += 1
        world.backend = InMemoryTransport()
        world.device.library.edit(id(1), body = "edited")
        world.device.library.add(id(4), "new")
        // The other device restores first, with what it has.
        world.finish(world.peer.engine(), world.peer)
    }

    /** Unsent changes survive, nothing deleted returns, and no record gets a needless conflict copy. */
    @Test fun aRepairedCheckpoint() = atEveryStep(setOf("edited", "edited there", "new"), atLeast = 18) { world ->
        world.shared(1 to "one", 2 to "two", 3 to "deleted here")
        world.peer.library.edit(id(2), body = "edited there")
        world.finish(world.peer.engine(), world.peer)
        world.isDamaged = true
        world.device.library.edit(id(1), body = "edited")
        world.device.library.delete(id(3))
        world.device.library.add(id(4), "new")
    }

    /** The other device has written over the deletion, and this one does not know that it arrived. */
    @Test fun anUndoneDeletionAndARepairedCheckpoint() = atEveryStep(setOf("mine", "theirs", "two"), atLeast = 25) { world ->
        world.shared(1 to "mine", 2 to "two")
        val deleted = world.device.library.delete(id(1))!!
        world.losesReply = true
        world.device.engine().apply { noteUserDeletions(setOf(id(1))) }.sync()
        world.losesReply = false
        assertTrue(world.device.library.restore(deleted))
        world.peer.library.edit(id(1), body = "theirs")
        world.finish(world.peer.engine(), world.peer)
        world.isDamaged = true
    }

    /**
     * `snippets.json` was damaged, and a copy without two of its records was put back. What
     * was confirmed before is no ancestor then, so the record with the unsent edit comes back
     * twice: as it was edited, and as the backend has it. Swift does the same.
     */
    @Test fun aRecoveredLibrary() = atEveryStep(setOf("one", "two", "three", "unsent edit", "secret"), atLeast = 20) { world ->
        world.shared(1 to "one", 2 to "two", 3 to "three")
        world.shared(4 to "secret", secure = true)
        world.device.library.edit(id(3), body = "unsent edit")
        world.backend.configure { unreachable = true }
        world.device.engine().sync()
        world.backend.configure { unreachable = false }
        world.device.library.replaceSnippets(world.device.library.ordinary.filter { it.id == id(1) })
        world.device.marker.write()
        world.device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
    }

    @Test fun anotherTransportKey() = atEveryStep(setOf("edited", "two", "edited there"), atLeast = 12) { world ->
        world.shared(1 to "one", 2 to "two", 3 to "three", 4 to "deleted there")
        world.device.library.edit(id(1), body = "edited")
        val device = world.device
        val confirmed = device.base
        val current = device.library.snapshot(device.journal.projectionKnowledge(confirmed)).envelopes
        device.journal = device.journal.reconcileDependencies(current, confirmed).reconcile(current, confirmed, device.name, device.clock())
            .prepareForTransportRekey(current, confirmed)
        device.base = confirmed.stagingTransportRekey()
        world.peer.library.edit(id(3), body = "edited there")
        world.peer.library.delete(id(4))
        world.finish(world.peer.engine(), world.peer)
    }

    /** As above, but it is the engine that finds the new key and stages everything itself. */
    @Test fun aKeyTheEngineHasToAdopt() = atEveryStep(setOf("edited", "two", "secret, edited", "edited there"), atLeast = 18) { world ->
        world.shared(1 to "one", 2 to "two", 3 to "three", 4 to "deleted", 5 to "deleted there")
        world.shared(6 to "secret", secure = true)
        world.device.library.edit(id(1), body = "edited")
        world.device.library.edit(id(6), body = "secret, edited")
        world.device.library.delete(id(4))
        world.peer.library.edit(id(3), body = "edited there")
        world.peer.library.delete(id(5))
        val next = SyncKeyMaterial.sealer(ByteArray(64) { 7 })
        for (each in listOf(world.device, world.peer)) each.changeKey(next)
    }

    /** One conflict copy with a losing version of its own inside, which is not online when [reset] comes. */
    private fun aConflictInsideACopy(atLeast: Int, reset: suspend World.() -> Unit) =
        atEveryStep(setOf("third", "typed here", "typed there"), atLeast) { world ->
            world.shared(1 to "first", secure = true)
            suspend fun conflict(id: UUID, there: String, here: String) {
                world.peer.library.edit(id, body = there)
                world.finish(world.peer.engine(), world.peer)
                world.device.library.edit(id, body = here)
            }
            conflict(id(1), "second", "third")
            world.settleBoth()
            val copy = world.device.library.liveIds.single { it != id(1) }
            val source = if (world.device.library.body(copy) == "third") copy else id(1)
            conflict(if (source == copy) id(1) else copy, "typed there", "typed here")
            world.submitsLeft = 1
            world.device.engine().sync()
            assertEquals(3, world.device.library.liveIds.size)
            world.submitsLeft = Int.MAX_VALUE
            world.onSubmitted = { assertSwiftTakes(WireCodec.open(it, world.device.sealer)) }
            world.backend = InMemoryTransport()
            world.reset()
        }

    @Test fun aConflictInsideACopyAndAReplacedRemoteLibrary() = aConflictInsideACopy(atLeast = 40) { dataset += 1 }

    @Test fun aConflictInsideACopyAndAnotherProvider() = aConflictInsideACopy(atLeast = 40) {
        for (each in listOf(device, peer)) {
            each.disk.remove(each.provider.baseFile)
            each.disk.remove(each.provider.journalFile)
        }
    }

    @Test fun nothingIsLeftToDoAtTheEnd() = engineTest {
        val world = World(this, makeDevice)
        world.shared(1 to "one")
        assertEquals(SyncJournal.EMPTY, world.device.journal)
        val log = world.device.disk.log
        log.clear()
        assertIdle(world.device.engine().sync())
        assertEquals(
            listOf("force:base.json", "force:journal.json", "preflight", "fetch", "fetched", "acknowledge"), log,
            "a launch makes sure of what it read, and an idle round writes nothing",
        )
    }
}
