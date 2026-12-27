package com.khm.snippets.core.sync.app

import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticSyncState
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When rounds run, how sync starts and stops, and what the user can do (`SyncCoordinatorTests`). */
class SyncCoordinatorTest {

    private val gitPace = SyncRoundPacing(localChangeDelay = 30.0, localChangeMaximumWait = 120.0, activationRefreshInterval = 120.0)

    private fun PhoneTest.gitPhone(cloud: Cloud = Cloud(), pacing: SyncRoundPacing? = null, name: String = "aaaaaaa1") =
        phone(name) { listOf(TestBackend(SyncProviderId.GIT, cloud, it, pacing)) }

    private val Phone.backend get() = backends.filterIsInstance<TestBackend>().first()

    /** Connected to its provider, everything synced. */
    private suspend fun Phone.launchSynced(): Phone.App = launch().also { app ->
        assertEquals(SyncActionResult.Done, app.sync.switchTo(backend.id))
        app.assertSynced()
    }

    // Starting

    @Test fun aFreshInstallNeverTouchesAProvider() = phoneTest {
        val phone = gitPhone()
        val app = phone.launch()
        app.add("one")
        wait(1_000.0)
        assertEquals(SyncRunState.Off, app.state)
        assertEquals(0, phone.connections.opened)
        assertEquals(SyncActionResult.NotRunning, app.sync.syncByHand())
        assertEquals(SyncActionResult.NotRunning, app.sync.setEnabled(true))
        assertTrue(app.sync.pushWaitingChange())
        assertTrue(app.sync.checkForChanges())
    }

