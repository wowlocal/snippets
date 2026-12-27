package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.DeletionSafety
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals

/**
 * Random orders of deletions from elsewhere, failures, crashes and answers of the user, against one
 * rule: a deletion nobody marked goes into the library only while no question is open and it is small,
 * or when it is what the user has agreed to since, once: the same records, from a library that is
 * no smaller than it was then.
 *
 * `-Pengine.simulations=20000` runs more of them, `-Pengine.seed=17` one.
 */
class DeletionReviewSimulationTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"

    private fun edit(id: UUID, content: String, ms: Long, device: String) = MergeFixtures.plainEnvelope(id, ms, device, content, name = "Name")

    /** The rule, checked where the library changes. */
    private class Watched(private val disk: TestDisk) {
        var stopOnDisk: () -> Boolean = { false }

        /** What the user has agreed to, until the sync that follows is over. */
        var agreed: RecoveryContext.MassDeletion? = null
        val asked = ArrayList<RecoveryContext.MassDeletion>()
        var carriedOut = 0
        var small = 0

        fun makeLibrary() = object : ValueLibrary(disk) {
            override suspend fun applyRemote(batch: RemoteBatch): ApplyOutcome {
                val before = envelopes
                val isOpen = stopOnDisk()
                var gone = emptySet<UUID>()
                val outcome = try {
                    super.applyRemote(batch).also { gone = deletedBy(batch, before, it) }
                } catch (death: ProcessDeath) {
                    gone = if (envelopes === before) emptySet() else deletedBy(batch, before, null)
                    check(gone, before, isOpen)
                    throw death
                }
                check(gone, before, isOpen)
                return outcome
            }
        }

        private fun deletedBy(batch: RemoteBatch, before: Map<UUID, SyncEnvelope>, outcome: ApplyOutcome?): Set<UUID> =
            if (outcome?.retryIds?.isNotEmpty() == true) emptySet()
            else batch.envelopes.filter { it.deleted && it.id in before }.mapTo(HashSet()) { it.id }

        private fun check(gone: Set<UUID>, before: Map<UUID, SyncEnvelope>, isOpen: Boolean) {
            if (gone.isEmpty()) return
            val facts = RecoveryContext.MassDeletion(before.size, gone.size, DeletionSafety.fingerprint(gone))
            // Written out, not `covers`: this is the rule that one is held to.
            val isAgreed = agreed?.let {
                it.batchFingerprint == facts.batchFingerprint && it.requestedDeletions == gone.size && it.liveCount <= before.size
            }
            if (isAgreed == true) {
                check(isOpen) { "the stop is off the disk before the deletion is done" }
                agreed = null
                carriedOut += 1
                return
            }
            check(!isOpen) { "deleted ${gone.size} of ${before.size} while the user was asked about it" }
            check(gone.size <= DeletionSafety.allowedDeletions(before.size)) { "deleted ${gone.size} of ${before.size} without a question" }
            small += 1
        }
    }

    private class Totals {
        var asked = 0
        var carriedOut = 0
        var small = 0
    }

    private fun play(seed: Long, totals: Totals) = engineTest(seconds = 120) {
        val random = Random(seed)
        val log = ArrayList<String>()
        lateinit var watched: Watched
        val backend = InMemoryTransport(pageSize = if (random.nextInt(4) == 0) 7 else 100)
        val transport = HookedTransport(backend)
        val device = TestDevice(a, transport, sealer, dispatcher) { disk, _ -> Watched(disk).also { watched = it }.makeLibrary() }
        watched.stopOnDisk = { device.halt?.reason == HaltReason.MASS_DELETION }
        var time = 2_000L
        val ids = List(random.nextInt(8, 40)) { UUID(0, it + 1L) }.toMutableList()
        device.library.put(*ids.map { edit(it, "text", 1_000, a) }.toTypedArray())
        var engine = device.engine(followUpRounds = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS)
        assertIdle(engine.sync())

        fun deleteElsewhere() {
            val live = backend.held().filterValues { !it.deleted }.keys.sorted()
            if (live.isEmpty()) return
            val count = if (random.nextBoolean()) random.nextInt(1, 9) else random.nextInt(1, live.size + 1)
            val gone = live.shuffled(random).take(count)
            backend.seed(gone.map { seal(tombstone(it, ++time, b)) })
            log += "elsewhere $count of ${live.size} are deleted"
        }

        fun fail(): Nothing = throw when (random.nextInt(4)) {
            0 -> SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("expired"))
            1 -> SyncTransportFailure.Rejected(SyncRejection.Permanent("refused"))
            2 -> SyncTransportFailure.Rejected(SyncRejection.RateLimited(1.0))
            else -> SyncTransportFailure.Unreachable("gone")
        }

        var isMoody = true
        /** The next call is refused in a way that hides the question. */
        var isRefused = false
        fun meanwhile(where: String) {
            if (!isMoody) return
            if (isRefused) {
                isRefused = false
                log += "refused at $where"
                throw SyncTransportFailure.Rejected(if (random.nextBoolean()) SyncRejection.Permanent("refused") else SyncRejection.AuthenticationRequired("expired"))
            }
            if (random.nextInt(5) == 0) deleteElsewhere()
            if (random.nextInt(8) == 0) {
                log += "fails at $where"
                fail()
            }
        }
        transport.beforeSubmit = { _, _ -> meanwhile("submit") }
        transport.beforeFetch = { meanwhile("fetch") }
        transport.beforeAcknowledge = { meanwhile("acknowledge") }
        device.library.afterApply = {
            if (isMoody && random.nextInt(4) == 0) {
                val id = UUID(1, ++time)
                device.library.put(edit(id, "written during a round", time, a))
            }
        }

        suspend fun relaunch() {
            watched.agreed = null
            engine = device.relaunched(followUpRounds = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS)
        }

        suspend fun sync() {
            try {
                engine.sync(bypassingBackoff = true)
            } catch (_: ProcessDeath) {
                log += "dies"
                relaunch()
            }
            watched.agreed = null
            check((device.events.reports.lastOrNull()?.rounds ?: 0) <= MOST_ROUNDS) { "it does not come to an end" }
            log += "sync: ${engine.state.value}, on disk ${device.halt?.reason}, ${device.library.envelopes.size} here"
        }

        /** @return whether the user could answer something. */
        suspend fun answer(): Boolean {
            val action = engine.recoveryAction ?: return false
            if (action == SyncRecoveryAction.APPLY_REMOTE_DELETIONS) {
                watched.agreed = massDeletionFacts(device.halt).also(watched.asked::add)
            }
            try {
                engine.performRecovery(action)
            } catch (_: ProcessDeath) {
                relaunch()
            }
            log += "the user answers $action"
            return true
        }

        try {
            repeat(random.nextInt(8, 30)) {
                when (random.nextInt(14)) {
                    0, 1, 2 -> deleteElsewhere()
                    3 -> {
                        val gone = backend.held().filterValues { it.deleted }.keys.filterNot(::isCopy).sorted().shuffled(random).take(random.nextInt(1, 5))
                        backend.seed(gone.map { seal(edit(it, "restored ${++time}", time, b)) })
                    }
                    // A larger library allows more deletions without a question.
                    4 -> repeat(random.nextInt(1, 25)) {
                        val id = UUID(2, ++time)
                        device.library.put(edit(id, "new", time, a))
                    }
                    5 -> device.library.envelopes.keys.filterNot(::isCopy).sorted().randomOrNull(random)?.let {
                        device.library.put(edit(it, "edited ${++time}", time, a))
                    }
                    6 -> device.library.envelopes.keys.sorted().randomOrNull(random)?.let {
                        device.library.remove(it)
                        engine.noteUserDeletions(setOf(it))
                    }
                    7 -> {
                        device.library.missNext = random.nextInt(3)
                        log += "misses ${device.library.missNext}"
                    }
                    8 -> {
                        val refused = device.library.envelopes.keys.sorted().shuffled(random).take(random.nextInt(4))
                        val rejection = listOf(
                            SyncRejection.Conflict(null), SyncRejection.Permanent("refused"), SyncRejection.Permanent("record_too_large"),
                            SyncRejection.RateLimited(1.0), SyncRejection.AuthenticationRequired("expired"),
                        ).random(random)
                        backend.configure { rejectRecords = refused.associateWithTo(HashMap()) { rejection } }
                        log += "refuses ${refused.size} with $rejection"
                    }
                    9 -> {
                        device.library.deferIds = device.library.envelopes.keys.sorted().shuffled(random).take(random.nextInt(12)).toSet()
                        log += "${device.library.deferIds.size} wait"
                    }
                    10 -> if (random.nextBoolean()) relaunch() else device.disk.dieAt(random.nextInt(1, 14), after = random.nextBoolean())
                    11 -> {
                        val isFull = random.nextInt(3) == 0
                        device.disk.failing = { isFull && it == "write:state.json" }
                        log += "state.json fails: $isFull"
                    }
                    else -> if (answer()) isRefused = random.nextInt(3) == 0
                }
                if (device.disk.hasDied) relaunch()
                sync()
            }

            isMoody = false
            device.disk.failing = { false }
            device.library.apply { missNext = 0; deferIds = emptySet() }
            backend.configure { rejectRecords = HashMap() }
            log += "all is well again"
            relaunch()
            val before = watched.asked.size
            sync()
            var answers = 0
            while (answers < 8 && answer()) {
                answers += 1
                sync()
            }
            assertIdle(engine.state.value)
            assertEquals(null, device.halt)
            // Another batch is another question, and so is the same one for a smaller library. The same
            // one is not when the library has grown by a conflict copy.
            val asked = watched.asked.drop(before)
            for ((index, question) in asked.withIndex()) {
                val isNew = asked.take(index).none { it.batchFingerprint == question.batchFingerprint && it.liveCount <= question.liveCount }
                check(isNew) { "asked again about the same: $asked" }
            }
            assertEquals(backend.held().filterValues { !it.deleted }.keys, device.library.envelopes.keys)
        } catch (failure: Throwable) {
            throw AssertionError("seed $seed: ${failure.message}\n" + log.takeLast(25).joinToString("\n"), failure)
        }
        totals.asked += watched.asked.size
        totals.carriedOut += watched.carriedOut
        totals.small += watched.small
    }

    @Test fun nothingMuchIsDeletedThatTheUserDidNotAgreeTo() {
        val totals = Totals()
        val only = System.getProperty("engine.seed")?.toLong()
        val count = System.getProperty("engine.simulations")?.toLong() ?: 300
        for (seed in if (only == null) 1..count else only..only) play(seed, totals)
        if (only != null) return
        println("deletion reviews: asked ${totals.asked}, carried out ${totals.carriedOut}, small ones ${totals.small}")
        check(totals.asked > count / 4 && totals.carriedOut > count / 8 && totals.small > count / 4) { "too tame" }
    }

    /** A snippet was changed on both sides, and in the same fetch thirty others are gone. */
    @Test fun aConflictBesideTheDeletionDoesNotAskTwice() = engineTest {
        val backend = InMemoryTransport()
        val device = valueDevice(a, backend)
        val ids = List(40) { UUID(0, it + 1L) }
        device.library.put(*ids.map { edit(it, "text", 1_000, a) }.toTypedArray())
        val engine = device.engine(followUpRounds = SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS)
        assertIdle(engine.sync())
        backend.seed(ids.take(30).map { seal(tombstone(it, 9_000, b)) } + seal(edit(ids[39], "from there", 9_000, b)))
        device.library.put(edit(ids[39], "from here", 9_500, a))
        assertHalted(engine.sync(), HaltReason.MASS_DELETION)
        var asked = 0
        while (engine.recoveryAction == SyncRecoveryAction.APPLY_REMOTE_DELETIONS && asked < 5) {
            asked += 1
            engine.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
            engine.sync()
        }
        assertIdle(engine.state.value)
        assertEquals(1, asked)
    }

    private companion object {
        /** The first, its replay, and the longest chain that follows. */
        const val MOST_ROUNDS = 10

        /** A conflict copy names its source, which [edit] would drop. No editor does that. */
        fun isCopy(id: UUID) = id.mostSignificantBits !in 0..2
    }
}
