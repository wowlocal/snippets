package com.khm.snippets.core.sync.app

import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.Test
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Written for the review of new connections in the coordinator's own scope, and of a question behind a refusal. */
class ConnectionsReviewTest {
    /**
     * Connections are renewed in any order with everything else that opens and closes a session, by
     * callers that wait, give up at once, or give up later. In the end sync runs once, with the last one.
     */
    @Test fun theLastConnectionIsTheOneInUse() {
        for (seed in 1L..150L) phoneTest {
            val random = Random(seed)
            var credentials = 0
            val openedWith = HashMap<TestTransport, Int>()
            val phone = phone { listOf(TestBackend(SyncProviderId.GIT, Cloud(), it), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }
            val backends = phone.backends.filterIsInstance<TestBackend>()
            val opening = HashMap<TestBackend, Int>()
            backends.forEach { backend ->
                backend.before = { if (it == "open") opening[backend] = credentials }
                backend.beforeCall = {
                    openedWith.getOrPut(backend.transport) { opening.getValue(backend) }
                    delay(random.nextLong(0, 4_000))
                }
            }
            val app = phone.launch()
            app.sync.switchTo(SyncProviderId.GIT)
            val callers = ArrayList<Job>()
            val log = ArrayList<String>()
            repeat(random.nextInt(3, 20)) {
                when (random.nextInt(8)) {
                    0, 1, 2 -> {
                        credentials += 1
                        callers += app.scope.launch { app.sync.connectionsChanged() }
                        log += "new connection $credentials"
                        // Only a call that has begun counts: whoever gives up before that has not told anybody.
                        settle()
                    }
                    3 -> callers.randomOrNull(random)?.cancel().also { log += "a caller gives up" }
                    4 -> app.scope.launch { app.sync.switchTo(SyncProviderId.entries.random(random)) }.also { log += "switches" }
                    5 -> {
                        val isOn = random.nextInt(3) > 0
                        app.scope.launch { app.sync.setEnabled(isOn) }
                        log += "on: $isOn"
                    }
                    6 -> app.scope.launch { app.sync.syncByHand() }
                    else -> app.scope.launch { app.add("text $it") }
                }
                wait(random.nextDouble(0.0, 6.0))
            }
            wait(120.0)
            val point = "seed $seed: $log"
            assertEquals(true, callers.all { it.isCompleted }, point)
            assertEquals(if (app.selection.current.isEnabled) 1 else 0, phone.connections.live, point)
            app.sync.setEnabled(true)
            wait(120.0)
            app.assertSynced()
            val used = backends.first { it.id == app.selection.current.provider }.transport
            assertEquals(credentials, openedWith[used], point)
            assertEquals(1, phone.connections.live, point)
            val opened = phone.connections.opened
            wait(600.0)
            assertEquals(opened, phone.connections.opened, "$point: and nothing opens it again")
        }
    }

    /** The process ends while a caller waits. */
    @Test fun aCallerDoesNotOutliveTheCoordinator() = phoneTest {
        val phone = phone { listOf(TestBackend(SyncProviderId.GIT, Cloud(), it), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        val answer = CompletableDeferred<Unit>()
        phone.backends.filterIsInstance<TestBackend>().last().beforeCall = { answer.await() }
        app.scope.launch { app.sync.switchTo(SyncProviderId.ICLOUD) }
        settle()
        var isBack = false
        val caller = scope.backgroundScope.launch(dispatcher) {
            app.sync.connectionsChanged()
            isBack = true
        }
        settle()
        assertEquals(false, isBack)
        val opened = phone.connections.opened
        app.scope.coroutineContext[Job]!!.cancel()
        wait(60.0)
        assertEquals(true, caller.isCompleted)
        assertEquals(opened, phone.connections.opened, "nothing is opened any more")
    }

    /** Refused for good, or signed out, right after the user agreed. The session stays the same; the next poll asks again. */
    @Test fun aQuestionBehindARefusalComesBackByItself() {
        for (rejection in listOf(SyncRejection.Permanent("refused"), SyncRejection.AuthenticationRequired("expired"))) phoneTest {
            val cloud = Cloud()
            val phones = listOf("aaaaaaa1", "bbbbbbb2").map { name -> phone(name) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) } }
            val (app, away) = phones.map { phone -> phone.launch().also { it.sync.switchTo(SyncProviderId.GIT) } }
            val ids = (1..20).map { app.add("text $it") }
            app.sync.syncByHand()
            away.sync.syncByHand()
            away.store.syncDelegate = null
            // Six of twenty: one snippet more here, and the same number would pass without a question.
            ids.take(6).forEach { away.delete(it) }
            away.sync.syncByHand()
            app.sync.syncByHand()
            assertEquals(SyncRecoveryAction.APPLY_REMOTE_DELETIONS, app.sync.status.value.recoveryAction)

            val backend = phones[0].backends.filterIsInstance<TestBackend>().single()
            backend.beforeCall = { throw SyncTransportFailure.Rejected(rejection) }
            app.sync.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
            assertEquals(false, app.engineState is SyncEngineState.Halted, "${app.engineState}")
            repeat(20) { app.add("new $it") }
            wait(60.0)
            assertEquals(40, app.bodies.size)

            backend.beforeCall = {}
            app.sync.setForeground(true)
            wait(300.0)
            assertEquals(HaltReason.MASS_DELETION, assertIs<SyncEngineState.Halted>(app.engineState).reason)
            assertEquals(40, app.bodies.size, "nothing is deleted before the user says so again")
            var asked = 0
            while (app.sync.status.value.recoveryAction == SyncRecoveryAction.APPLY_REMOTE_DELETIONS && asked < 5) {
                asked += 1
                app.sync.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
                settle()
            }
            assertEquals(34, app.bodies.size)
            app.assertSynced()
        }
    }
}
