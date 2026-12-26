package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.GitTestServer
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.icloud.testing.FakeCloudKit.Fault
import com.khm.snippets.core.icloud.testing.ICloudFixture
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.PlainConflict
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [SyncEngineState.Idle] is what a screen calls "synced". It is said only when that is so. */
class EngineSyncedTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"
    private val follows = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

    private fun edit(id: UUID, content: String, ms: Long, device: String = a) = MergeFixtures.plainEnvelope(id, ms, device, content, name = "Name")
    private fun ValueLibrary.write(count: Int) = List(count) { UUID(0, it + 1L) }.also { ids ->
        put(*ids.map { edit(it, "text ${it.leastSignificantBits}", 1_000) }.toTypedArray())
    }

    private fun live(held: Map<UUID, SyncEnvelope>) = held.filterValues { !it.deleted }.mapValues { contentOf(it.value) }
    private val ValueLibrary.texts get() = envelopes.mapValues { contentOf(it.value) }

    // Whatever a transport answers

    /** Answers as it likes: takes, refuses, puts off, keeps quiet, or answers what nobody asked. */
    private inner class MoodyBackend(private val random: Random) {
        val memory = InMemoryTransport()
        val transport = HookedTransport(memory)
        var isMoody = true

        init {
            transport.beforeSubmit = { records, _ ->
                memory.configure { rejectRecords = mutableMapOf() }
                if (isMoody) {
                    if (random.nextInt(12) == 0) throw SyncTransportFailure.Unreachable("moody")
                    if (random.nextInt(12) == 0) throw SyncTransportFailure.Rejected(SyncRejection.RateLimited(pause()))
                    memory.configure { for (record in records) if (random.nextInt(3) == 0) rejectRecords[record.id] = rejection() }
                }
            }
            transport.afterSubmit = { if (isMoody) garbled(it) else it }
            transport.beforeFetch = { if (isMoody && random.nextInt(12) == 0) throw SyncTransportFailure.Unreachable("moody") }
        }

        private fun pause() = listOf(0.0, 1.0, 5.0, -3.0, Double.NaN, Double.POSITIVE_INFINITY).random(random)

        private fun rejection() = when (random.nextInt(8)) {
            0 -> SyncRejection.Conflict(null)
            1 -> SyncRejection.Permanent("refused")
            2 -> SyncRejection.Permanent("record_too_large")
            3 -> SyncRejection.AuthenticationRequired("expired")
            else -> SyncRejection.RateLimited(pause())
        }

        private fun garbled(submission: SyncSubmission): SyncSubmission = when (random.nextInt(6)) {
            0 -> throw SyncTransportFailure.Unreachable("the reply is lost")
            1 -> submission.copy(results = submission.results.filter { random.nextBoolean() })
            2 -> submission.copy(results = emptyList())
            3 -> submission.copy(
                results = submission.results.reversed() + SyncSubmitResult(UUID.randomUUID(), SyncSubmitOutcome.Accepted("r", SyncRecordVersion("r".toByteArray()))),
            )
            else -> submission
        }
    }

    @Test fun syncedIsSaidOnlyWhenEveryChangeIsConfirmedOrNamedAsHeld() {
        val seen = HashMap<String, Int>()
        for (seed in 1L..400L) engineTest {
            val random = Random(seed)
            val backend = MoodyBackend(random)
            val device = valueDevice(a, backend.transport)
            val engine = device.engine(followUpRounds = follows)
            var ms = 1_000L
            val ids = List(8) { UUID(seed, it + 1L) }

            fun assertAllIsThere() {
                val held = live(backend.memory.held())
                val named = engine.heldRecords.value.keys
                val here = device.library.texts
                assertEquals(here - named, held.filterKeys { it !in named || it !in here } - named, "seed $seed: said to be synced")
            }
            repeat(12) { step ->
                repeat(random.nextInt(4)) {
                    val id = ids.random(random)
                    ms += 1_000
                    if (random.nextInt(5) == 0 && id in device.library.envelopes) {
                        device.library.remove(id)
                        engine.noteUserDeletions(setOf(id))
                    } else {
                        device.library.put(edit(id, "$step here", ms))
                    }
                }
                if (random.nextInt(4) == 0) {
                    ms += 1_000
                    backend.memory.seed(listOf(seal(edit(ids.random(random), "$step elsewhere", ms, b))))
                }
                val state = engine.sync(bypassingBackoff = true)
                seen.merge(state::class.simpleName!!, 1, Int::plus)
                if (state is SyncEngineState.Idle) assertAllIsThere()
                if (state is SyncEngineState.Offline) {
                    assertTrue(state.retryAfter - device.clock.time in 1.0..86_400.0, "seed $seed: it is tried again after ${state.retryAfter - device.clock.time}")
                }
            }
            backend.isMoody = false
            repeat(3) { engine.sync(bypassingBackoff = true) }
            assertIdle(engine.state.value)
            assertAllIsThere()
            assertTrue(device.journal.isEmpty, "seed $seed")
        }
        for (state in listOf("Idle", "Offline", "NeedsAttention", "NeedsAuthentication")) assertTrue((seen[state] ?: 0) > 100, "$seen")
    }

    /** The shipping Swift app publishes such a record. Its losing version gets a snippet of its own here, which nobody else has yet. */
    @Test fun theCopyOfALosingVersionThatWasFetchedIsSentBeforeItIsSynced() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.survivor)))
        val engine = device.engine(followUpRounds = follows)
        assertIdle(engine.sync())
        assertTrue(conflict.variant.copyId in backend.held(), "the losing version is only here")
        assertFalse(engine.hasUnsentChanges())
    }

    /**
     * Another device has sent the copy of a losing version first, and deleted it and its source since. Both
     * deletions arrive here at once, where the user has just deleted the source as well.
     */
    @Test fun theDeletionsOfACopyAndItsSourceArriveTogether() = engineTest {
        val backend = InMemoryTransport()
        val conflict = SecureConflict()
        val (source, copy) = conflict.survivor.id to conflict.variant.copyId
        val device = fileDevice(a, backend, TestVault.SHARED)
        backend.seed(listOf(seal(conflict.survivor)))
        device.engine().sync()
        assertFalse(copy in backend.held(), "this device has not sent its copy yet")
        device.library.delete(source)
        backend.seed(listOf(source, copy).map { seal(tombstone(it, 1_900_000_000_000, b)) })
        val engine = device.relaunched(followUpRounds = follows)
        engine.noteUserDeletions(setOf(source))
        assertIdle(engine.sync())
        assertEquals(emptyMap(), live(backend.held()))
        assertTrue(device.library.liveIds.isEmpty() && device.journal.isEmpty)
    }

    /** The winner of a conflict has become too large to go out, and the user is told so. The deletion of the copy waits behind it. */
    @Test fun whatWaitsBehindATooLargeRecordIsNotLeftOver() = engineTest {
        val backend = InMemoryTransport()
        val conflict = PlainConflict()
        val (source, copy) = conflict.source.id to conflict.copy.id
        val device = valueDevice(a, backend)
        device.library.put(conflict.ancestor)
        val single = device.engine()
        assertIdle(single.sync())
        backend.seed(listOf(seal(conflict.winning)))
        device.library.put(conflict.losing)
        while (copy !in backend.held()) single.sync()
        assertTrue(device.journal.dependency(source)!!.copiesAccepted)

        device.library.put(edit(source, "x".repeat(700_000), 10_000))
        device.library.remove(copy)
        val engine = device.relaunched(followUpRounds = follows)
        engine.noteUserDeletions(setOf(copy))
        assertIdle(engine.sync())
        assertEquals(setOf(source), engine.heldRecords.value.keys)
        assertFalse(engine.hasUnsentChanges())
        assertFalse(backend.held().getValue(copy).deleted, "the deletion waits")

        device.library.put(edit(source, "short", 11_000))
        assertIdle(engine.sync())
        assertEquals(mapOf(source to "short"), live(backend.held()))
        assertTrue(device.journal.isEmpty)
    }

    /** The round after a repair gives up before it fetches: the library changed twice under what it had to put back. */
    @Test fun aRoundThatDidNotGetToItsEndIsNotSynced() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val id = device.library.write(1).single()
        backend.configure { unreachable = true }
        device.engine(followUpRounds = follows).sync()
        backend.configure { unreachable = false }
        assertTrue(device.journal.entry(id) != null, "the only copy of an edit")
        device.library.remove(id)
        device.base = SyncBase(journalEstablished = true, requiresNonDestructiveLibraryMerge = true)
        device.library.missNext = 2
        val engine = device.relaunched(followUpRounds = follows)
        assertIs<SyncEngineState.Offline>(engine.sync())
        assertIdle(engine.sync(bypassingBackoff = true))
        assertTrue(id in device.library.envelopes && id in live(backend.held()))
    }

    /** The user kept changing the library while something was applied to it, twice in a row. */
    @Test fun whatWasFetchedAndNotAppliedIsNotSynced() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val engine = device.engine(followUpRounds = follows)
        assertIdle(engine.sync())
        val theirs = UUID.randomUUID()
        backend.seed(listOf(seal(edit(theirs, "elsewhere", 2_000, b))))
        device.library.missNext = 2
        val state = engine.sync()
        assertTrue(state !is SyncEngineState.Idle || theirs in device.library.envelopes, "$state without the record")
    }

    // What a backend puts off

    @Test fun whatWasPutOffIsTriedAgainWhenTheBackendSaid() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val ids = device.library.write(4)
        backend.configure {
            rejectRecords[ids[1]] = SyncRejection.RateLimited(7.0)
            rejectRecords[ids[2]] = SyncRejection.RateLimited(40.0)
            rejectRecords[ids[3]] = SyncRejection.RateLimited(12.0)
        }
        val engine = device.engine(followUpRounds = follows)
        val start = device.clock.time
        assertEquals(SyncEngineState.Offline(start + 40), engine.sync(), "the longest of them")
        assertEquals(1, backend.submittedBatches.size, "it is not asked again at once")
        assertEquals(setOf(ids[0]), engine.confirmedBase.envelopes.keys, "what was taken stays taken")

        backend.configure { rejectRecords = mutableMapOf() }
        device.clock.time = start + 39
        engine.sync()
        assertEquals(1, backend.submittedBatches.size)
        device.clock.time = start + 40
        assertIdle(engine.sync())
        assertEquals(listOf(ids, ids.drop(1)), backend.submittedBatches.map { batch -> batch.map { it.id } })
    }

    @Test fun thePauseGrowsOnlyWhileNothingGoesThrough() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        device.library.write(40)
        val engine = device.engine(followUpRounds = follows)
        suspend fun pause() = assertIs<SyncEngineState.Offline>(engine.sync(bypassingBackoff = true)).retryAfter - device.clock.time

        backend.configure {
            acceptAtMostPerBatch = 1
            partialBatchRejection = SyncRejection.RateLimited(3.0)
        }
        assertEquals(List(6) { 3.0 }, List(6) { pause() }, "a part went through every time")
        backend.configure { acceptAtMostPerBatch = 0 }
        assertEquals(listOf(3.0, 3.0, 4.0, 8.0, 16.0), List(5) { pause() })
        backend.configure { acceptAtMostPerBatch = 1 }
        assertEquals(3.0, pause())
        backend.configure {
            acceptAtMostPerBatch = 1
            partialBatchRejection = SyncRejection.RateLimited(0.0)
        }
        assertEquals(1.0, pause(), "never without one")
    }

    /** The same words, for the whole call. */
    @Test fun aRefusedCallIsRepeatedWhenTheBackendSaid() = engineTest {
        val transport = HookedTransport(InMemoryTransport())
        transport.beforeFetch = { throw SyncTransportFailure.Rejected(SyncRejection.RateLimited(90.0)) }
        val device = valueDevice(a, transport)
        assertEquals(SyncEngineState.Offline(device.clock.time + 90), device.engine().sync())
    }

    /** Neither accepted nor refused: the journal knows better than the answer. */
    @Test fun aRecordTheBackendSaidNothingAboutIsNotSynced() = engineTest {
        val backend = InMemoryTransport()
        val transport = HookedTransport(backend)
        val device = valueDevice(a, transport)
        val ids = device.library.write(3)
        backend.configure { rejectRecords[ids[1]] = SyncRejection.RateLimited(1.0) }
        transport.afterSubmit = { it.copy(results = it.results.filter { result -> result.id != ids[1] }) }
        val engine = device.engine(followUpRounds = follows)
        assertIs<SyncEngineState.Offline>(engine.sync())
        assertTrue(backend.submittedBatches.size <= 2)
        backend.configure { rejectRecords = mutableMapOf() }
        transport.afterSubmit = { it }
        assertIdle(engine.sync(bypassingBackoff = true))
        assertEquals(ids.toSet(), live(backend.held()).keys)
    }

    // A deletion the user is reviewing

    private class Review(val device: TestDevice<ValueLibrary>, val backend: InMemoryTransport, val engine: SyncEngine)

    /** Thirty of forty records are gone from the backend, and the user has just agreed to that. */
    private suspend fun EngineTestScope.agreedDeletion(
        connection: (InMemoryTransport) -> SyncTransport = { it },
        before: (ValueLibrary, InMemoryTransport) -> Unit = { _, _ -> },
    ): Review {
        val backend = InMemoryTransport()
        val device = valueDevice(a, connection(backend))
        val ids = device.library.write(40)
        val engine = device.engine(followUpRounds = follows)
        assertIdle(engine.sync())
        backend.seed(ids.take(30).map { seal(tombstone(it, 9_000, b)) })
        before(device.library, backend)
        assertHalted(engine.sync(), HaltReason.MASS_DELETION)
        engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        return Review(device, backend, engine)
    }

    /** The library kept changing under it, so nothing was deleted yet. */
    @Test fun aReviewThatCouldNotBeCarriedOutIsNotOver() = engineTest {
        val h = agreedDeletion()
        h.device.library.missNext = 2
        assertHalted(h.engine.sync(), HaltReason.MASS_DELETION)
        assertEquals(40, h.device.library.envelopes.size)
        assertEquals(HaltReason.MASS_DELETION, h.device.halt?.reason)

        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIdle(h.engine.sync())
        assertEquals(10, h.device.library.envelopes.size)
        assertNull(h.device.halt)
    }

    /** The deletion is done and saved. That something else has to wait is no reason to ask about it again. */
    @Test fun aReviewIsOverAlthoughSomethingOfThisDeviceWasPutOff() = engineTest {
        val mine = UUID.randomUUID()
        val h = agreedDeletion { library, backend ->
            library.put(edit(mine, "written meanwhile", 10_000))
            backend.configure { rejectRecords[mine] = SyncRejection.RateLimited(20.0) }
        }
        assertEquals(SyncEngineState.Offline(h.device.clock.time + 20), h.engine.sync())
        assertEquals(11, h.device.library.envelopes.size)
        assertNull(h.device.halt)
        h.backend.configure { rejectRecords = mutableMapOf() }
        h.device.clock.time += 20
        assertIdle(h.engine.sync())
        assertTrue(mine in live(h.backend.held()))
    }

    /** A record the backend refuses for good is the same: the deletion is done, and agreeing again changes nothing. */
    @Test fun aReviewIsOverAlthoughSomethingOfThisDeviceWasRefused() {
        for (detail in listOf("record_too_large", "refused")) engineTest {
            val mine = UUID.randomUUID()
            val h = agreedDeletion { library, backend ->
                library.put(edit(mine, "written meanwhile", 10_000))
                backend.configure { rejectRecords[mine] = SyncRejection.Permanent(detail) }
            }
            var agreed = 1
            while (h.engine.sync() is SyncEngineState.Halted && agreed < 5) {
                assertEquals(11, h.device.library.envelopes.size, "the deletion is done")
                h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
                agreed += 1
            }
            assertEquals(1, agreed, "$detail: ${h.engine.state.value}")
            assertNull(h.device.halt)
        }
    }

    /** Whatever fails once the deletion is done and saved: the user is not asked about it again. */
    @Test fun aReviewIsOverWhateverFailsAfterTheDeletion() {
        val mine = UUID(0, 40)
        fun unreachable(): Nothing = throw SyncTransportFailure.Unreachable("gone")
        fun signedOut(): Nothing = throw SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("expired"))
        val failures = mapOf<String, Pair<String, HookedTransport.() -> Unit>>(
            "the backend does not explain a conflict" to ("Offline" to {
                (inner as InMemoryTransport).configure { rejectRecords[mine] = SyncRejection.Conflict(null) }
            }),
            "the fetch cannot be acknowledged" to ("Offline" to { beforeAcknowledge = { unreachable() } }),
            "signed out before the acknowledgement" to ("NeedsAuthentication" to { beforeAcknowledge = { signedOut() } }),
            "the round after it does not reach the backend" to ("Offline" to {
                beforeAcknowledge = { beforeFetch = { unreachable() } }
            }),
            "signed out in the round after it" to ("NeedsAuthentication" to { beforeAcknowledge = { beforeFetch = { signedOut() } } }),
        )
        for ((name, failure) in failures) engineTest {
            lateinit var transport: HookedTransport
            val h = agreedDeletion({ HookedTransport(it).also { hooked -> transport = hooked } })
            h.device.library.put(edit(mine, "written meanwhile", 10_000))
            // An edit made while the deletion is applied needs the round after it.
            h.device.library.afterApply = {
                h.device.library.afterApply = {}
                h.device.library.put(edit(mine, "written since", 11_000))
            }
            val (state, prepare) = failure
            transport.prepare()
            assertEquals(state, h.engine.sync()::class.simpleName, name)
            assertEquals(10, h.device.library.envelopes.size, name)
            assertNull(h.device.halt, name)

            h.backend.configure { rejectRecords = mutableMapOf() }
            transport.beforeAcknowledge = {}
            transport.beforeFetch = {}
            repeat(2) { h.engine.sync(bypassingBackoff = true) }
            assertIdle(h.engine.state.value)
            assertEquals("written since", live(h.backend.held())[mine], name)
        }
    }

    /** The round is stopped, or the process dies, after the deletion was saved. */
    @Test fun aReviewIsOverAlthoughTheRoundWasStoppedAfterTheDeletion() {
        for (dies in listOf(true, false)) engineTest {
            lateinit var transport: HookedTransport
            val h = agreedDeletion({ HookedTransport(it).also { hooked -> transport = hooked } })
            transport.beforeAcknowledge = { throw if (dies) ProcessDeath() else CancellationException("stopped") }
            try {
                h.engine.sync()
            } catch (_: ProcessDeath) {
            }
            assertEquals(10, h.device.library.envelopes.size)
            assertNull(h.device.halt)
            transport.beforeAcknowledge = {}
            assertIdle(h.device.relaunched(followUpRounds = follows).sync())
        }
    }

    /** Before anything is deleted the user has to sign in. The question alone would not say so, and agreeing would never help. */
    @Test fun signingInComesBeforeAReviewThatCannotGoOn() = engineTest {
        val h = agreedDeletion()
        h.device.library.put(edit(UUID(0, 40), "written meanwhile", 10_000))
        h.backend.configure { rejectEverything = SyncRejection.AuthenticationRequired("expired") }
        assertIs<SyncEngineState.NeedsAuthentication>(h.engine.sync())
        assertEquals(40, h.device.library.envelopes.size, "nothing was deleted")
        assertEquals(HaltReason.MASS_DELETION, h.device.halt?.reason, "and the question is still open")
        h.backend.configure { rejectEverything = null }
        assertHalted(h.engine.sync(), HaltReason.MASS_DELETION)
        assertEquals(40, h.device.library.envelopes.size, "nothing was deleted")
        h.engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIdle(h.engine.sync())
        assertEquals(10, h.device.library.envelopes.size)
        assertNull(h.device.halt)
    }

    // The same through the real transports

    private suspend fun EngineTestScope.goesOnWithTheRest(transport: SyncTransport, count: Int, sent: Int, pause: Double, stored: () -> Int) {
        val device = valueDevice(a, transport)
        device.library.write(count)
        val engine = device.engine(followUpRounds = follows)
        val state = engine.sync()
        assertEquals(sent, stored(), "a part of it was taken")
        assertEquals(SyncEngineState.Offline(device.clock.time + pause), state)
        assertEquals(sent, engine.confirmedBase.envelopes.size)
        device.clock.time += pause
        assertIdle(engine.sync())
        assertEquals(count, stored())
        assertEquals(count, engine.confirmedBase.envelopes.size)
        assertTrue(device.journal.isEmpty)
    }

    /** Git sends fifty records in a commit. The second push does not get through. */
    @Test fun gitThatLosesTheHostInTheMiddleOfAnUploadIsNotSynced() = GitFixture().use { fixture ->
        engineTest(seconds = 120) {
            fixture.transport("setup").initializeRepository()
            val pushes = AtomicInteger()
            fixture.server.intercept = { request ->
                val isPush = request.method == "POST" && request.path.endsWith("/git-receive-pack")
                if (isPush && pushes.incrementAndGet() == 2) GitTestServer.Response(500) else null
            }
            goesOnWithTheRest(fixture.transport(a), count = 120, sent = 50, pause = 5.0) {
                fixture.bareGit("ls-tree", "-r", "--name-only", "main").lines().count { it.startsWith("records/") }
            }
        }
    }

    /** iCloud takes two hundred records in a request, and has enough after the first. */
    @Test fun iCloudThatThrottlesAnUploadIsNotSynced() = ICloudFixture().use { fixture ->
        engineTest(seconds = 120) {
            val first = Fault.Hold().apply { release() }
            fixture.fake.plan(first, "records/modify")
            fixture.fake.plan(Fault.Refuse(503, "THROTTLED", retryAfter = 45.0), "records/modify")
            goesOnWithTheRest(fixture.phone().transport(sealer), count = 450, sent = 200, pause = 45.0) { fixture.fake.recordNames().size }
        }
    }
}
