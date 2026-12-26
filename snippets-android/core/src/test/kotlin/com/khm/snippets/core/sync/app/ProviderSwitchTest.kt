package com.khm.snippets.core.sync.app

import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.sync.engine.SyncEngineState
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The change from one provider to another (`SyncBackendSelectionStoreTests`, the switch part). */
class ProviderSwitchTest {

    /** A phone with two providers, synced with the first, and something in the second already. */
    private class Setting(val test: PhoneTest) {
        val old = Cloud(1)
        val new = Cloud(2)
        lateinit var from: TestBackend
        lateinit var to: TestBackend
        val phone = test.phone { connections ->
            from = TestBackend(SyncProviderId.ICLOUD, old, connections)
            to = TestBackend(SyncProviderId.GIT, new, connections)
            listOf(from, to)
        }

        suspend fun prepare(): Phone.App {
            val there = test.phone("bbbbbbb2") { listOf(TestBackend(SyncProviderId.GIT, new, it)) }.launch()
            there.sync.switchTo(SyncProviderId.GIT)
            there.add("already there")
            assertEquals(SyncActionResult.Done, there.sync.syncByHand())
            val app = phone.launch()
            assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.ICLOUD))
            app.add("synced")
            assertEquals(SyncActionResult.Done, app.sync.syncByHand())
            app.add("not sent yet")
            return app
        }
    }

    private fun switchTest(test: suspend Setting.(Phone.App) -> Unit) = phoneTest {
        val setting = Setting(this)
        test(setting, setting.prepare())
    }

    private val everything = setOf("already there", "synced", "not sent yet")

    @Test fun bothLibrariesAreMergedAndTheOldOneIsLeftAsItWas() = switchTest { app ->
        val phases = ArrayList<SyncSwitchPhase>()
        val left = old.bodies()
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT, phases::add))
        assertEquals(SyncSwitchPhase.entries.toList(), phases.toList())
        assertEquals(everything, app.bodies)
        assertEquals(everything, new.bodies())
        assertEquals(left, old.bodies())
        assertEquals(SyncSelection(SyncProviderId.GIT, isEnabled = true, location = to.key), app.selection.current)
        assertFalse(app.sync.hasUnfinishedProviderSwitch)
        assertEquals(2, phone.connections.mostLive, "only the look at the destination overlaps")

        // And back: the first library is where it was, and gets what is new.
        app.add("later")
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.ICLOUD))
        assertEquals(everything + "later", old.bodies())
        assertEquals(everything, new.bodies())
    }

    @Test fun aDeletionMadeWithOneProviderIsNotTakenBackByTheOther() = switchTest { app ->
        app.sync.switchTo(SyncProviderId.GIT)
        app.delete(app.store.state.value.ordinary.single { it.content == "synced" }.id)
        app.sync.syncByHand()
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.ICLOUD))
        assertEquals(everything - "synced", app.bodies)
        assertEquals(everything - "synced", old.bodies())
    }

    @Test fun aDestinationThatCannotBeUsedChangesNothing() = switchTest { app ->
        val before = app.selection.current
        suspend fun refused(expected: SyncActionResult?) {
            val result = app.sync.switchTo(SyncProviderId.GIT)
            if (expected != null) assertEquals(expected, result) else assertIs<SyncActionResult.DestinationRefused>(result)
            assertEquals(before, app.selection.current)
            assertFalse(app.sync.hasUnfinishedProviderSwitch)
            test.settle()
            app.assertSynced()
            assertEquals(1, phone.connections.live, "sync goes on")
        }
        for (issue in listOf(SyncStartIssue.KEY_REQUIRED, SyncStartIssue.CREDENTIAL_REQUIRED)) {
            to.before = { if (it == "open") throw SyncStartFailure(issue) }
            refused(SyncActionResult.DestinationRefused(issue))
        }
        to.before = { throw IOException("no") }
        refused(SyncActionResult.DestinationRefused(SyncStartIssue.TEMPORARY))
        to.before = {}
        val key = to.key
        to.key = null
        refused(SyncActionResult.DestinationRefused(SyncStartIssue.NOT_CONNECTED))
        to.key = key
        to.beforeCall = { unreachable() }
        refused(null)
        to.beforeCall = {}
        phone.disk.failing = { it == "write:selection.json" }
        refused(SyncActionResult.NotSaved)
        phone.disk.failing = { false }
        assertEquals(setOf("already there"), new.bodies())
        assertEquals(SyncActionResult.DestinationRefused(SyncStartIssue.NOT_CONNECTED), app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
    }

    @Test fun aFirstRoundThatFailsIsFinishedLater() = switchTest { app ->
        for (call in listOf("submit", "fetch")) {
            to.beforeCall = { if (it == call) unreachable() }
            assertEquals(SyncActionResult.NotSynced, app.sync.switchTo(SyncProviderId.GIT), call)
            assertTrue(app.sync.hasUnfinishedProviderSwitch)
            assertTrue(app.sync.mayMoveGitTo(to.key!!))
            assertFalse(app.sync.mayMoveGitTo("e".repeat(32)))
            assertTrue(app.bodies.containsAll(setOf("synced", "not sent yet")))
        }
        to.beforeCall = {}
        test.wait(30.0)
        app.assertSynced()
        assertFalse(app.sync.hasUnfinishedProviderSwitch)
        assertEquals(everything, new.bodies())
        assertEquals(everything, app.bodies)
    }

    /** Every durable step, and every call of the backend, before and after it happened. */
    /** The same with one write or one call that fails, and an app that goes on running. */
    @Test fun anyStepOfItMayFail() {
        var step = 0
        var stops = 0
        var isDone = false
        while (!isDone) {
            step += 1
            switchTest { app ->
                var steps = 0
                var failed: String? = null
                fun fails(name: String): Boolean {
                    steps += 1
                    if (steps == step) failed = name
                    return steps == step
                }
                to.beforeCall = { if (fails(it)) unreachable() }
                phone.disk.failing = ::fails
                val result = app.sync.switchTo(SyncProviderId.GIT)
                to.beforeCall = {}
                phone.disk.failing = { false }
                val point = "step $step $failed: $result"
                assertTrue(app.bodies.containsAll(setOf("synced", "not sent yet")), point)
                val selected = app.selection.current
                assertTrue(selected.isEnabled, point)
                when (result) {
                    SyncActionResult.Done, SyncActionResult.NotSynced, SyncActionResult.NotRunning ->
                        assertEquals(SyncProviderId.GIT, selected.provider, point)
                    else -> {
                        assertEquals(SyncProviderId.ICLOUD, selected.provider, point)
                        assertFalse(app.sync.hasUnfinishedProviderSwitch, point)
                    }
                }
                // Nothing fails any more, and nobody asks again.
                test.wait(200.0)
                if (app.engineState is SyncEngineState.Halted) {
                    // The engine stops when it cannot save its own files. The user has the way out.
                    stops += 1
                    assertEquals(SyncActionResult.Done, app.sync.performRecovery(app.sync.status.value.recoveryAction!!), "$point ${app.state}")
                }
                app.assertSynced()
                assertEquals(selected.provider, app.selection.current.provider, point)
                assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT), "$point ${app.state}")
                assertFalse(app.sync.hasUnfinishedProviderSwitch, point)
                assertEquals(everything, app.bodies, point)
                assertEquals(everything, new.bodies(), point)
                isDone = failed == null
            }
        }
        assertTrue(step > 10, "only $step steps")
        assertTrue(stops < step / 2, "$stops of $step steps stopped sync")
    }

    @Test fun theProcessMayDieAnywhereInIt() {
        var step = 0
        var isDone = false
        while (!isDone) {
            step += 1
            for (after in listOf(false, true)) switchTest { app ->
                to.beforeCall = { phone.disk.step(it) {} }
                phone.disk.dieAt(step, after)
                val isOver = try {
                    app.sync.switchTo(SyncProviderId.GIT) == SyncActionResult.Done && !phone.disk.hasDied
                } catch (_: ProcessDeath) {
                    false
                }
                val point = "step $step after=$after ${phone.disk.log.takeLast(3)}"
                val next = phone.launch()
                test.wait(100.0)
                val selected = next.selection.current
                assertTrue(selected.provider in setOf(SyncProviderId.ICLOUD, SyncProviderId.GIT) && selected.isEnabled, point)
                assertTrue(next.bodies.containsAll(setOf("synced", "not sent yet")), point)
                if (selected.provider == SyncProviderId.ICLOUD) assertNull(selected.unfinishedSwitch, point)
                assertEquals(SyncActionResult.Done, next.sync.switchTo(SyncProviderId.GIT), "$point ${next.state}")
                assertEquals(everything, next.bodies, point)
                assertEquals(everything, new.bodies(), point)
                assertFalse(next.sync.hasUnfinishedProviderSwitch, point)
                isDone = isDone || isOver
            }
        }
        assertTrue(step > 10, "only $step steps")
    }

    @Test fun switchingIsNoAnswerToAStop() = switchTest { app ->
        old.account = 1
        app.sync.syncByHand()
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        app.sync.switchTo(SyncProviderId.GIT)
        assertIs<SyncEngineState.Halted>(app.engineState)
        assertEquals(setOf("already there"), new.bodies())
        assertEquals(SyncRecoveryAction.USE_CURRENT_ACCOUNT, app.sync.status.value.recoveryAction)
        assertEquals(SyncActionResult.Done, app.sync.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT))
        assertEquals(everything, new.bodies())
    }

    /** The other provider's base would call everything the restored copy lacks deleted. */
    @Test fun aRestoredLibraryIsNoDeletionForTheProviderThatIsNotInUse() = switchTest { app ->
        app.sync.syncByHand()
        app.sync.switchTo(SyncProviderId.GIT)
        val complete = phone.disk.bytes(phone.storage.snippetsFile)!!
        phone.kill()
        phone.disk.put(phone.storage.snippetsFile, "damaged".toByteArray())
        val next = phone.launch()
        test.settle()
        val codec = com.khm.snippets.core.codec.SnippetLibraryCodec
        phone.disk.put(phone.storage.snippetsFile, codec.encode(codec.decode(complete).filter { it.content != "synced" }))
        // While Git cannot be reached, so that only the restored copy is here.
        to.beforeCall = { unreachable() }
        next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        assertEquals(everything - "synced", next.bodies)
        assertEquals(SyncActionResult.Done, next.sync.switchTo(SyncProviderId.ICLOUD))
        assertTrue("synced" in next.bodies && "synced" in old.bodies())
    }

    @Test fun theSelectionSurvivesItsFile() {
        val switch = ProviderSwitch(SyncProviderId.ICLOUD, SyncProviderId.GIT, "0".repeat(32))
        for (selection in listOf(
            SyncSelection(),
            SyncSelection(SyncProviderId.ICLOUD),
            SyncSelection(SyncProviderId.SNIPPETS_CLOUD, isEnabled = true, location = "1".repeat(32)),
            SyncSelection(SyncProviderId.GIT, isEnabled = true, switch, "0".repeat(32)),
        )) assertEquals(selection, SelectionStore.decode(SelectionStore.encode(selection)))
        for (broken in listOf(
            "", "{}", """{"schemaVersion":2,"isEnabled":false}""", """{"schemaVersion":1,"isEnabled":true}""",
            """{"schemaVersion":1,"isEnabled":true,"provider":"other"}""",
            """{"schemaVersion":1,"isEnabled":true,"provider":"git","switch":{"source":"git","target":"icloud","targetLocation":"x"}}""",
        )) assertTrue(runCatching { SelectionStore.decode(broken.toByteArray()) }.isFailure, broken)
    }
}