    @Test fun aLaunchWithSyncOnBeginsWithARound() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        phone.launchSynced()
        val app = phone.launch(starts = false)
        app.add("one")
        app.sync.start()
        settle()
        app.assertSynced()
        assertEquals(setOf("one"), cloud.bodies())
        assertTrue(app.sync.status.value.hasFetchedLibrary)
    }

    @Test fun aMissingKeyIsReportedAndNothingIsMade() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        phone.launchSynced()
        phone.backend.before = { if (it == "open") throw SyncStartFailure(SyncStartIssue.KEY_REQUIRED) }
        val app = phone.launch()
        settle()
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.KEY_REQUIRED), app.state)
        assertNull(app.sync.status.value.recoveryAction)
        app.add("one")
        wait(600.0)
        assertEquals(emptySet(), cloud.bodies())

        phone.backend.before = {}
        app.sync.connectionsChanged()
        settle()
        app.assertSynced()
        assertEquals(setOf("one"), cloud.bodies())
    }

    @Test fun aTemporaryFailureToStartIsTriedAgainAfterAMinute() = phoneTest {
        val phone = gitPhone()
        phone.launchSynced()
        phone.backend.before = { throw IOException("busy") }
        val app = phone.launch()
        settle()
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.TEMPORARY), app.state)
        assertEquals(SyncRecoveryAction.RETRY_SYNC, app.sync.status.value.recoveryAction)
        phone.backend.before = {}
        wait(59.0)
        assertIs<SyncRunState.CannotStart>(app.state)
        wait(2.0)
        app.assertSynced()
    }

    @Test fun anUnreadableSelectionStartsNothingUntilTheUserChooses() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        phone.launchSynced().add("one")
        phone.disk.put(File(phone.storage.syncFolder, "selection.json"), "{}".toByteArray())
        val app = phone.launch()
        settle()
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.SELECTION_UNREADABLE), app.state)
        assertTrue(app.selection.policy.libraryOwnsVault, "nothing may mint a vault meanwhile")
        assertFalse(app.sync.mayRemoveGit())
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
        assertEquals(setOf("one"), cloud.bodies())
    }

    // Pace

    @Test fun aBurstOfChangesIsOneRoundASecondAfterTheLast() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        val app = phone.launchSynced()
        val before = phone.backend.transport.fetches
        repeat(5) {
            app.add("text $it")
            wait(0.5)
        }
        assertEquals(before, phone.backend.transport.fetches)
        wait(0.6)
        assertEquals(5, cloud.bodies().size)
        assertEquals(1, cloud.memory.submittedBatches.size)
    }

    @Test fun gitWaitsThirtySecondsAndNeverMoreThanTwoMinutes() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud, gitPace)
        val app = phone.launchSynced()
        app.add("one")
        wait(29.0)
        assertEquals(emptySet(), cloud.bodies())
        wait(1.0)
        assertEquals(setOf("one"), cloud.bodies())

        val first = seconds
        while (cloud.bodies().size == 1) {
            app.add("text at $seconds")
            wait(10.0)
        }
        assertEquals(120.0, seconds - first)
    }

    @Test fun aPollAndTheAppComingBackLeaveAWaitingChangeItsTime() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud, gitPace)
        val app = phone.launchSynced()
        app.sync.setForeground(true)
        wait(200.0)
        val before = phone.backend.transport.fetches
        app.add("one")
        phone.backend.transport.notify(SyncTransportEvent.ChangesAvailable)
        app.sync.setForeground(false)
        app.sync.setForeground(true)
        wait(29.0)
        assertEquals(before, phone.backend.transport.fetches)
        wait(1.0)
        assertEquals(setOf("one"), cloud.bodies())
    }

    @Test fun comingBackSoonAfterARoundIsLeftToThePoll() = phoneTest {
        val phone = gitPhone(pacing = gitPace)
        val app = phone.launchSynced()
        val before = phone.backend.transport.fetches
        wait(100.0)
        app.sync.setForeground(true)
        settle()
        assertEquals(before, phone.backend.transport.fetches)
        app.sync.setForeground(false)
        wait(50.0)
        app.sync.setForeground(true)
        settle()
        assertEquals(before + 1, phone.backend.transport.fetches)
    }

    @Test fun itPollsOnlyInFrontOfTheUser() = phoneTest {
        val phone = gitPhone()
        val app = phone.launchSynced()
        val before = phone.backend.transport.fetches
        wait(300.0)
        assertEquals(before, phone.backend.transport.fetches)
        app.sync.setForeground(true)
        settle()
        val shown = phone.backend.transport.fetches
        wait(90.0)
        assertEquals(shown + 3, phone.backend.transport.fetches)
    }

    @Test fun goingToTheBackgroundSendsAWaitingChange() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud, gitPace)
        val app = phone.launchSynced()
        app.add("one")
        settle()
        assertTrue(app.sync.pushWaitingChange())
        assertEquals(setOf("one"), cloud.bodies())
        phone.backend.beforeCall = { unreachable() }
        app.add("two")
        settle()
        assertFalse(app.sync.pushWaitingChange(), "the caller has to come back for it")
    }

    @Test fun whatTheUserAsksForIsNeverPacedAndPassesTheBackoff() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud, gitPace)
        val app = phone.launchSynced()
        app.add("one")
        assertEquals(SyncActionResult.Done, app.sync.syncByHand())
        assertEquals(setOf("one"), cloud.bodies())

        phone.backend.beforeCall = { unreachable() }
        assertEquals(SyncActionResult.NotSynced, app.sync.syncByHand())
        assertIs<SyncEngineState.Offline>(app.engineState)
        phone.backend.beforeCall = {}
        assertEquals(SyncActionResult.Done, app.sync.syncByHand())
    }

    @Test fun offlineIsTriedAgainAtTheTimeTheEngineNames() = phoneTest {
        val phone = gitPhone()
        val app = phone.launchSynced()
        phone.backend.beforeCall = { unreachable() }
        app.sync.syncByHand()
        val attempts = ArrayList<Double>()
        val from = seconds
        phone.backend.beforeCall = {
            attempts += seconds - from
            unreachable()
        }
        wait(2.0 + 4.0 + 8.0 + 1.0)
        assertEquals(listOf(2.0, 6.0, 14.0), attempts)
        phone.backend.beforeCall = {}
        wait(16.0)
        app.assertSynced()
    }

    @Test fun whoAsksDuringARoundSharesTheNextOne() = phoneTest {
        val phone = gitPhone()
        val app = phone.launchSynced()
        val gate = CompletableDeferred<Unit>()
        phone.backend.beforeCall = { if (it == "preflight") gate.await() }
        val before = phone.backend.transport.fetches
        val asked = List(4) { scope.async(dispatcher) { app.sync.syncByHand() } }
        settle()
        gate.complete(Unit)
        settle()
        assertTrue(asked.all { it.await() == SyncActionResult.Done })
        assertEquals(before + 2, phone.backend.transport.fetches)
    }

    // Stops

    @Test fun aDamagedCheckpointIsRepairedAndNothingIsDeletedOrForgotten() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        val other = gitPhone(cloud, name = "bbbbbbb2")
        val app = phone.launchSynced()
        val kept = app.add("one")
        app.add("two")
        app.sync.syncByHand()
        val away = other.launchSynced()
        away.edit(kept, "one, edited there")
        away.add("three")
        away.sync.syncByHand()

        for (damage in listOf("base.json", "journal.json")) {
            val file = File(phone.storage.protocolLocations(phone.backend.key!!)!!.folder, damage)
            phone.disk.put(file, "damaged".toByteArray())
            val next = phone.launch()
            settle()
            assertEquals(SyncRunState.CannotStart(SyncStartIssue.CHECKPOINT_UNREADABLE), next.state, damage)
            next.add("written while $damage was damaged")
            assertEquals(SyncRecoveryAction.REPAIR_CHECKPOINT, next.sync.status.value.recoveryAction)
            assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT), "$damage: ${next.state}")
        }
        assertEquals(cloud.bodies(), phone.app.bodies)
        assertTrue(cloud.bodies().containsAll(setOf("one, edited there", "two", "three", "written while base.json was damaged")))
    }

    @Test fun manyRemoteDeletionsWaitForTheUserAcrossALaunch() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        val other = gitPhone(cloud, name = "bbbbbbb2")
        val app = phone.launchSynced()
        val ids = (1..20).map { app.add("text $it") }
        app.sync.syncByHand()
        val away = other.launchSynced()
        // Without the user's mark, as if the other device had lost its library.
        away.store.syncDelegate = null
        ids.drop(2).forEach { away.delete(it) }
        away.sync.syncByHand()

        app.sync.syncByHand()
        assertEquals(HaltReason.MASS_DELETION, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        assertEquals(20, app.bodies.size)
        assertEquals(DiagnosticEvent.SyncState(DiagnosticSyncState.HALTED, "mass_deletion"), app.recorded.last())
        val next = phone.launch()
        settle()
        assertEquals(SyncRecoveryAction.APPLY_REMOTE_DELETIONS, next.sync.status.value.recoveryAction)
        assertEquals(SyncActionResult.ActionUnavailable, next.sync.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT))
        assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS))
        assertEquals(setOf("text 1", "text 2"), next.bodies)
    }

    @Test fun aStopThatCannotBeSavedSwitchesSyncOff() = phoneTest {
        val cloud = Cloud().apply { account = 1 }
        val phone = gitPhone(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.sync.syncByHand()
        cloud.account = 2
        phone.disk.failing = { it == "write:state.json" }
        app.sync.syncByHand()
        settle()
        phone.disk.failing = { false }
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        assertFalse(app.selection.current.isEnabled)
        val next = phone.launch()
        settle()
        assertFalse(next.selection.current.isEnabled)
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(next.engineState).reason, "why it is off")
        assertEquals(0, phone.connections.live)
    }

    @Test fun aQuarantinedLibraryIsCheckedAgainWithSyncOff() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.add("two")
        app.sync.syncByHand()
        app.sync.setEnabled(false)
        val complete = phone.disk.bytes(phone.storage.snippetsFile)!!
        phone.kill()
        phone.disk.put(phone.storage.snippetsFile, "damaged".toByteArray())

        val next = phone.launch()
        settle()
        assertEquals(LibraryPhase.QUARANTINED, next.store.state.value.phase)
        assertEquals(HaltReason.LOCAL_LIBRARY_QUARANTINED, assertIs<SyncEngineState.Halted>(next.engineState).reason)
        assertEquals(SyncActionResult.NotSynced, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        // An old copy, which lacks "two".
        val old = com.khm.snippets.core.codec.SnippetLibraryCodec.decode(complete).filter { it.content == "one" }
        phone.disk.put(phone.storage.snippetsFile, com.khm.snippets.core.codec.SnippetLibraryCodec.encode(old))
        assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        assertEquals(LibraryPhase.READY, next.store.state.value.phase)
        assertEquals(setOf("one"), next.bodies)

        assertEquals(SyncActionResult.Done, next.sync.setEnabled(true))
        settle()
        next.assertSynced()
        assertEquals(setOf("one", "two"), next.bodies, "what the old copy lacks was not deleted")
        assertEquals(setOf("one", "two"), cloud.bodies())
    }

    @Test fun anotherKeySealsEverythingAgain() = phoneTest {
        val cloud = Cloud()
        val phone = gitPhone(cloud)
        val app = phone.launchSynced()
        val id = app.add("one")
        app.add("two")
        app.sync.syncByHand()
        val next = ByteArray(64) { 99 }
        phone.backend.material = next
        val relaunched = phone.launch(starts = false)
        relaunched.edit(id, "one, edited")
        relaunched.sync.start()
        settle()
        relaunched.assertSynced()
        val held = cloud.held(next).values.mapTo(HashSet()) { String(it.fields!!.content, Charsets.UTF_8) }
        assertEquals(setOf("one, edited", "two"), held)
        val sent = cloud.memory.submittedBatches.size
        phone.launch()
        settle()
        assertEquals(sent, cloud.memory.submittedBatches.size, "once")
    }

    // The setup of a Git library

    @Test fun nothingRunsWhileTheConnectionChangesAndTheNewOneIsUsedAfterwards() = phoneTest {
        val first = Cloud()
        val second = Cloud(2)
        val phone = gitPhone(first)
        val app = phone.launchSynced()
        app.add("one")
        val result = app.sync.withSyncStopped {
            assertEquals(0, phone.connections.live)
            assertEquals(SyncActionResult.Busy, app.sync.setEnabled(false))
            app.add("two")
            wait(100.0)
            assertEquals(0, phone.connections.live)
            phone.backend.key = "f".repeat(32)
            phone.backend.cloud = second
            phone.backend.material = second.material()
            "done"
        }
        assertEquals("done", result)
        settle()
        app.assertSynced()
        assertEquals(setOf("one", "two"), second.bodies())
        assertEquals("f".repeat(32), app.selection.current.location)
        assertEquals(1, phone.connections.mostLive)
    }

    @Test fun syncGoesOnWhenTheChangeOfTheConnectionFails() = phoneTest {
        val phone = gitPhone()
        val app = phone.launchSynced()
        val failure = runCatching { app.sync.withSyncStopped { throw IOException("no") } }.exceptionOrNull()
        assertIs<IOException>(failure)
        settle()
        app.assertSynced()
    }

    /** Cancelled at whatever moment, also the one it is allowed to begin at, it leaves sync running. */
    @Test fun aCancelledChangeOfTheConnectionGivesSyncBack() = phoneTest {
        val app = gitPhone().launchSynced()
        // As from the screens: not on the coordinator's own dispatcher.
        val screen = StandardTestDispatcher(scope.testScheduler)
        var begun = 0
        for (moment in 0..30) {
            val change = scope.backgroundScope.launch(screen) { app.sync.withSyncStopped { begun += 1 } }
            withContext(screen) { repeat(moment) { yield() } }
            change.cancel()
            settle()
            assertTrue(change.isCompleted, "moment $moment")
            assertEquals(SyncActionResult.Done, app.sync.syncByHand(), "moment $moment: ${app.state}")
            assertEquals(SyncActionResult.Done, app.sync.setEnabled(true), "moment $moment")
        }
        assertTrue(begun in 1..29, "begun $begun times")
    }

    @Test fun setupIsToldWhereTheLibraryWasMerged() = phoneTest {
        val phone = gitPhone()
        val app = phone.launchSynced()
        app.add("one")
        app.sync.syncByHand()
        app.sync.withSyncStopped { assertEquals(phone.base!!.cursor, app.sync.mergedCursor(phone.backend.key!!)) }
        assertNull(app.sync.mergedCursor("e".repeat(32)))
    }

    @Test fun gitMayBeRemovedOnceSyncIsOff() = phoneTest {
        val phone = gitPhone()
        val app = phone.launchSynced()
        assertTrue(app.sync.isGitActive)
        assertFalse(app.sync.mayRemoveGit())
        app.sync.setEnabled(false)
        assertFalse(app.sync.isGitActive)
        assertTrue(app.sync.mayRemoveGit())
        assertTrue(app.selection.policy.libraryOwnsVault, "the vault still belongs to the library")
    }
}
