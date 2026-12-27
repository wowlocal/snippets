package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultWait
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.android.testing.MemoryBackend
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.sync.app.SyncProviderId
import com.khm.snippets.core.sync.app.SyncStartFailure
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Collections
import com.khm.snippets.core.sync.app.SyncStartIssue as CoreStartIssue
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause

/** The app's real library, vault and coordinator, with providers in memory. */
class CoreSyncTest {
    private val connected = SyncConnections(SyncProvider.ICloud, SyncProvider.Git("example.com/me/library", "main"))

    private fun installation(git: MemoryBackend = MemoryBackend(SyncProviderId.GIT), iCloud: MemoryBackend = MemoryBackend(SyncProviderId.ICLOUD)) =
        RealLibrary(backends = listOf(git, iCloud), connections = connected).open()

    private fun test(library: RealLibrary, block: suspend CoroutineScope.(RealLibrary) -> Unit) =
        library.use { runBlocking { withTimeout(30_000) { block(it) } } }

    private suspend fun until(condition: () -> Boolean) {
        while (!condition()) delay(5)
    }

    private suspend fun RealLibrary.write(name: String) = library.create(NewSnippet(name = name, content = name)).value()
    private fun RealLibrary.names() = library.snapshot.value.entries.map { it.snippet.name }.toSet()

    @Test
    fun twoInstallationsShareALibraryAndItStaysWhenSyncIsOff() {
        val cloud = InMemoryTransport()
        test(installation(MemoryBackend(SyncProviderId.GIT, cloud))) { first ->
            assertEquals(SyncState.Off, first.sync.status.value.state)
            assertEquals("sync would start with a connected one", SyncProviderKind.ICloud, first.sync.status.value.provider?.kind)
            first.write("one")
            val phases = Collections.synchronizedList(ArrayList<SyncSwitchPhase>())
            assertEquals(Outcome.Success(Unit), first.sync.switchTo(SyncProviderKind.Git, phases::add))
            assertEquals(phases.sorted().distinct(), phases.toList())
            assertEquals(SyncSwitchPhase.CheckingDestination, phases.first())
            first.sync.status.value.run {
                assertTrue(isActive(SyncProviderKind.Git) && hasFetchedLibrary && state is SyncState.Idle)
                assertEquals(connected.git, provider)
            }
            until { first.schedule.isOn == true }

            installation(MemoryBackend(SyncProviderId.GIT, cloud)).use { second ->
                second.write("two")
                assertEquals(Outcome.Success(Unit), second.sync.switchTo(SyncProviderKind.Git))
                until { second.names() == setOf("one", "two") }
                assertEquals(Outcome.Success(Unit), second.sync.setEnabled(false))
            }
            assertEquals(Outcome.Success(Unit), first.sync.syncNow())
            until { first.names() == setOf("one", "two") }

            assertEquals(Outcome.Success(Unit), first.sync.setEnabled(false))
            assertEquals(SyncState.Off, first.sync.status.value.state)
            assertEquals("the same one would start again", SyncProviderKind.Git, first.sync.status.value.provider?.kind)
            until { first.schedule.isOn == false }
            assertEquals(Outcome.Failure(SyncError.NotEnabled), first.sync.syncNow())
            assertEquals(setOf("one", "two"), first.names())
            assertEquals(Outcome.Success(Unit), first.sync.setEnabled(true))
            assertTrue(first.sync.status.value.isActive(SyncProviderKind.Git))
        }
    }

    @Test
    fun syncGoesOnAfterARestartAndIsShownFromTheStart() = test(installation()) { first ->
        first.sync.switchTo(SyncProviderKind.Git).value()
        first.library.flush()
        val next = first.relaunch()
        assertTrue(next.sync.isLeftOn())
        assertTrue(next.sync.status.value.isActive(SyncProviderKind.Git))
        next.sync.status.first { it.state is SyncState.Idle && it.hasFetchedLibrary }
        assertEquals(VaultOwner.GitLibrary, next.sync.vaultOwner.value)
    }

    /**
     * The setup of a Git library runs rounds and stops sync while it holds the vault's turn. A
     * round that waited for a function of the vault would wait for itself.
     */
    @Test
    fun aRoundNeverWaitsForTheVaultsTurn() = test(installation()) { h ->
        h.vault.prepareVaultSetup().value()?.let { h.vault.commitVaultSetup(it).value() }
        val id = h.write("Token")
        h.vault.makeSecure(id).value()
        h.sync.switchTo(SyncProviderKind.Git).value()
        h.vault.withOwnerOnce {
            // Something for the vault to do in this round, and an unlocked session while it runs.
            h.write("another")
            assertEquals(GitSyncRoundResult.SYNCED, h.coordination.syncNow())
            assertEquals("done", h.coordination.withSyncStopped { "done" })
            assertEquals(GitSyncRoundResult.SYNCED, h.coordination.syncNow())
        }
        // While somebody waits for the turn as well.
        val held = CompletableDeferred<Unit>()
        val setup = async { h.vault.withOwnerOnce { held.await(); h.coordination.syncNow() } }
        val reveal = async { h.vault.reveal(id) }
        assertEquals(Outcome.Success(Unit), h.sync.syncNow())
        held.complete(Unit)
        assertEquals(GitSyncRoundResult.SYNCED, setup.await())
        assertEquals("Token", reveal.await().value())
    }

