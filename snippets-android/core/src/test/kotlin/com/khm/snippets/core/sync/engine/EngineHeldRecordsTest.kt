package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Records that cannot leave this device: too large to send, or with a losing version that no
 * key here opens. They concern one snippet. Nothing of it may be lost, and nothing else may wait.
 */
class EngineHeldRecordsTest : HeldRecordHistories(MakeUserDevice.OVER_FILES)

/** The same over whatever library a device is given. */
abstract class HeldRecordHistories internal constructor(private val makeDevice: MakeUserDevice) {

    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val id = SecureConflict.SOURCE_ID
    private val otherId = UUID.fromString("20000000-0000-4000-8000-000000000007")

    /** A backend whose account and checkpoint can change. */
    private class Backend(var memory: InMemoryTransport = InMemoryTransport()) : SyncTransport by InMemoryTransport() {
        var account: Byte = 1
        var isDamaged = false
        val submitted = ArrayList<WireRecord>()
        var beforeFetch: suspend () -> Unit = {}

        /** Refuses what is larger, as a backend with a limit of its own. */
        var refusesOver = Int.MAX_VALUE
        private val identity get() = SyncAccountIdentity(ByteArray(32) { account })

        override suspend fun preflightScope() = SyncScopePreflight(identity, null)
        override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = Unit
        override suspend fun resetAfterCheckpointReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) {
            isDamaged = false
        }

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            if (isDamaged) throw SyncTransportFailure.CheckpointUnreadable("damaged")
            beforeFetch()
            return memory.fetchChanges(since).copy(accountIdentity = identity)
        }

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            submitted += records
            val (large, fitting) = records.partition { it.blob.size > refusesOver }
            val reply = memory.submit(fitting, at)
            val refused = large.map { SyncSubmitResult(it.id, SyncSubmitOutcome.Rejected(SyncRejection.Permanent("record_too_large"))) }
            return reply.copy(results = reply.results + refused, accountIdentity = identity)
        }
    }

    private inner class World(
        private val scope: EngineTestScope,
        vaultOfA: TestVault? = null,
        vaultOfB: TestVault? = null,
        val backend: Backend = Backend(),
    ) {
        private var time = 1_790_000_000_670L
        val deviceA = device(a, vaultOfA)
        val deviceB = device(b, vaultOfB)

        private fun device(name: String, vault: TestVault?): UserDevice =
            makeDevice.run { scope.make(name, backend, vault) { AppleTime.fromUnixMillis(time) } }

        fun later() {
            time += 60_000
        }

        fun held(): Map<UUID, SyncEnvelope> = with(scope) { backend.memory.held() }
        fun liveBodies(): Set<String?> = held().values.filter { !it.deleted }.map(::contentOf).toSet()
    }

    private fun large(letter: String) = letter.repeat(700_000)

    /** Fits, with the envelope around it, and its conflict copy does not. */
    private fun almostTooLarge(letter: String, name: String): String {
        val around = envelope(id, name, "").canonicalBytes().size
        return letter.repeat(ConflictCopies.MAXIMUM_WIRE_CANONICAL_BYTES - around - 60)
    }

    private suspend fun SyncEngine.settled(): SyncEngineState {
        var state = sync(bypassingBackoff = true)
        repeat(2) { state = sync(bypassingBackoff = true) }
        return state
    }

    // One text that is too large

    @Test fun aRecordTooLargeToSendIsNamedAndEverythingElseSyncs() = engineTest {
        val world = World(this)
        val engine = world.deviceA.engine(followUpRounds = 2)
        world.deviceA.library.add(id, large("x"), name = "Large")
        world.deviceA.library.add(otherId, "small", name = "Small")
        assertIdle(engine.settled())
        assertEquals(mapOf(id to SyncHoldReason.RECORD_TOO_LARGE), engine.heldRecords.value)
        assertEquals("record_too_large", engine.heldRecords.value.getValue(id).code)
        assertEquals(1, world.deviceA.events.reports.last().held)
        assertEquals(setOf(otherId), world.held().keys)
        assertTrue(world.backend.submitted.none { it.id == id })
        assertNull(world.deviceA.base.envelope(id), "it was never confirmed")

        // Still so after a restart, and gone once the user has made it smaller.
        val next = world.deviceA.relaunched(followUpRounds = 2)
        assertIdle(next.settled())
        assertEquals(setOf(id), next.heldRecords.value.keys)
        assertEquals(large("x"), world.deviceA.library.body(id))
        world.later()
        world.deviceA.library.edit(id, body = "short")
        assertIdle(next.settled())
        assertEquals(emptyMap(), next.heldRecords.value)
        assertEquals(0, world.deviceA.events.reports.last().held)
        assertEquals("short", contentOf(world.held()[id]))
    }

    /** What the others have of it is the last version that could be sent, and they may go on editing it. */
    @Test fun aRecordThatGrewTooLargeStaysAsItWasForTheOthers() = engineTest {
        val world = World(this)
        val engineA = world.deviceA.engine(followUpRounds = 2)
        val engineB = world.deviceB.engine(followUpRounds = 2)
        world.deviceA.library.add(id, "first", name = "Grows")
        assertIdle(engineA.settled())
        assertIdle(engineB.settled())
        world.later()
        world.deviceB.library.edit(id, body = "of B")
        world.later()
        world.deviceA.library.edit(id, body = large("x"))
        assertIdle(engineA.settled())
        assertEquals("first", contentOf(world.held()[id]))

        // There is no use in splitting off the version of B while the later one here cannot go out.
        assertIdle(engineB.settled())
        assertIdle(engineA.settled())
        assertEquals(mapOf(id to SyncHoldReason.RECORD_TOO_LARGE), engineA.heldRecords.value)
        assertEquals(mapOf(id to large("x")), world.deviceA.library.bodies())
        assertEquals("of B", contentOf(world.held()[id]))

        world.later()
        world.deviceA.library.edit(id, body = "of A")
        repeat(2) {
            assertIdle(engineA.settled())
            assertIdle(engineB.settled())
        }
        assertEquals(setOf("of A", "of B"), world.deviceA.library.bodies().values.toSet())
        assertEquals(world.deviceA.library.bodies(), world.deviceB.library.bodies())
        assertEquals(emptyMap(), engineA.heldRecords.value)
    }

    @Test fun aHeldRecordThatIsDeletedIsDeletedEverywhere() = engineTest {
        val world = World(this)
        val engineA = world.deviceA.engine(followUpRounds = 2)
        val engineB = world.deviceB.engine(followUpRounds = 2)
        world.deviceA.library.add(id, "first", name = "Grows")
        assertIdle(engineA.settled())
        assertIdle(engineB.settled())
        world.later()
        world.deviceA.library.edit(id, body = large("x"))
        assertIdle(engineA.settled())
        world.later()
        world.deviceA.library.delete(id)
        engineA.noteUserDeletions(setOf(id))
        assertIdle(engineA.settled())
        assertIdle(engineB.settled())
        assertTrue(world.held().getValue(id).deleted)
        assertEquals(emptySet(), world.deviceB.library.liveIds)
        assertEquals(emptyMap(), engineA.heldRecords.value)
    }

    /** Neither a reset nor another provider may take the held version for sent, or its absence for a deletion. */
    private suspend fun EngineTestScope.survives(reset: suspend World.(SyncEngine) -> SyncEngine) {
        val world = World(this)
        val first = world.deviceA.engine(followUpRounds = 2)
        world.deviceA.library.add(id, "first", name = "Grows")
        world.deviceA.library.add(otherId, "small", name = "Small")
        assertIdle(first.settled())
        world.later()
        world.deviceA.library.edit(id, body = large("x"))
        assertIdle(first.settled())

        val engine = world.reset(first)
        assertIdle(engine.settled())
        assertEquals(mapOf(id to large("x"), otherId to "small"), world.deviceA.library.bodies())
        assertEquals(setOf(id), engine.heldRecords.value.keys)
        assertTrue(world.held().values.none { it.deleted })
        assertEquals("small", contentOf(world.held()[otherId]))

        world.later()
        world.deviceA.library.edit(id, body = "short")
        assertIdle(engine.settled())
        assertEquals("short", world.deviceA.library.body(id))
        assertTrue("short" in world.liveBodies())
    }

    @Test fun aHeldRecordSurvivesACheckpointRepair() = engineTest {
        survives { engine ->
            backend.isDamaged = true
            assertHalted(engine.sync(bypassingBackoff = true), HaltReason.CHECKPOINT_UNREADABLE)
            engine.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
            engine
        }
    }

    @Test fun aHeldRecordSurvivesAnotherAccount() = engineTest {
        survives { engine ->
            backend.account = 2
            backend.memory = InMemoryTransport()
            assertHalted(engine.sync(bypassingBackoff = true), HaltReason.ACCOUNT_CHANGED)
            engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
            engine
        }
    }

    @Test fun aHeldRecordSurvivesASwitchOfTheProvider() = engineTest {
        survives {
            backend.memory = InMemoryTransport()
            deviceA.disk.remove(deviceA.provider.baseFile)
            deviceA.disk.remove(deviceA.provider.journalFile)
            deviceA.relaunched(followUpRounds = 2)
        }
    }

    /** A plain-text library can hold a file somebody has made too large by hand. */
    @Test fun aRemoteRecordThatIsTooLargeWaits() = engineTest {
        val world = World(this)
        world.backend.memory.seed(listOf(seal(envelope(id, "Large", large("y"), 2_000, b)), seal(envelope(otherId, "Small", "small", 2_000, b))))
        val engine = world.deviceA.engine(followUpRounds = 2)
        assertIdle(engine.settled())
        assertEquals(mapOf(id to SyncHoldReason.RECORD_TOO_LARGE), engine.heldRecords.value)
        assertEquals(setOf(otherId), world.deviceA.library.liveIds)
        world.backend.memory.seed(listOf(seal(envelope(id, "Large", "short", 3_000, b))))
        assertIdle(engine.settled())
        assertEquals("short", world.deviceA.library.body(id))
        assertEquals(emptyMap(), engine.heldRecords.value)
    }

    @Test fun aRecordTheBackendFindsTooLargeIsNamedToo() = engineTest {
        val world = World(this)
        world.backend.refusesOver = 100_000
        val engine = world.deviceA.engine()
        world.deviceA.library.add(id, "x".repeat(200_000), name = "Large")
        world.deviceA.library.add(otherId, "small", name = "Small")
        assertIs<SyncEngineState.NeedsAttention>(engine.sync(bypassingBackoff = true))
        assertEquals(mapOf(id to SyncHoldReason.RECORD_TOO_LARGE), engine.heldRecords.value)
        assertEquals(setOf(otherId), world.held().keys)
    }

    // A conflict of two texts that are almost too large

    private inner class LargeConflict(private val scope: EngineTestScope) {
        val world = World(scope)
        val textOfA = almostTooLarge("x", "Large")
        val textOfB = almostTooLarge("y", "Large")
        val copyId get() = world.deviceA.library.liveIds.single { it != id && it != otherId }

        /** A has edited it, and later B. The version of A becomes the copy. */
        suspend fun prepare(): SyncEngine {
            val engineA = world.deviceA.engine(followUpRounds = 2)
            val engineB = world.deviceB.engine(followUpRounds = 2)
            world.deviceA.library.add(id, "first", name = "Large")
            assertIdle(engineA.settled())
            assertIdle(engineB.settled())
            world.later()
            world.deviceA.library.edit(id, body = textOfA)
            world.later()
            world.deviceB.library.edit(id, body = textOfB)
            assertIdle(engineB.settled())
            world.deviceA.library.add(otherId, "small", name = "Small")
            return engineA
        }

        fun assertBothAreHere() =
            assertEquals(setOf(textOfA, textOfB, "small"), world.deviceA.library.bodies().values.toSet())

        suspend fun assertSame(engineA: SyncEngine, expected: Set<String>) {
            repeat(2) {
                assertIdle(engineA.settled())
                assertIdle(world.deviceB.relaunched(followUpRounds = 2).settled())
            }
            assertEquals(expected, world.deviceA.library.bodies().values.toSet())
            assertEquals(world.deviceA.library.bodies(), world.deviceB.library.bodies())
            assertEquals(emptyMap(), engineA.heldRecords.value)
            assertTrue(world.deviceA.journal.isEmpty)
        }
    }

    @Test fun bothTextsOfALargeConflictStayHereAndTheCopyIsNamed() = engineTest {
        val conflict = LargeConflict(this)
        val engine = conflict.prepare()
        assertIdle(engine.settled())
        conflict.assertBothAreHere()
        assertEquals(SyncHoldReason.RECORD_TOO_LARGE, engine.heldRecords.value[conflict.copyId])
        assertEquals(setOf(conflict.textOfB, "small"), conflict.world.liveBodies())
        assertTrue(conflict.world.backend.submitted.none { it.id == conflict.copyId })

        conflict.world.later()
        conflict.world.deviceA.library.edit(conflict.copyId, body = "shortened")
        conflict.assertSame(engine, setOf("shortened", conflict.textOfB, "small"))
    }

    @Test fun deletingTheHeldCopySettlesALargeConflict() = engineTest {
        val conflict = LargeConflict(this)
        val engine = conflict.prepare()
        assertIdle(engine.settled())
        val copyId = conflict.copyId
        conflict.world.later()
        conflict.world.deviceA.library.delete(copyId)
        engine.noteUserDeletions(setOf(copyId))
        conflict.assertSame(engine, setOf(conflict.textOfB, "small"))
    }

    /** An edit of the source waits behind the copy, as always, and says so. */
    @Test fun anEditOfTheSourceWaitsForTheHeldCopy() = engineTest {
        val conflict = LargeConflict(this)
        val engine = conflict.prepare()
        assertIdle(engine.settled())
        conflict.world.later()
        conflict.world.deviceA.library.edit(id, body = "edited since")
        assertIdle(engine.settled())
        val copyId = conflict.copyId
        assertEquals(setOf(copyId), engine.heldRecords.value.filterValues { it == SyncHoldReason.RECORD_TOO_LARGE }.keys)
        if (contentOf(conflict.world.held()[id]) != "edited since") {
            assertEquals(SyncHoldReason.CONFLICT_TOO_LARGE, engine.heldRecords.value[id])
        }
        conflict.world.later()
        conflict.world.deviceA.library.edit(copyId, body = "shortened")
        conflict.assertSame(engine, setOf("shortened", "edited since", "small"))
    }

    @Test fun aLargeConflictSurvivesACrashAnywhere() = engineTest(seconds = 300) {
        // Dying after a step leaves the same files as dying before the next one.
        for (step in 1..100) {
            val conflict = LargeConflict(this)
            val engine = conflict.prepare()
            val device = conflict.world.deviceA
            device.disk.dieAt(step, after = true)
            try {
                engine.sync(bypassingBackoff = true)
            } catch (_: ProcessDeath) {
            }
            if (!device.disk.hasDied) {
                assertTrue(step > 5, "nothing durable happened")
                return@engineTest
            }
            val next = device.relaunched(followUpRounds = 2)
            assertIdle(next.settled())
            conflict.assertBothAreHere()
            assertEquals(SyncHoldReason.RECORD_TOO_LARGE, next.heldRecords.value[conflict.copyId], "step $step")
            // The rest takes long, and depends on where it died much less.
            if (step % 4 != 0) continue
            conflict.world.later()
            device.library.edit(conflict.copyId, body = "shortened")
            conflict.assertSame(next, setOf("shortened", conflict.textOfB, "small"))
        }
        error("the rounds never end")
    }

    // Copies that never come back

    /**
     * This device has no vault. It dies before it files a conflict copy, publishes the copy after
     * the restart, and before it fetches it again another device has moved it into its vault.
     */
    @Test fun aCopyThatWentIntoAVaultBeforeItArrivedDoesNotHoldItsSourceBack() = engineTest {
        val world = World(this, vaultOfB = TestVault.SHARED)
        val device = world.deviceA
        val engineB = world.deviceB.engine(followUpRounds = 2)
        device.library.add(id, "first", name = "Name")
        assertIdle(device.engine(followUpRounds = 2).settled())
        assertIdle(engineB.settled())
        world.later()
        world.deviceB.library.edit(id, body = "of B")
        assertIdle(engineB.settled())
        world.later()
        device.library.edit(id, body = "of A")
        device.disk.beforeStep = { if (it in makeDevice.libraryWrites) device.disk.dieAt(1, after = false) }
        try {
            device.relaunched().sync()
            error("nothing was applied")
        } catch (_: ProcessDeath) {
        }
        device.disk.beforeStep = {}

        val engine = device.relaunched()
        world.backend.beforeFetch = {
            world.backend.beforeFetch = {}
            assertIdle(engineB.settled())
            val copyId = world.deviceB.library.bodies().entries.single { it.value == "of B" && it.key != id }.key
            world.later()
            world.deviceB.library.promote(copyId)
            assertIdle(engineB.settled())
        }
        repeat(4) { assertIs<SyncEngineState.WaitingForVault>(engine.sync(bypassingBackoff = true)) }
        assertEquals(setOf("of A", "of B"), device.library.bodies().values.toSet())
        assertEquals("of A", contentOf(world.held()[id]))
        assertTrue(device.journal.isEmpty)
        val sent = world.backend.submitted.size
        repeat(3) { assertIs<SyncEngineState.WaitingForVault>(engine.sync(bypassingBackoff = true)) }
        assertEquals(sent, world.backend.submitted.size, "the source is published again and again")
    }

    /**
     * Another device moved the snippet into its vault, and this one has none. So the snippet
     * stays as it is here, and each edit that loses gets a copy. The first copy has an edge
     * that waits for the snippet. A second one has to join it: otherwise nothing remembers that
     * the user deleted that copy, and the same conflict makes it again in the next round.
     */
    @Test fun aSecondCopyOfASourceThatCannotBeFiledStaysDeleted() = engineTest {
        val world = World(this, vaultOfB = TestVault.SHARED)
        val device = world.deviceA
        val engine = device.engine()
        val engineB = world.deviceB.engine(followUpRounds = 2)
        device.library.add(id, "first", name = "Name")
        assertIdle(engine.settled())
        assertIdle(engineB.settled())
        world.later()
        device.library.edit(id, body = "of A")
        world.later()
        world.deviceB.library.promote(id)
        assertIdle(engineB.settled())
        assertIs<SyncEngineState.WaitingForVault>(engine.settled())
        assertEquals(listOf("of A", "of A"), device.library.bodies().values.toList())

        val earlier = device.library.liveIds
        world.later()
        device.library.edit(id, body = "of A again")
        world.later()
        world.deviceB.library.edit(id, body = "of B")
        assertIdle(engineB.settled())
        assertIs<SyncEngineState.WaitingForVault>(engine.sync(bypassingBackoff = true))
        val copyId = (device.library.liveIds - earlier).single()
        assertEquals("of A again", device.library.body(copyId))
        device.library.delete(copyId)
        engine.noteUserDeletions(setOf(copyId))
        repeat(2) {
            assertIs<SyncEngineState.WaitingForVault>(engine.settled())
            assertIdle(engineB.settled())
            assertEquals(earlier, device.library.liveIds, "the deleted copy is back")
        }

        // The deletion goes out after the snippet, which can be filed once it left the vault.
        world.later()
        world.deviceB.library.demote(id)
        repeat(3) {
            assertIdle(engineB.settled())
            assertIdle(engine.settled())
        }
        for (each in listOf(device, world.deviceB)) {
            assertEquals(earlier, each.library.liveIds)
            assertTrue(each.journal.isEmpty)
        }
        assertTrue(world.held().getValue(copyId).deleted)
    }

    /**
     * A demotion met an edit here, and the plain copy of it is still owed when a third device's
     * secure edit of the same snippet arrives. The new conflict is a sealed one and knows
     * nothing of the plain copy. A Swift device stops here for good.
     */
    @Test fun anOwedPlainCopyDoesNotStopANewSealedConflict() = engineTest {
        val world = World(this, vaultOfA = TestVault.SHARED, vaultOfB = TestVault.SHARED)
        val device = world.deviceA
        val engine = device.engine()
        val engineB = world.deviceB.engine(followUpRounds = 2)
        device.library.add(id, "one", name = "Name", secure = true)
        assertIdle(engine.settled())
        assertIdle(engineB.settled())
        world.later()
        world.deviceB.library.demote(id)
        assertIdle(engineB.settled())
        world.later()
        device.library.edit(id, body = "edit made here")
        assertIdle(engine.sync(bypassingBackoff = true))
        val copy = device.library.snapshot(device.journal.projectionKnowledge(device.base)).envelopes.values.single { it.id != id }
        assertFalse(copy.secure)
        assertNotNull(device.journal.dependency(id), "the copy is still owed")

        world.later()
        world.backend.memory.seed(listOf(seal(copy)))
        world.deviceB.library.promote(id)
        world.deviceB.library.edit(id, body = "edit of another device")
        assertIdle(engineB.settled())
        assertIdle(engine.sync(bypassingBackoff = true))
        assertIdle(engine.settled())
        assertIdle(engineB.settled())
        for (each in listOf(device, world.deviceB)) {
            assertEquals(setOf("one", "edit made here", "edit of another device"), each.library.liveIds.map { each.library.body(it) }.toSet())
            assertTrue(each.journal.isEmpty)
        }
    }

    /**
     * The source is in the vault of another device, and the copy in the one here. Until the
     * source comes back, every round brings the first version of the copy again.
     */
    @Test fun aCopyThatWaitsInTheVaultIsNotWrittenAgainEveryRound() = engineTest {
        val world = World(this, vaultOfA = TestVault.SHARED, vaultOfB = TestVault.RIVAL)
        val device = world.deviceA
        val engine = device.engine(followUpRounds = 2)
        val engineB = world.deviceB.engine(followUpRounds = 2)
        suspend fun checkAgain(times: Int) = repeat(times) {
            engine.recoveryAction?.let { engine.performRecovery(it) }
            assertHalted(engine.sync(bypassingBackoff = true), HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT)
        }
        device.library.add(id, "first", name = "Name")
        assertIdle(engine.settled())
        assertIdle(engineB.settled())
        world.later()
        device.library.edit(id, body = "of A")
        world.later()
        world.deviceB.library.promote(id)
        assertIdle(engineB.settled())
        checkAgain(2)
        world.later()
        val copyId = device.library.liveIds.single { it != id }
        device.library.promote(copyId)
        checkAgain(3)
        val files = device.library.files
        val journal = device.journal
        checkAgain(3)
        assertEquals(files, device.library.files)
        assertEquals(journal, device.journal)

        world.later()
        world.deviceB.library.demote(id)
        assertIdle(engineB.settled())
        engine.recoveryAction?.let { engine.performRecovery(it) }
        assertIdle(engine.settled())
        assertEquals("of A", device.library.body(copyId))
        assertTrue(device.library.isSecure(copyId))
        assertTrue(device.journal.isEmpty)
    }

    // Edges that earlier versions left behind

    private suspend fun EngineTestScope.recoversFromAStuckEdge(vault: TestVault?, foreign: SecureConflict) {
        val backend = InMemoryTransport()
        val device = makeDevice.run { make(a, backend, vault) { AppleTime.fromUnixMillis(1_790_000_000_000) } }
        device.library.add(id, "of A", name = "Name")
        device.library.add(otherId, "small", name = "Small")
        assertIdle(device.engine(followUpRounds = 2).sync())
        device.library.edit(id, body = "edited")
        device.journal = device.journal.stageConflictDependency(foreign.survivor, emptyList())
        assertNotNull(device.journal.dependency(id))

        val engine = device.relaunched(followUpRounds = 2)
        assertIdle(engine.settled())
        assertNull(device.journal.dependency(id))
        assertEquals("edited", contentOf(backend.held()[id]))
        assertEquals("edited", device.library.body(id))
        assertFalse(backend.held().values.any(ConflictCopies::hasUnresolvedContentConflict))
    }

    @Test fun aStuckEdgeOfAnotherVaultIsReleased() = engineTest {
        recoversFromAStuckEdge(TestVault.SHARED, SecureConflict(vault = TestVault.RIVAL))
    }

    @Test fun aStuckEdgeOnADeviceWithoutAVaultIsReleased() = engineTest { recoversFromAStuckEdge(null, SecureConflict()) }

    /** The other half: what this device can open once it is unlocked is kept, whatever happens to the source. */
    @Test fun anEdgeOfTheOwnLockedVaultIsKept() = engineTest {
        val conflict = SecureConflict()
        val backend = InMemoryTransport()
        val device = makeDevice.run { make(a, backend, TestVault.SHARED) { AppleTime.fromUnixMillis(1_790_000_000_000) } }
        assertIdle(device.engine().sync())
        device.library.isUnlocked = false
        device.journal = device.journal.stageConflictDependency(conflict.survivor, emptyList())
        val engine = device.relaunched(followUpRounds = 2)
        engine.settled()
        assertNotNull(device.journal.dependency(id))
        device.library.isUnlocked = true
        assertIdle(engine.settled())
        assertEquals("losing secret from device A", device.library.body(conflict.variant.copyId))
    }
}
