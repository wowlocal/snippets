package com.khm.snippets.android.data.core

import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.feature.icloud.ICloudAnswer
import com.khm.snippets.android.feature.icloud.ICloudDecision
import com.khm.snippets.android.feature.icloud.ICloudFlow
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.android.testing.MemoryBackend
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.sync.app.SyncProviderId
import com.khm.snippets.core.sync.app.SyncStartFailure
import com.khm.snippets.core.sync.app.SyncStartIssue
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncRejection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Written for the review of sync in the app: the real library, vault and coordinator behind [CoreSync]. */
class CoreSyncReviewTest {
    private val connected = SyncConnections(SyncProvider.ICloud, SyncProvider.Git("example.com/me/library", "main"))
    private val git = MemoryBackend(SyncProviderId.GIT)
    private val iCloud = MemoryBackend(SyncProviderId.ICLOUD)

    private fun installation(git: MemoryBackend = this.git, iCloud: MemoryBackend = this.iCloud) =
        RealLibrary(backends = listOf(git, iCloud), connections = connected).open()

    private fun test(library: RealLibrary = installation(), block: suspend CoroutineScope.(RealLibrary) -> Unit) =
        library.use { runBlocking { withTimeout(30_000) { block(it) } } }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(5)
    }

    private suspend fun RealLibrary.write(name: String) = library.create(NewSnippet(name = name, content = name)).value()
    private fun RealLibrary.texts() = library.snapshot.value.entries.filter { !it.isSecure }.map { it.snippet.content }.toSet()
    private fun InMemoryTransport.live(): Set<UUID> = snapshot.filter { !it.deleted }.map { it.id }.toSet()

    /** The app is started again and finds no `snippets.json`. */
    private suspend fun RealLibrary.relaunchWithoutItsFile(): RealLibrary {
        library.flush()
        scope.cancel()
        assertTrue(locations.snippetsFile.delete())
        return relaunch().also { next ->
            until { next.library.snapshot.value.availability == LibraryAvailability.Quarantined }
            assertTrue(next.library.snapshot.value.isMissing)
        }
    }

    /** What `LibraryViewModel.startEmpty` does. */
    private suspend fun RealLibrary.startEmpty(): Outcome<Unit, *> {
        library.startEmpty().value()
        return sync.performRecovery(SyncRecoveryAction.CheckAgain)
    }

    // What the review found sound, and no test would have noticed otherwise

    /** A button that was drawn for another stop must not answer this one. */
    @Test
    fun anActionThatIsNotTheOneOfferedDoesNothing() = test { first ->
        first.write("one")
        first.sync.switchTo(SyncProviderKind.Git).value()
        val next = first.relaunchWithoutItsFile()
        until { next.sync.status.value.recoveryAction == SyncRecoveryAction.CheckAgain }
        next.locations.snippetsFile.writeBytes("[]".toByteArray())
        for (other in SyncRecoveryAction.entries - SyncRecoveryAction.CheckAgain) {
            assertEquals(Outcome.Failure(SyncError.ActionUnavailable), next.sync.performRecovery(other))
        }
        assertEquals(LibraryAvailability.Quarantined, next.library.snapshot.value.availability)
        next.scope.cancel()
    }

    @Test
    fun comingBackAsksTheProvider() = test { h ->
        h.sync.switchTo(SyncProviderKind.ICloud).value()
        val fetches = AtomicInteger()
        iCloud.beforeFetch = { fetches.incrementAndGet() }
        delay(200)
        assertEquals("nobody looks at the app", 0, fetches.get())
        h.sync.setForeground(true)
        until { fetches.get() > 0 }
    }

    @Test
    fun beforeTheSelectionIsKnownNoVaultIsMadeAndNoneRemoved() = test { first ->
        val next = RealLibrary(first.root, first.keys, first.backends, first.connections)
        assertTrue(next.sync.policy.libraryOwnsVault && next.sync.policy.syncIsEnabled)
        assertNull(next.sync.policy.holdSyncOff())
        next.scope.cancel()
    }

    @Test
    fun workIsAskedForAgainWhenTheLibraryDoesNotOpen() = test { first ->
        val next = RealLibrary(first.root, first.keys, first.backends, first.connections)
        runTest { for (task in SyncTask.entries) assertFalse(next.sync.run(task)) }
        next.scope.cancel()
    }

    @Test
    fun startingEmptyDeletesNothingAtAnyProvider() = test { first ->
        first.vault.prepareVaultSetup().value()?.let { first.vault.commitVaultSetup(it).value() }
        val token = first.write("Token")
        first.vault.makeSecure(token).value()
        val ids = (1..30).map { first.write("snippet $it") } + token
        first.sync.switchTo(SyncProviderKind.ICloud).value()
        first.sync.switchTo(SyncProviderKind.Git).value()
        assertEquals(ids.toSet(), git.cloud.live())
        assertEquals(ids.toSet(), iCloud.cloud.live())

        val next = first.relaunchWithoutItsFile()
        until { next.sync.status.value.recoveryAction == SyncRecoveryAction.CheckAgain }
        assertEquals(Outcome.Success(Unit), next.startEmpty())
        until { next.texts() == (1..30).map { "snippet $it" }.toSet() }
        assertEquals("Token", next.vault.reveal(token).value())
        assertEquals(ids.toSet(), git.cloud.live())
        // The provider this device does not sync with now, when it goes back to it.
        next.sync.switchTo(SyncProviderKind.ICloud).value()
        assertEquals(ids.toSet(), iCloud.cloud.live())
        assertEquals(ids.toSet(), next.library.snapshot.value.entries.map { it.snippet.id }.toSet())
        next.scope.cancel()
    }

    @Test
    fun startingEmptyWhileSyncIsOffDeletesNothingWhenItIsTurnedOn() = test { first ->
        val ids = (1..30).map { first.write("snippet $it") }
        first.sync.switchTo(SyncProviderKind.Git).value()
        first.sync.setEnabled(false).value()
        val next = first.relaunchWithoutItsFile()
        until { next.sync.status.value.recoveryAction == SyncRecoveryAction.CheckAgain }
        assertEquals(Outcome.Success(Unit), next.startEmpty())
        assertEquals(LibraryAvailability.Ready, next.library.snapshot.value.availability)
        next.sync.setEnabled(true).value()
        assertEquals(ids.toSet(), git.cloud.live())
        until { next.library.snapshot.value.entries.size == 30 }
        next.scope.cancel()
    }

    /** The file is there and cannot be read. It is kept, and every provider still has everything afterwards. */
    @Test
    fun startingEmptyInPlaceOfADamagedFileDeletesNothingAnywhere() {
        for (isOn in listOf(true, false)) test(installation(MemoryBackend(SyncProviderId.GIT), MemoryBackend(SyncProviderId.ICLOUD))) { first ->
            val (git, iCloud) = first.backends.map { (it as MemoryBackend).cloud }
            first.vault.prepareVaultSetup().value()?.let { first.vault.commitVaultSetup(it).value() }
            val token = first.write("Token")
            first.vault.makeSecure(token).value()
            val ids = ((1..30).map { first.write("snippet $it") } + token).toSet()
            first.sync.switchTo(SyncProviderKind.ICloud).value()
            first.sync.switchTo(SyncProviderKind.Git).value()
            if (!isOn) first.sync.setEnabled(false).value()
            first.library.flush()
            first.scope.cancel()
            first.locations.snippetsFile.writeText("{damaged")
            val next = first.relaunch()
            until { next.sync.status.value.recoveryAction == SyncRecoveryAction.CheckAgain }
            assertFalse(next.library.snapshot.value.isMissing)

            assertEquals(Outcome.Success(Unit), next.startEmpty())
            if (!isOn) next.sync.setEnabled(true).value()
            until { next.library.snapshot.value.entries.map { it.snippet.id }.toSet() == ids }
            assertEquals("Token", next.vault.reveal(token).value())
            assertEquals(ids, git.live())
            next.sync.switchTo(SyncProviderKind.ICloud).value()
            assertEquals(ids, iCloud.live())
            assertEquals(ids, next.library.snapshot.value.entries.map { it.snippet.id }.toSet())
            assertTrue(next.root.listFiles()!!.any { it.name.startsWith("snippets.json.corrupt-") && it.readText() == "{damaged" })
            next.scope.cancel()
        }
    }

    /** Whoever turned sync off may take away its key and its session next. */
    @Test
    fun turningSyncOffWaitsForTheRoundAtWork() = test { h ->
        h.sync.switchTo(SyncProviderKind.ICloud).value()
        val inFetch = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        iCloud.beforeFetch = { withContext(NonCancellable) { inFetch.complete(Unit); release.await() } }
        val round = async { h.sync.syncNow() }
        inFetch.await()
        val off = async { h.sync.setEnabled(false) }
        until { !h.sync.status.value.isEnabled }
        delay(300)
        assertFalse("the round is at work", off.isCompleted)
        release.complete(Unit)
        off.await().value()
        round.await()
    }

    /** What was typed without a network is only in the file and in the journal. */
    @Test
    fun anUnsentEditComesBackBesideTheSyncedTextAfterStartingEmpty() = test { first ->
        val id = first.write("one")
        first.sync.switchTo(SyncProviderKind.Git).value()
        git.cloud.configure { unreachable = true }
        first.library.update(id, SnippetEdit(content = "changed offline")).value()
        first.sync.syncNow()
        val next = first.relaunchWithoutItsFile()
        until { next.sync.status.value.recoveryAction == SyncRecoveryAction.CheckAgain }
        git.cloud.configure { unreachable = false }
        next.startEmpty()
        while (next.sync.syncNow() !is Outcome.Success) delay(100)
        until { next.texts().size == 2 }
        assertTrue(id in git.cloud.live())
        assertEquals(setOf("one", "changed offline"), next.texts())
        next.scope.cancel()
    }

    @Test
    fun aFileThatCameBackIsNotReplacedByAnEmptyLibrary() = test { first ->
        first.write("synced")
        first.sync.switchTo(SyncProviderKind.Git).value()
        git.cloud.configure { unreachable = true }
        first.write("not synced yet")
        first.library.flush()
        val file = first.locations.snippetsFile.readBytes()
        val next = first.relaunchWithoutItsFile()
        until { next.sync.status.value.recoveryAction == SyncRecoveryAction.CheckAgain }
        next.locations.snippetsFile.writeBytes(file)
        next.startEmpty()
        git.cloud.configure { unreachable = false }
        while (next.sync.syncNow() !is Outcome.Success) delay(100)
        until { "synced" in next.texts() }
        assertEquals(setOf("synced", "not synced yet"), next.texts())
        next.scope.cancel()
    }

    @Test
    fun aLaunchBeginsWithOneRound() = test { first ->
        first.write("one")
        first.sync.switchTo(SyncProviderKind.ICloud).value()
        first.library.flush()
        first.scope.cancel()
        val fetches = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        iCloud.beforeFetch = { fetches.incrementAndGet(); release.await() }
        val next = RealLibrary(first.root, first.keys, first.backends, first.connections)
        next.sync.setForeground(true)
        next.open()
        until { fetches.get() == 1 }
        delay(200)
        release.complete(Unit)
        next.sync.status.first { it.state is SyncState.Idle && it.hasFetchedLibrary }
        delay(300)
        assertEquals(1, fetches.get())
        next.scope.cancel()
    }

    @Test
    fun syncNowSaysDoneOnlyWhenEverythingIsSent() = test { first ->
        val id = first.write("shared")
        first.sync.switchTo(SyncProviderKind.Git).value()
        installation(MemoryBackend(SyncProviderId.GIT, git.cloud)).use { second ->
            second.sync.switchTo(SyncProviderKind.Git).value()
            until { second.library.snapshot.value.entry(id) != null }
            first.library.update(id, SnippetEdit(content = "from the first")).value()
            first.sync.syncNow().value()
            second.library.update(id, SnippetEdit(content = "from the second")).value()
            val result = second.sync.syncNow()
            val state = second.sync.status.value.state
            val sent = git.cloud.live().size
            second.sync.syncNow()
            assertEquals("after another round", 2, git.cloud.live().size)
            if (sent < 2) assertFalse("$result, $state with $sent of 2 sent", result is Outcome.Success && state is SyncState.Idle)
        }
    }

    /** Nothing that the provider refused, or took only a part of, is shown as synced. */
    @Test
    fun whatTheProviderDidNotTakeIsNeverShownAsSynced() {
        val rejections = listOf(
            SyncRejection.Conflict(null), SyncRejection.RateLimited(1.0), SyncRejection.AuthenticationRequired("expired"),
            SyncRejection.Permanent("refused"),
        )
        val wrong = ArrayList<String>()
        test { h ->
            h.sync.switchTo(SyncProviderKind.Git).value()
            for (rejection in rejections) {
                val id = h.write("refused with $rejection")
                h.write("beside $rejection")
                git.cloud.configure { rejectRecords[id] = rejection }
                val result = h.sync.syncNow()
                val status = h.sync.status.value
                val isSent = id in git.cloud.live()
                val saysSynced = status.state is SyncState.Idle && status.heldSnippets.none { it.id == id }
                if (!isSent && saysSynced) wrong += "$rejection"
                git.cloud.configure { rejectRecords.clear() }
                h.library.update(id, SnippetEdit(content = "again $rejection"))
                until { runBlocking { h.sync.syncNow() } is Outcome.Success || id in git.cloud.live() }
            }
        }
        assertEquals("shown as synced", emptyList<String>(), wrong)
    }

    /**
     * Git loses the network after the first push of a large upload, or iCloud throttles in the middle
     * of one: both transports report the rest as "try again".
     */
    @Test
    fun aSwitchThatSentAPartIsNotFinished() = test { h ->
        repeat(30) { h.write("snippet $it") }
        git.cloud.configure { acceptAtMostPerBatch = 10 }
        val result = h.sync.switchTo(SyncProviderKind.Git)
        val state = h.sync.status.value.state
        val sent = git.cloud.live().size
        assertFalse("the worker knows better", h.sync.run(SyncTask.PushChanges) && git.cloud.live().size < 30)
        assertFalse("$result and $state with $sent of 30 sent", sent < 30 && result is Outcome.Success)
    }

    @Test
    fun aPushIsTriedAgainWhenTheKeyStoreDidNotAnswer() = test { first ->
        first.sync.switchTo(SyncProviderKind.Git).value()
        first.write("typed before leaving")
        first.library.flush()
        first.scope.cancel()
        git.cloud.configure { unreachable = true }
        git.beforeOpen = { throw SyncStartFailure(SyncStartIssue.KEY_UNREADABLE) }
        val next = first.relaunch()
        val isDone = next.sync.run(SyncTask.PushChanges)
        git.beforeOpen = {}
        assertFalse("the change is unsent, and the key store may answer in a minute", isDone)
        next.scope.cancel()
    }

    /** The switch in Settings shows "off" at once, and its round is still at work. */
    @Test
    fun anUnlinkWaitsForTheRoundOfASyncThatWasJustTurnedOff() = test { h ->
        h.sync.switchTo(SyncProviderKind.ICloud).value()
        val fakes = FakeBackends(h.scope, MonotonicClock { 0 }, offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        fakes.iCloud.setState(ICloudState.Linked())
        val overlays = Overlays()
        val flow = ICloudFlow(fakes.iCloud, h.sync, ProviderSwitcher(h.sync, h.library, overlays, h.scope), overlays, h.clock, null, h.scope)
        val inFetch = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        iCloud.beforeFetch = { withContext(NonCancellable) { inFetch.complete(Unit); release.await() } }
        val round = async { h.sync.syncNow() }
        inFetch.await()
        val off = async { h.sync.setEnabled(false) }
        until { !h.sync.status.value.isEnabled }
        assertFalse("the round is at work", off.isCompleted)
        withContext(h.scope.coroutineContext) { flow.unlink() }
        until { flow.state.value.decision == ICloudDecision.Unlink }
        withContext(h.scope.coroutineContext) { flow.answer(ICloudAnswer.Confirm) }
        delay(300)
        val stillLinked = fakes.iCloud.state.value is ICloudState.Linked
        release.complete(Unit)
        round.await()
        off.await()
        assertTrue("the key is gone under a running round", stillLinked)
    }
}
