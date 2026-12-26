package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.saved
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals

/** Written for the review of how the app drives the coordinator. */
class CoordinatorWiringReviewTest {

    /** The user saves a new token while something else has the coordinator for longer than its patience. */
    @Test fun aRenewedConnectionIsUsedAlsoWhenItWasSavedDuringAnotherChange() = phoneTest {
        val phone = phone { listOf(TestBackend(SyncProviderId.GIT, Cloud(), it), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }
        val git = phone.backends.first { it.id == SyncProviderId.GIT } as TestBackend
        val iCloud = phone.backends.first { it.id == SyncProviderId.ICLOUD } as TestBackend
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        app.assertSynced()
        val before = git.transport

        // A switch whose destination answers slowly, and refuses in the end.
        val answer = CompletableDeferred<Unit>()
        iCloud.beforeCall = { answer.await(); unreachable() }
        app.scope.launch { app.sync.switchTo(SyncProviderId.ICLOUD) }
        settle()
        app.scope.launch { app.sync.connectionsChanged() }
        wait(20.0)
        answer.complete(Unit)
        wait(60.0)
        assertEquals(SyncProviderId.GIT, app.selection.current.provider)
        assertEquals(false, git.transport === before, "sync goes on with the old credentials")
    }

    /** The screen that renewed the connection is closed while another change of sync still has the session. */
    @Test fun aNewConnectionIsUsedAlthoughNobodyWaitsForItAnyMore() = phoneTest {
        val phone = phone { listOf(TestBackend(SyncProviderId.GIT, Cloud(), it), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        app.assertSynced()
        val before = phone.of(SyncProviderId.GIT).transport

        val answer = CompletableDeferred<Unit>()
        phone.of(SyncProviderId.ICLOUD).beforeCall = { answer.await(); unreachable() }
        app.scope.launch { app.sync.switchTo(SyncProviderId.ICLOUD) }
        settle()
        val screen = app.scope.launch { app.sync.connectionsChanged() }
        settle()
        assertEquals(true, screen.isActive, "it waits")
        screen.cancel()
        answer.complete(Unit)
        wait(60.0)
        assertEquals(SyncProviderId.GIT, app.selection.current.provider)
        assertEquals(false, phone.of(SyncProviderId.GIT).transport === before, "sync goes on with the old credentials")
        app.assertSynced()
    }

    private fun Phone.of(id: SyncProviderId) = backends.filterIsInstance<TestBackend>().first { it.id == id }

    /**
     * The library file is damaged, the user starts empty, and the process dies after any step of it. Nothing is
     * deleted at the provider in use or at the one used before, and the damaged bytes stay on this device.
     */
    @Test fun startingEmptyOverADamagedLibraryLosesNothingWhereverItDies() {
        for (isOn in listOf(true, false)) {
            var step = 0
            var isOver = false
            while (!isOver) {
                step += 1
                phoneTest {
                    val clouds = listOf(Cloud(1), Cloud(2))
                    val phone = phone("aaaaaaa1", TestVault.SHARED) {
                        listOf(TestBackend(SyncProviderId.ICLOUD, clouds[0], it), TestBackend(SyncProviderId.GIT, clouds[1], it))
                    }
                    val app = phone.launch()
                    app.sync.switchTo(SyncProviderId.ICLOUD)
                    repeat(3) { app.add("text $it") }
                    app.add("secret", isSecure = true)
                    app.sync.syncByHand()
                    app.sync.switchTo(SyncProviderId.GIT)
                    app.assertSynced()
                    val all = app.bodies
                    assertEquals(4, all.size)
                    if (!isOn) app.sync.setEnabled(false)
                    phone.kill()
                    val damaged = "{damaged".toByteArray()
                    phone.disk.put(phone.storage.snippetsFile, damaged)

                    suspend fun Phone.App.startEmpty() {
                        settle()
                        if (store.state.value.phase == LibraryPhase.QUARANTINED) {
                            store.startEmptyLibrary().value()
                            sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
                        }
                        if (!selection.current.isEnabled) sync.setEnabled(true)
                        settle()
                    }
                    val dying = phone.launch()
                    settle()
                    phone.disk.dieAt(step, after = step % 2 == 0)
                    try {
                        dying.startEmpty()
                    } catch (_: ProcessDeath) {
                    }
                    isOver = !phone.disk.hasDied
                    val next = phone.launch()
                    next.startEmpty()
                    val point = "sync $isOn, step $step"
                    assertEquals(SyncActionResult.Done, next.sync.syncByHand(), "$point: ${next.state}")
                    assertEquals(all, next.bodies, point)
                    assertEquals(0, clouds[1].held().values.count { it.deleted }, point)
                    assertEquals(true, phone.disk.files().any { phone.disk.bytes(it).contentEquals(damaged) }, "$point: the damaged file is kept")
                    assertEquals(SyncActionResult.Done, next.sync.switchTo(SyncProviderId.ICLOUD), point)
                    assertEquals(all, next.bodies, point)
                    assertEquals(0, clouds[0].held().values.count { it.deleted }, point)
                }
            }
            assertEquals(true, step > 10, "only $step steps")
        }
    }

    /** A backend that wants a day without this device: only the user may ask before, and a new process. */
    @Test fun aPauseOfADayIsKeptByEverythingButTheUser() = phoneTest {
        val cloud = Cloud()
        val phone = phone { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        app.assertSynced()
        cloud.memory.configure { rejectEverything = SyncRejection.RateLimited(1e9) }
        app.add("one")
        wait(5.0)
        assertEquals(86_400.0, (app.engineState as SyncEngineState.Offline).retryAfter - now(), 10.0)
        cloud.memory.configure { rejectEverything = null }
        val fetches = phone.of(SyncProviderId.GIT).transport.fetches
        app.sync.setForeground(true)
        app.add("two")
        wait(3_600.0)
        assertEquals(fetches, phone.of(SyncProviderId.GIT).transport.fetches)
        assertEquals(SyncActionResult.Done, app.sync.syncByHand())
        assertEquals(setOf("one", "two"), cloud.bodies())

        cloud.memory.configure { rejectEverything = SyncRejection.RateLimited(1e9) }
        app.add("three")
        wait(5.0)
        cloud.memory.configure { rejectEverything = null }
        app.sync.setForeground(false)
        wait(86_400.0)
        assertEquals(setOf("one", "two", "three"), cloud.bodies(), "by itself when the day is over")
    }

    /** Two phones in front of their user, and one keyword on both that the users give back and forth. */
    @Test fun twoPhonesThatAnswerEachOtherComeToRest() = phoneTest {
        val cloud = Cloud()
        val phones = listOf("aaaaaaa1", "bbbbbbb2").map { name -> phone(name) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) } }
        val apps = phones.map { it.launch() }
        apps.forEach { it.sync.switchTo(SyncProviderId.GIT); it.sync.setForeground(true) }
        val ids = List(4) { UUID(0, it + 1L) }
        for (round in 0 until 6) {
            for ((index, app) in apps.withIndex()) {
                val id = ids[(round + index) % ids.size]
                val old = app.store.state.value.ordinary.firstOrNull { it.id == id }
                val new = Snippet(id, "$index", ";k", "$round of $index", isEnabled = true, createdAt = old?.createdAt ?: now(), updatedAt = now())
                if (old == null) app.store.importSnippets(listOf(new)).value()
                else app.store.update(id, SnippetChanges(content = new.content, keyword = ";k", isEnabled = true)).value()
                app.store.saved()
            }
            wait(if (round % 2 == 0) 0.5 else 30.0)
        }
        wait(300.0)
        apps.forEach { it.assertSynced() }
        val shown = apps.map { app -> app.store.state.value.ordinary.associate { it.id to (it.content to it.isEnabled) } }
        assertEquals(shown[0], shown[1])
        assertEquals(1, shown[0].values.count { it.second }, "$shown")
        val before = cloud.memory.submittedBatches.size
        wait(600.0)
        assertEquals(before, cloud.memory.submittedBatches.size, "nobody has anything to say any more")
    }

    /** Whoever turns sync off or changes the provider while a new connection waits gets what they asked for. */
    @Test fun aConnectionThatWaitsDoesNotUndoWhatHasTheSession() {
        for (isOff in listOf(true, false)) phoneTest {
            val phone = phone { listOf(TestBackend(SyncProviderId.GIT, Cloud(), it), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }
            val app = phone.launch()
            app.sync.switchTo(SyncProviderId.GIT)
            val answer = CompletableDeferred<Unit>()
            phone.of(SyncProviderId.ICLOUD).beforeCall = { answer.await() }
            app.scope.launch { app.sync.switchTo(SyncProviderId.ICLOUD) }
            settle()
            repeat(3) { app.scope.launch { app.sync.connectionsChanged() } }
            wait(25.0)
            val opened = phone.connections.opened
            answer.complete(Unit)
            settle()
            if (isOff) app.sync.setEnabled(false)
            wait(60.0)
            assertEquals(SyncProviderId.ICLOUD, app.selection.current.provider)
            assertEquals(!isOff, app.selection.current.isEnabled)
            assertEquals(1, phone.connections.mostLive.coerceAtMost(1))
            if (isOff) assertEquals(SyncRunState.Off, app.state) else app.assertSynced()
            assertEquals(true, phone.connections.opened - opened <= 1, "opened ${phone.connections.opened - opened} times")
            assertEquals(if (isOff) 0 else 1, phone.connections.live)
        }
    }

    /** Half of what was deleted elsewhere is in the vault, and the vault is locked when the user agrees. */
    @Test fun aReviewedDeletionWithALockedVaultComesToItsEnd() = phoneTest {
        val cloud = Cloud()
        val phone = phone("aaaaaaa1", TestVault.SHARED) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        val ids = List(40) { app.add("text $it", isSecure = it % 2 == 0) }
        assertEquals(SyncActionResult.Done, app.sync.syncByHand())
        wait(10.0)
        val sealer = SyncKeyMaterial.sealer(cloud.material())
        cloud.memory.seed(
            ids.take(30).map { id ->
                val held = cloud.held().getValue(id)
                val hlc = MergeFixtures.hlc(AppleTime.hlcMillis(now()), device = "bbbbbbb2")
                // Deleted without a mark of the user, which is what makes this device ask.
                val deleted = SyncEnvelope.tombstone(id, held.secure, hlc, "bbbbbbb2")
                val vault = held.x[SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY]
                WireCodec.seal(if (vault == null) deleted else deleted.withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, vault), sealer)
            },
        )
        val next = phone.launch(unlocks = false)
        settle()
        var asked = 0
        while (next.sync.status.value.recoveryAction == SyncRecoveryAction.APPLY_REMOTE_DELETIONS && asked < 5) {
            asked += 1
            next.sync.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
            settle()
        }
        assertEquals(1, asked, "${next.state}")
        next.unlock()
        wait(60.0)
        next.assertSynced()
        assertEquals((30 until 40).mapTo(HashSet()) { "text $it" }, next.bodies)
    }

    /** A fetched losing version has become a snippet of its own here, and the round has ended before it could be sent. */
    @Test fun leavingTheAppSendsTheCopyOfAFetchedLosingVersion() = phoneTest {
        val cloud = Cloud()
        val conflict = SecureConflict()
        cloud.memory.seed(listOf(WireCodec.seal(conflict.survivor, SyncKeyMaterial.sealer(cloud.material()))))
        val phone = phone("aaaaaaa1", TestVault.SHARED) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        assertEquals(true, app.sync.pushWaitingChange())
        assertEquals(true, conflict.variant.copyId in cloud.held())
        assertEquals(true, phone.isJournalEmpty)
    }

    /** Nothing else goes out in that sync, so only the snippet that was turned off can ask for the round that sends it. */
    @Test fun aKeywordTurnedOffByAnotherDeviceAloneIsSentBeforeItIsSynced() = phoneTest {
        val cloud = Cloud()
        val phone = phone { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.GIT)
        val older = app.add("older")
        app.store.update(older, SnippetChanges(keyword = ";k")).value()
        app.store.saved()
        app.sync.syncByHand()
        assertEquals(true, cloud.held().getValue(older).fields!!.isEnabled)
        val later = now() + 100
        val newer = MergeFixtures.plainEnvelope(
            UUID.randomUUID(), AppleTime.hlcMillis(later), "bbbbbbb2", "newer", keyword = ";k", createdAt = later, updatedAt = later,
        )
        cloud.memory.seed(listOf(WireCodec.seal(newer, SyncKeyMaterial.sealer(cloud.material()))))
        assertEquals(SyncActionResult.Done, app.sync.syncByHand())
        assertEquals(false, app.store.state.value.ordinary.single { it.id == older }.isEnabled)
        assertEquals(false, cloud.held().getValue(older).fields!!.isEnabled)
    }
}