    @Test
    fun theVaultIsRemovedOnlyWhenSyncIsOffAndItsLastRoundHasEnded() {
        val git = MemoryBackend(SyncProviderId.GIT)
        test(installation(git)) { h ->
            h.vault.prepareVaultSetup().value()?.let { h.vault.commitVaultSetup(it).value() }
            val id = h.write("Token")
            h.vault.makeSecure(id).value()
            h.sync.switchTo(SyncProviderKind.Git).value()
            assertEquals(VaultResult.Failure(VaultError.SyncIsOn), h.vault.removeVault())

            val inFetch = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            git.beforeFetch = {
                // Deaf to its cancellation, like a call into a blocking library.
                withContext(NonCancellable) {
                    inFetch.complete(Unit)
                    release.await()
                }
            }
            val round = async { h.sync.syncNow() }
            inFetch.await()
            val off = async { h.sync.setEnabled(false) }
            // Turned off is only what nothing works for any more.
            delay(50)
            assertFalse(off.isCompleted)
            assertTrue(h.vault.removeVault() is VaultResult.Failure)
            assertTrue(h.library.snapshot.value.entry(id)!!.isSecure)
            release.complete(Unit)
            round.await()
            assertEquals(Outcome.Success(Unit), off.await())
            h.vault.removeVault().value()
            until { h.library.snapshot.value.entry(id) == null }

            // Not a deletion for the others. Here it waits until the library's vault is set up again.
            git.beforeFetch = {}
            h.sync.setEnabled(true)
            assertEquals(SyncState.WaitingForVault(VaultWait.GitVaultNotSetUp), h.sync.status.value.state)
            assertTrue(git.cloud.snapshot.any { it.id == id && !it.deleted })
            assertEquals(VaultResult.Failure(VaultError.GitVaultSetupRequired), h.vault.prepareVaultSetup())
        }
    }

    @Test
    fun withoutAScreenLockTheVaultStillSaysWhoseItIs() = test(installation()) { h ->
        h.vault.prepareVaultSetup().value()?.let { h.vault.commitVaultSetup(it).value() }
        h.sync.switchTo(SyncProviderKind.Git).value()
        h.owner.isDeviceSecure = false
        h.vault.refresh()
        assertEquals(VaultState.Unavailable(VaultUnavailableCause.NoScreenLock, VaultOwner.GitLibrary), h.vault.state.value)
    }

    @Test
    fun aLibraryVaultIsNeverMadeHere() = test(installation()) { h ->
        h.sync.switchTo(SyncProviderKind.ICloud).value()
        assertEquals(VaultOwner.ICloudLibrary, h.sync.vaultOwner.value)
        assertEquals(VaultResult.Failure(VaultError.ICloudVaultSetupRequired), h.vault.prepareVaultSetup())
        h.sync.switchTo(SyncProviderKind.Git).value()
        assertEquals(VaultResult.Failure(VaultError.GitVaultSetupRequired), h.vault.prepareVaultSetup())
        assertEquals(VaultResult.Failure(VaultError.GitVaultSetupRequired), h.vault.makeSecure(h.write("x")))
    }

    @Test
    fun aDestinationThatRefusesLeavesTheProviderBefore() {
        val iCloud = MemoryBackend(SyncProviderId.ICLOUD)
        test(installation(iCloud = iCloud)) { h ->
            h.sync.switchTo(SyncProviderKind.Git).value()
            iCloud.beforeOpen = { throw SyncStartFailure(CoreStartIssue.KEY_REQUIRED) }
            assertEquals(
                Outcome.Failure(SyncError.DestinationRefused(SyncState.CannotStart(SyncStartIssue.ICloudKeyRequired))),
                h.sync.switchTo(SyncProviderKind.ICloud),
            )
            assertTrue(h.sync.status.value.isActive(SyncProviderKind.Git))
            iCloud.beforeOpen = {}
            iCloud.beforePreflight = { throw SyncTransportFailure.Unreachable("test") }
            assertEquals(Outcome.Failure(SyncError.DestinationRefused(SyncState.Offline(null))), h.sync.switchTo(SyncProviderKind.ICloud))
            assertEquals(Outcome.Success(Unit), h.sync.syncNow())
        }
    }

    @Test
    fun aChoiceThatCannotBeReadIsShownAlthoughNothingSyncs() = test(installation()) { first ->
        first.sync.switchTo(SyncProviderKind.Git).value()
        first.root.resolve("Sync/selection.json").writeText("{damaged")
        val h = first.relaunch()
        h.sync.status.first { it.state == SyncState.CannotStart(SyncStartIssue.SelectionUnreadable) }
        assertEquals("no vault is made and none removed", VaultResult.Failure(VaultError.SyncIsOn), h.vault.removeVault())
        assertEquals(Outcome.Success(Unit), h.sync.switchTo(SyncProviderKind.Git))
        assertTrue(h.sync.status.value.state is SyncState.Idle)
    }

