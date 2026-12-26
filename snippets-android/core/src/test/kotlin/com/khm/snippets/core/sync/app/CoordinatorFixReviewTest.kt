package com.khm.snippets.core.sync.app

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.SyncHoldReason
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Ignore
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a second review looked for in the fixes of the first one ([CoordinatorReviewTest]). */
class CoordinatorFixReviewTest {

    private fun PhoneTest.git(cloud: Cloud, name: String = "aaaaaaa1", vault: TestVault? = null) =
        phone(name, vault) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }

    private val Phone.git get() = backends.filterIsInstance<TestBackend>().first { it.id == SyncProviderId.GIT }
    private val Phone.provider get() = storage.protocolLocations(git.key!!)!!

    private suspend fun Phone.launchSynced(): Phone.App = launch().also { app ->
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
        app.assertSynced()
    }

    private suspend fun Phone.App.synced() = assertEquals(SyncActionResult.Done, sync.syncByHand(), "$state")

    private fun Phone.App.idOf(body: String) = store.state.value.ordinary.single { it.content == body }.id

    /** Runs [body] with a death after every step in turn, until none is left. */
    private fun dyingAnywhere(body: suspend PhoneTest.(step: Int) -> Boolean) {
        var step = 0
        var isOver = false
        while (!isOver) {
            step += 1
            phoneTest { isOver = body(step) }
        }
        assertTrue(step > 4, "only $step steps")
    }

    // A library file that is missing, although nothing was ever lost

    /** A new phone that dies in its first round has sync files and no library file. That is no lost library. */
    @Test fun aNewPhoneThatDiesInItsFirstRoundIsNotQuarantined() = dyingAnywhere { step ->
        val cloud = Cloud()
        val first = git(cloud, "bbbbbbb2", TestVault.SHARED).launchSynced()
        val second = git(cloud, "ccccccc3", TestVault.SHARED).launchSynced()
        // An ordinary snippet, a deleted one, a secure one and both sides of a conflict.
        first.add("ordinary")
        val deleted = first.add("deleted")
        first.add("secret", isSecure = true)
        val contested = first.add("before")
        first.synced()
        second.synced()
        wait(5.0)
        first.delete(deleted)
        first.edit(contested, "of the first")
        wait(5.0)
        second.edit(contested, "of the second")
        repeat(3) {
            first.synced()
            second.synced()
        }
        val expected = first.bodies
        assertEquals(setOf("ordinary", "secret", "of the first", "of the second"), expected)

        val phone = git(cloud, vault = TestVault.SHARED)
        val app = phone.launch()
        phone.disk.dieAt(step, after = true)
        try {
            app.sync.switchTo(SyncProviderId.GIT)
        } catch (_: ProcessDeath) {
            // The next launch is what counts.
        }
        settle()
        val isOver = !phone.disk.hasDied
        val point = "step $step ${phone.disk.log.takeLast(3)}"
        val next = phone.launch()
        settle()
        assertEquals(LibraryPhase.READY, next.store.state.value.phase, point)
        next.sync.switchTo(SyncProviderId.GIT)
        next.synced()
        assertEquals(expected, next.bodies, point)
        isOver
    }

    /** This phone has only ever had secrets, so it has no library file when the first one is made ordinary elsewhere. */
    @Test fun aPhoneWithSecretsAloneThatDiesWhileOneIsMadeOrdinaryIsNotQuarantined() = dyingAnywhere { step ->
        val cloud = Cloud()
        val away = git(cloud, "bbbbbbb2", TestVault.SHARED).launchSynced()
        val id = away.add("secret", isSecure = true)
        away.synced()
        val phone = git(cloud, vault = TestVault.SHARED)
        val app = phone.launchSynced()
        assertEquals(null, phone.disk.bytes(phone.storage.snippetsFile), "there is a library file")
        away.move(id, isSecure = false)
        away.synced()
        phone.disk.log.clear()
        phone.disk.dieAt(step, after = true)
        try {
            app.sync.syncByHand()
        } catch (_: ProcessDeath) {
        }
        settle()
        val isOver = !phone.disk.hasDied
        val point = "step $step ${phone.disk.log.takeLast(3)}"
        val next = phone.launch()
        settle()
        assertEquals(LibraryPhase.READY, next.store.state.value.phase, point)
        next.synced()
        assertEquals(mapOf(id to ("secret" to false)), next.texts, point)
        assertEquals(setOf("secret"), cloud.bodies(), point)
        isOver
    }

    /** The user decides without sync to begin with an empty library. Nobody else's snippets are deleted for that. */
    @Test fun aMissingLibraryAnsweredWithSyncOffDeletesNothing() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        repeat(4) { app.add("text $it") }
        app.synced()
        app.sync.setEnabled(false)
        phone.kill()
        phone.disk.remove(phone.storage.snippetsFile)
        val next = phone.launch()
        settle()
        assertEquals(SyncRecoveryAction.CHECK_AGAIN, next.sync.status.value.recoveryAction)
        next.store.replaceQuarantinedLibrary(emptyList()).value()
        assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "${next.state}")
        next.add("new")
        val last = phone.launch()
        last.sync.setEnabled(true)
        settle()
        last.synced()
        val all = (0..3).mapTo(HashSet()) { "text $it" } + "new"
        assertEquals(all, last.bodies)
        assertEquals(all, cloud.bodies())
    }

    // Repairs

    /**
     * The repair is done, and the provider cannot be opened just then. What the user deletes until
     * it can counts: the mark that says "prove nothing" has to go with the repair.
     */
    @Test fun aRepairedProviderThatCannotOpenYetBelievesTheNextDeletion() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.add("two")
        app.synced()
        app.sync.setEnabled(false)
        val complete = SnippetLibraryCodec.decode(phone.disk.bytes(phone.storage.snippetsFile)!!)
        phone.kill()
        phone.disk.put(phone.provider.journalFile, "damaged".toByteArray())
        phone.disk.put(phone.storage.snippetsFile, "damaged".toByteArray())
        val restored = phone.launch()
        phone.disk.put(phone.storage.snippetsFile, SnippetLibraryCodec.encode(complete.filter { it.content == "one" }))
        assertEquals(SyncActionResult.Done, restored.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "${restored.state}")
        restored.sync.setEnabled(true)
        settle()
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.CHECKPOINT_UNREADABLE), restored.state)

        phone.git.before = { if (it == "open") throw IOException("no connection") }
        restored.sync.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.TEMPORARY), restored.state, "the control: it was repaired and did not open")
        restored.delete(restored.idOf("one"))
        phone.kill()
        phone.git.before = {}
        val next = phone.launch()
        settle()
        next.synced()
        assertEquals(setOf("two"), next.bodies)
        assertEquals(setOf("two"), cloud.bodies())
    }

    /**
     * The quarantine could not be written down, so the engine began a round, and that hangs in a
     * call nobody can interrupt. The user turns sync off and puts the library back.
     */
    @Test fun theLibraryIsNotRecoveredWhileTheOldEngineWindsDown() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.synced()
        val library = phone.disk.bytes(phone.storage.snippetsFile)!!
        phone.kill()
        phone.disk.remove(phone.storage.snippetsFile)
        phone.disk.failing = { it.startsWith("write:") }
        val gate = CompletableDeferred<Unit>()
        phone.git.beforeCall = { if (it == "preflight") withContext(NonCancellable) { gate.await() } }
        val next = phone.launch()
        settle()
        phone.disk.failing = { false }
        assertEquals(LibraryPhase.QUARANTINED, next.store.state.value.phase)
        assertEquals(SyncEngineState.Syncing, next.engineState, "the control: a round is at work")
        assertEquals(SyncActionResult.Done, next.sync.setEnabled(false))
        phone.disk.put(phone.storage.snippetsFile, library)
        assertEquals(SyncRecoveryAction.CHECK_AGAIN, next.sync.status.value.recoveryAction)
        assertEquals(SyncActionResult.Busy, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
        assertEquals(LibraryPhase.QUARANTINED, next.store.state.value.phase)

        gate.complete(Unit)
        settle()
        assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "${next.state}")
        assertEquals(setOf("one"), next.bodies)
        assertEquals(setOf("one"), cloud.bodies())
    }

    // The stop that could not be saved

    /** The disk is full when sync stops, and the user turns sync off before it was tried again. */
    @Ignore("turning sync off saves the switch without the stop that is still unsaved: the next launch does not say why sync is off")
    @Test fun turningSyncOffKeepsTheReasonOfAnUnsavedStop() = phoneTest {
        val cloud = Cloud().apply { account = 1 }
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.synced()
        cloud.account = 2
        phone.disk.failing = { it == "write:state.json" || it == "write:selection.json" }
        app.sync.syncByHand()
        settle()
        phone.disk.failing = { false }
        assertEquals(SyncActionResult.Done, app.sync.setEnabled(false))
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        val next = phone.launch()
        settle()
        assertEquals(HaltReason.ACCOUNT_CHANGED, (next.engineState as? SyncEngineState.Halted)?.reason, "${next.state}")
    }

    // Held records

    /**
     * A snippet the others know grew too large, and then the sync files have to be repaired, or
     * the provider changes and comes back. The others keep what they had, and deletions still count.
     */
    @Test fun aHeldRecordKeepsItsLastVersionElsewhereThroughRepairAndSwitch() {
        for (how in listOf("journal", "base", "both", "switch")) phoneTest {
            val clouds = listOf(Cloud(1), Cloud(2))
            val phone = phone { listOf(TestBackend(SyncProviderId.GIT, clouds[0], it), TestBackend(SyncProviderId.ICLOUD, clouds[1], it)) }
            val app = phone.launchSynced()
            val away = git(clouds[0], "bbbbbbb2").launchSynced()
            val large = app.add("short")
            app.add("kept")
            app.add("deleted")
            app.synced()
            app.edit(large, "x".repeat(700_000))
            app.synced()
            var next = app
            if (how == "switch") {
                assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.ICLOUD))
                assertEquals(setOf("kept", "deleted"), clouds[1].bodies(), "nothing of it went there")
                app.sync.switchTo(SyncProviderId.GIT)
            } else {
                phone.kill()
                if (how != "base") phone.disk.put(phone.provider.journalFile, "damaged".toByteArray())
                if (how != "journal") phone.disk.put(phone.provider.baseFile, "damaged".toByteArray())
                next = phone.launch()
                settle()
                assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT), "$how ${next.state}")
            }
            next.delete(next.idOf("deleted"))
            next.synced()
            away.synced()
            assertEquals(setOf("short", "kept"), away.bodies, how)
            assertEquals(setOf(700_000, 4), next.bodies.mapTo(HashSet()) { it.length }, how)
            assertEquals(mapOf(large to SyncHoldReason.RECORD_TOO_LARGE), next.sync.status.value.heldRecords, how)

            wait(5.0)
            next.edit(large, "short again")
            repeat(3) { next.synced() }
            away.synced()
            // Without its base this phone cannot know that the short text is the older one, and keeps both.
            val all = setOf("short again", "kept") + if (how == "base" || how == "both") setOf("short") else emptySet()
            assertEquals(all, away.bodies, how)
            assertEquals(all, next.bodies, how)
            assertEquals(emptyMap(), next.sync.status.value.heldRecords, how)
        }
    }

    /** What another phone deletes while the text here is too large: the text stays here, and is no longer theirs. */
    @Test fun aHeldRecordDeletedElsewhereStaysHere() = phoneTest {
        val cloud = Cloud()
        val app = git(cloud).launchSynced()
        val away = git(cloud, "bbbbbbb2").launchSynced()
        val large = app.add("short")
        app.synced()
        away.synced()
        wait(5.0)
        app.edit(large, "x".repeat(700_000))
        app.synced()
        wait(5.0)
        away.delete(large)
        away.synced()
        app.synced()
        app.synced()
        assertEquals(listOf(700_000), app.bodies.map { it.length })
        assertEquals(listOf(SyncHoldReason.RECORD_TOO_LARGE), app.sync.status.value.heldRecords.values.toList())
        wait(5.0)
        val id = app.store.state.value.ordinary.single().id
        app.edit(id, "short again")
        repeat(3) { app.synced() }
        away.synced()
        assertEquals(setOf("short again"), away.bodies)
    }
}