    @Test
    fun aLibraryFileThatIsGoneIsCalledGone() = test(installation()) { first ->
        assertEquals(Outcome.Success(Unit), first.sync.switchTo(SyncProviderKind.Git))
        first.write("One")
        assertEquals(Outcome.Success(Unit), first.sync.syncNow())
        first.scope.cancel()
        assertTrue(first.locations.snippetsFile.delete())
        val next = first.relaunch()
        until { next.library.snapshot.value.availability == LibraryAvailability.Quarantined }
        assertTrue(next.library.snapshot.value.isMissing)
        until { next.sync.status.value.state == SyncState.Halted(SyncHaltReason.LocalLibraryMissing) }
        assertEquals(SyncRecoveryAction.CheckAgain, next.sync.status.value.recoveryAction)
        next.close()
    }

    @Test
    fun aConnectionThatIsRemovedEndsSyncWithIt() {
        val iCloud = MemoryBackend(SyncProviderId.ICLOUD)
        test(installation(iCloud = iCloud)) { h ->
            h.sync.switchTo(SyncProviderKind.ICloud).value()
            h.sync.setEnabled(false).value()
            iCloud.key = null
            h.connections = connected.copy(iCloud = null)
            h.sync.connectionsChanged()
            h.sync.status.value.run {
                assertFalse(isEnabled)
                assertNull(connections.iCloud)
                assertEquals(connected.git, provider)
            }
        }
    }

    @Test
    fun aChangeThatWaitsIsPushedByTheWorker() {
        val git = MemoryBackend(SyncProviderId.GIT)
        test(installation(git)) { h ->
            h.sync.pushSoon()
            assertEquals("nothing to push while sync is off", 0, h.schedule.pushes)
            assertTrue(h.sync.run(SyncTask.PushChanges))
            h.sync.switchTo(SyncProviderKind.Git).value()
            h.sync.setForeground(true)
            git.cloud.configure { unreachable = true }
            val id = h.write("late")
            h.library.flush()
            h.sync.setForeground(false)
            h.sync.pushSoon()
            assertEquals(1, h.schedule.pushes)
            assertFalse("asked again later", h.sync.run(SyncTask.PushChanges))
            git.cloud.configure { unreachable = false }
            // The system asks again and again; the engine waits a moment after a failure.
            while (!h.sync.run(SyncTask.PushChanges)) delay(100)
            assertTrue(git.cloud.snapshot.any { it.id == id })
            assertTrue(h.sync.run(SyncTask.CheckForChanges))
        }
    }

    /** The system may start the process for the work alone, and the work before the library is open. */
    @Test
    fun workWaitsUntilTheLibraryIsOpen() {
        val git = MemoryBackend(SyncProviderId.GIT)
        test(installation(git)) { first ->
            first.sync.switchTo(SyncProviderKind.Git).value()
            val next = RealLibrary(first.root, first.keys, first.backends, first.connections)
            val work = async { next.sync.run(SyncTask.CheckForChanges) }
            delay(20)
            assertFalse(work.isCompleted)
            next.open()
            assertTrue(work.await())
            next.scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        }
    }

    @Test
    fun turningOffThatCannotBeSavedLeavesSyncOn() = test(installation()) { h ->
        h.sync.switchTo(SyncProviderKind.Git).value()
        h.disk.failing = { if (it.name == "selection.json") throw IOException("no space left") }
        assertEquals(Outcome.Failure(SyncError.NotSaved), h.sync.setEnabled(false))
        assertTrue(h.sync.status.value.isActive(SyncProviderKind.Git))
        h.disk.failing = {}
        assertEquals(Outcome.Success(Unit), h.sync.syncNow())
        assertEquals(Outcome.Success(Unit), h.sync.setEnabled(false))
    }

    @Test
    fun aDifferentTextOnBothSidesKeepsBoth() {
        val cloud = InMemoryTransport()
        test(installation(MemoryBackend(SyncProviderId.GIT, cloud))) { first ->
            val id = first.write("shared")
            first.sync.switchTo(SyncProviderKind.Git).value()
            installation(MemoryBackend(SyncProviderId.GIT, cloud)).use { second ->
                second.sync.switchTo(SyncProviderKind.Git).value()
                until { second.library.snapshot.value.entry(id) != null }
                first.library.update(id, SnippetEdit(content = "from the first")).value()
                second.library.update(id, SnippetEdit(content = "from the second")).value()
                repeat(3) {
                    first.sync.syncNow()
                    second.sync.syncNow()
                }
                fun RealLibrary.texts() = library.snapshot.value.entries.map { it.snippet.content }.toSet()
                until { first.texts() == setOf("from the first", "from the second") && second.texts() == first.texts() }
                assertEquals(LibraryAvailability.Ready, second.library.snapshot.value.availability)
            }
        }
    }
}
