package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.git.testing.SetupDevice
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.library.LibraryQuarantine
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.SyncEngineDispatchers
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.FakeClock
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Reproductions of defects found in a review of the sync coordinator and their controls. */
class CoordinatorReviewTest {

    private val gitPace = SyncRoundPacing(localChangeDelay = 30.0, localChangeMaximumWait = 120.0, activationRefreshInterval = 120.0)

    private fun PhoneTest.git(cloud: Cloud, name: String = "aaaaaaa1", vault: TestVault? = null, pacing: SyncRoundPacing? = null) =
        phone(name, vault) { listOf(TestBackend(SyncProviderId.GIT, cloud, it, pacing)) }

    private val Phone.git get() = backends.filterIsInstance<TestBackend>().first { it.id == SyncProviderId.GIT }

    private suspend fun Phone.launchSynced(): Phone.App = launch().also { app ->
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
        app.assertSynced()
    }

    private suspend fun Phone.App.synced() = assertEquals(SyncActionResult.Done, sync.syncByHand(), "$state")

    // Removing the vault from this device

    /** The live secure records of a cloud. */
    private fun Cloud.secrets() = held().values.count { it.secure && !it.deleted }

    // Controls: sync has stopped completely before the vault goes.
    @Test fun aRemovedVaultComesBackFromTheLibrary() = joinsAgain(duringARound = false)
    @Test fun syncGoesOnWithoutTheRemovedVault() = goesOnWithout(duringARound = false)

    /**
     * The user switches sync off while a round is writing down what it applied, and removes the
     * vault from this phone at once. The round then writes back the base it had in memory, with
     * the secure records the removal had just taken out of it.
     */
    @Test fun aVaultRemovedDuringARoundComesBackFromTheLibrary() = joinsAgain(duringARound = true)
    @Test fun syncGoesOnWithoutAVaultRemovedDuringARound() = goesOnWithout(duringARound = true)

    /** The phone joins the library's vault again, which has no records here yet. */
    private fun joinsAgain(duringARound: Boolean) = phoneTest {
        val (cloud, phone) = removeVault(duringARound)
        phone.disk.put(phone.storage.vaultFile, VaultFile.encode(TestVault.SHARED.document()))
        val next = phone.launch()
        next.sync.setEnabled(true)
        settle()
        next.sync.syncByHand()
        assertEquals(1, cloud.secrets(), "the secret was deleted for every device; ${next.state}")
        assertTrue("secret, edited there" in next.bodies, "${next.state}")
    }

    private fun goesOnWithout(duringARound: Boolean) = phoneTest {
        val (_, phone) = removeVault(duringARound)
        // There is nothing to unlock.
        assertFailsWith<VaultSession.Failure.NoKey> { phone.launch() }
        val next = phone.app
        next.sync.start()
        next.sync.setEnabled(true)
        settle()
        assertIs<SyncEngineState.WaitingForVault>(next.engineState, "${next.state}")
    }

    private suspend fun PhoneTest.removeVault(duringARound: Boolean): Pair<Cloud, Phone> {
        val cloud = Cloud()
        val phone = git(cloud, vault = TestVault.SHARED)
        val other = git(cloud, "bbbbbbb2", TestVault.SHARED)
        val app = phone.launchSynced()
        val secret = app.add("secret", isSecure = true)
        app.synced()
        val away = other.launchSynced()
        away.edit(secret, "secret, edited there")
        away.synced()

        // The same files under real threads, where the rest of the round and the user can meet.
        phone.kill()
        RealApp(phone).use { real ->
            real.open()
            if (duringARound) real.removeVaultDuringTheNextRound() else real.removeVaultAfterTheNextRound()
        }
        assertEquals(1, cloud.secrets())

        phone.kill()
        return cloud to phone
    }

    /** Can keep one block that is dispatched to it for a while. */
    private class HeldDispatcher(private val inner: CoroutineDispatcher) : CoroutineDispatcher() {
        private val mayHold = AtomicBoolean(false)
        val held = CompletableFuture<() -> Unit>()

        fun holdNext() = mayHold.set(true)
        fun release() = held.get()()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (mayHold.getAndSet(false)) held.complete { inner.dispatch(context, block) } else inner.dispatch(context, block)
        }
    }

    /** The app on the files of [phone], on real threads. */
    private class RealApp(private val phone: Phone) : AutoCloseable {
        private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        private val confined = Dispatchers.Default.limitedParallelism(1)
        private val rest = HeldDispatcher(Dispatchers.IO)
        private val storage = phone.storage
        private val disk = phone.disk
        private val keys = InMemoryVaultKeyStore().also { it.store(TestVault.SHARED.libraryKey, TestVault.SHARED.kid) }
        private val session = VaultSession(keys, FakeAuthenticator(), FakeClock(), keyStoreContext = EmptyCoroutineContext)
        private val selection = SelectionStore(storage, disk)
        private val metadata = ProjectionMetadata(storage, disk)
        private val changes: StoreChangeListener
        private val ledger = DeletionLedger().also { changes = StoreChangeListener(it) }
        private val vault = SecureSnippetStore(
            session, keys, storage, phone.name, selection.policy,
            SyncBookkeeping(storage, metadata, { phone.name }, disk) { selection.activeLocations }, disk, disk, phone.now,
        )
        private val store = LibraryStore(storage, scope, Dispatchers.IO, disk, now = phone.now)
        private val sync = SyncCoordinator(
            store, vault, session, storage, selection, metadata, ledger, changes, phone.backends, scope,
            SyncEngineDispatchers(confined, rest), disk, disk, phone.now,
        )

        suspend fun open() {
            vault.clock = HlcGenerator(phone.name) { AppleTime.hlcMillis(phone.now()) }
            store.syncDelegate = changes
            store.load { VaultRows(vault) }
            session.unlock(VaultAuthenticationReason.Reveal("a snippet")).fill(0)
        }

        suspend fun removeVaultAfterTheNextRound() {
            sync.start()
            assertEquals(SyncActionResult.Done, sync.syncByHand())
            assertEquals(SyncActionResult.Done, sync.setEnabled(false))
            vault.forgetEverything()
        }

        /**
         * [SyncCoordinator.setEnabled] saves the switch first and then waits for the round. The
         * vault is removed in between. The next step of the round takes its time, as on a slow phone.
         */
        suspend fun removeVaultDuringTheNextRound() {
            val isArmed = AtomicBoolean(true)
            disk.afterStep = { step ->
                if (step == "write:${storage.syncLibraryMetadataFile.name}" &&
                    vault.document!!.records.any { TestVault.SHARED.reveal(it) == "secret, edited there" } && isArmed.getAndSet(false)
                ) {
                    rest.holdNext()
                }
            }
            sync.start()
            rest.held.get(20, TimeUnit.SECONDS)
            val switchedOff = scope.async { sync.setEnabled(false) }
            try {
                withTimeout(10_000) { while (selection.current.isEnabled) delay(5) }
                // Whoever comes back in a moment succeeds; see below.
                assertFailsWith<SecureSnippetStore.Failure.ForgetWaitForSync> { vault.forgetEverything() }
                assertTrue(!switchedOff.isCompleted, "the round had ended")
            } finally {
                rest.release()
            }
            assertEquals(SyncActionResult.Done, switchedOff.await())
            vault.forgetEverything()
        }

        override fun close() {
            disk.afterStep = {}
            scope.cancel()
        }
    }

    /** The control for the next one: another device has replaced the keys, and this one follows while sync is on. */
    @Test fun aLibraryWithNewKeysIsFollowedWithSyncOn() = followsNewKeys(isSyncOn = true)

    /**
     * The same after the user has switched sync off. [SyncCoordinator.isGitActive] is false then, so
     * setup does not see that this is the library it was syncing, and takes the vault for a foreign
     * one. What the app offers for that is to remove the secure snippets, also those nobody else has.
     */
    @Test fun aLibraryWithNewKeysIsFollowedWithSyncOff() = followsNewKeys(isSyncOn = false)

    private fun followsNewKeys(isSyncOn: Boolean) = withGitFixture { fixture ->
        SetupDevice(fixture, "first").use { first ->
            SetupDevice(fixture, "second").use { second ->
                val code = first.create()
                first.switchToGit()
                first.addSecure("Server Password", "one secret")
                first.syncFully()
                second.join(code)
                second.switchToGit()
                val unsent = second.addSecure("Door Code", "another secret")
                val newCode = first.setup.rotateKeys().text

                second.sync.isGitActive = isSyncOn
                second.vault.policy.syncIsEnabled = isSyncOn
                second.join(newCode)
                assertEquals(first.vault.store.document!!.kid, second.vault.store.document!!.kid)
                assertEquals("another secret", second.secureContent(unsent))
            }
        }
    }

    /** Nobody has a library that makes vaults any more, and still no vault can be made here. */
    @Test fun aPhoneThatHasLeftGitCanHaveSecureSnippetsOfItsOwn() = phoneTest {
        val phone = git(Cloud())
        val app = phone.launchSynced()
        app.sync.setEnabled(false)
        assertTrue(app.sync.mayRemoveGit())
        phone.git.key = null
        app.sync.connectionsChanged()
        assertTrue(app.vault.prepareVaultCreationIfNeeded() != null)
    }

    // Lifecycle

    /** The app is left while a round is sending. The system is told that nothing is left to do. */
    @Test fun leavingTheAppDuringARoundWaitsForIt() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud, pacing = gitPace)
        val app = phone.launchSynced()
        app.add("one")
        val gate = CompletableDeferred<Unit>()
        phone.git.beforeCall = { if (it == "submit") gate.await() }
        val round = app.scope.async { app.sync.syncByHand() }
        settle()
        assertEquals(SyncEngineState.Syncing, app.engineState)
        val left = app.scope.async { app.sync.pushWaitingChange() }
        settle()
        val answeredEarly = left.isCompleted && left.await()
        gate.complete(Unit)
        round.await()
        assertTrue(!answeredEarly, "said that everything is sent while it was not")
    }

    /** A control: the vault was locked when the round began, and is opened while it sends. */
    @Test fun aVaultUnlockedDuringARoundIsUsedAtOnce() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud, vault = TestVault.SHARED)
        val other = git(cloud, "bbbbbbb2", TestVault.SHARED)
        val app = phone.launchSynced()
        app.unlock()
        val secret = app.add("secret", isSecure = true)
        app.synced()
        val away = other.launchSynced()
        away.unlock()
        away.edit(secret, "secret, edited there")
        away.synced()
        app.session.lock()
        app.add("ordinary")
        var isArmed = true
        phone.git.beforeCall = {
            if (it == "submit" && isArmed) {
                isArmed = false
                app.unlock()
                delay(100)
                assertEquals(SyncEngineState.Syncing, app.engineState)
            }
        }
        app.sync.syncByHand()
        settle()
        assertTrue(!isArmed)
        assertTrue("secret, edited there" in app.bodies, "${app.state}")
    }

    /** The provider signs in again under the same location, as an account does. */
    @Test fun aRenewedConnectionIsUsed() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        val expired = phone.git.transport
        phone.git.beforeCall = { if (phone.git.transport === expired) throw SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("expired")) }
        app.sync.syncByHand()
        assertIs<SyncEngineState.NeedsAuthentication>(app.engineState)
        app.sync.connectionsChanged()
        settle()
        assertTrue(phone.git.transport !== expired, "${app.state}")
        app.assertSynced()
    }

    /** The user agrees to a deletion, has to sign in before it can begin, and does. Only then is it carried out, after the same question. */
    @Test fun aDeletionIsAskedAboutAgainAfterSigningIn() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        val ids = (1..20).map { app.add("text $it") }
        app.sync.syncByHand()
        val away = git(cloud, "bbbbbbb2").launchSynced()
        // Without the user's mark, as if the other device had lost its library.
        away.store.syncDelegate = null
        ids.drop(2).forEach { away.delete(it) }
        away.sync.syncByHand()
        app.sync.syncByHand()
        assertEquals(SyncRecoveryAction.APPLY_REMOTE_DELETIONS, app.sync.status.value.recoveryAction)

        val expired = phone.git.transport
        phone.git.beforeCall = { if (phone.git.transport === expired) throw SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("expired")) }
        app.sync.performRecovery(SyncRecoveryAction.APPLY_REMOTE_DELETIONS)
        assertIs<SyncEngineState.NeedsAuthentication>(app.engineState)
        assertEquals(20, app.bodies.size)
        app.sync.connectionsChanged()
        settle()
        assertEquals(HaltReason.MASS_DELETION, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        assertEquals(20, app.bodies.size)
        val asked = ArrayList<SyncRecoveryAction>()
        while (asked.size < 5) {
            val action = app.sync.status.value.recoveryAction ?: break
            asked += action
            app.sync.performRecovery(action)
            settle()
        }
        assertEquals(1, asked.count { it == SyncRecoveryAction.APPLY_REMOTE_DELETIONS }, "$asked")
        assertEquals(setOf("text 1", "text 2"), app.bodies)
        app.assertSynced()
    }

    /** "It stays in sight although sync was switched off for it." */
    @Test fun aStopThatSwitchedSyncOffStaysInSight() = phoneTest {
        val cloud = Cloud().apply { account = 1 }
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.sync.setForeground(true)
        cloud.account = 2
        phone.disk.failing = { it == "write:state.json" }
        app.sync.syncByHand()
        settle()
        phone.disk.failing = { false }
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        app.sync.setForeground(false)
        app.sync.setForeground(true)
        settle()
        assertEquals(HaltReason.ACCOUNT_CHANGED, (app.engineState as? SyncEngineState.Halted)?.reason, "${app.state}")
    }

    /** A control: the user leaves the screen while setup is at work with sync stopped. */
    @Test fun aChangeOfTheConnectionCancelledAtWorkGivesSyncBack() = phoneTest {
        val app = git(Cloud()).launchSynced()
        // As from the screens: not on the coordinator's own dispatcher.
        val change = scope.backgroundScope.launch(StandardTestDispatcher(scope.testScheduler)) { app.sync.withSyncStopped { awaitCancellation() } }
        settle()
        assertEquals(null, app.engineState)
        change.cancel()
        settle()
        app.assertSynced()
    }

    // Reading the library

    /**
     * A control: the user makes a snippet secure between the reading of the files and their
     * projection. The projection must not carry the text the snippet had outside the vault.
     */
    @Test fun aSnippetMadeSecureWhileTheLibraryIsReadIsNotProjectedInPlainText() = phoneTest {
        val phone = git(Cloud(), vault = TestVault.SHARED)
        val app = phone.launch()
        val secret = app.add("secret")
        var isArmed = true
        val interrupted = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (!isArmed) return dispatcher.dispatch(context, block)
                isArmed = false
                app.scope.launch {
                    app.store.changeOnDisk(ChangeOrigin.LOCAL) { app.vault.promote(secret, notifyChange = false) }.value()
                    dispatcher.dispatch(context, block)
                }
            }
        }
        val bridge = StoreLibraryBridge(
            app.store, app.vault, phone.storage, app.metadata, app.ledger, phone.disk, phone.disk, interrupted,
        )
        val snapshot = bridge.snapshot(SyncBase.EMPTY)
        assertTrue(!isArmed)
        assertTrue(snapshot.envelopes.getValue(secret).secure)
    }

    // Selection

    /** The file is replaced and only its directory cannot be forced: the write lands and reports a failure. */
    @Test fun aSwitchThatWasNotSavedIsNotFinishedByTheNextLaunch() = phoneTest {
        val from = Cloud(1)
        val to = Cloud(2)
        val phone = phone { listOf(TestBackend(SyncProviderId.ICLOUD, from, it), TestBackend(SyncProviderId.GIT, to, it)) }
        val app = phone.launch()
        app.sync.switchTo(SyncProviderId.ICLOUD)
        app.add("private")
        app.synced()
        var isArmed = true
        phone.disk.afterStep = {
            if (isArmed && it == "write:selection.json") {
                isArmed = false
                throw IOException("the directory was not forced")
            }
        }
        assertEquals(SyncActionResult.NotSaved, app.sync.switchTo(SyncProviderId.GIT))
        phone.disk.afterStep = {}
        assertEquals(SyncProviderId.ICLOUD, app.selection.current.provider)
        val next = phone.launch()
        settle()
        assertEquals(SyncProviderId.ICLOUD, next.selection.current.provider)
        assertTrue(to.bodies().isEmpty(), "sent to a provider although the switch was refused")
    }

    // A library that is not there

    @Test fun aLibraryFileThatIsMissingAtLaunchIsNoDeletion() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        repeat(4) { app.add("text $it") }
        app.synced()
        phone.kill()
        phone.disk.remove(phone.storage.snippetsFile)
        phone.launch()
        settle()
        assertEquals(4, cloud.bodies().size, "${phone.app.state}")
    }

    /** What the user decides about it: the file comes back, or the library is fetched again. */
    @Test fun aMissingLibraryFileWaitsForTheUser() {
        for (isPutBack in listOf(true, false)) phoneTest {
            val cloud = Cloud()
            val phone = git(cloud)
            val app = phone.launchSynced()
            repeat(4) { app.add("text $it") }
            app.synced()
            app.add("never sent")
            phone.kill()
            val library = phone.disk.bytes(phone.storage.snippetsFile)!!
            phone.disk.remove(phone.storage.snippetsFile)
            val next = phone.launch().let { phone.launch() }
            settle()
            assertEquals(LibraryPhase.QUARANTINED, next.store.state.value.phase)
            assertEquals(SyncRecoveryAction.CHECK_AGAIN, next.sync.status.value.recoveryAction)
            fun assertSaysMissing() {
                assertTrue(next.store.state.value.isMissing)
                assertEquals(LibraryQuarantine.MISSING_CODE, (next.engineState as SyncEngineState.Halted).detail.code)
            }
            assertSaysMissing()
            assertEquals(SyncActionResult.NotSynced, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "there is no library yet")
            assertSaysMissing()
            if (isPutBack) phone.disk.put(phone.storage.snippetsFile, library) else next.store.replaceQuarantinedLibrary(emptyList()).value()
            assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "${next.state}")
            val all = (0..3).mapTo(HashSet()) { "text $it" }
            assertTrue(next.bodies.containsAll(all) && cloud.bodies().containsAll(all), "${next.bodies}")
            if (isPutBack) assertTrue("never sent" in next.bodies)
        }
    }

    /** Nothing here was ever written, and there is nothing to ask about. */
    @Test fun aNewInstallWithoutALibraryFileStartsEmptyAndFetches() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        phone.launchSynced()
        val away = git(cloud, "bbbbbbb2").launchSynced()
        assertEquals(null, phone.disk.bytes(phone.storage.snippetsFile), "an empty library has no file")
        away.add("from there")
        away.synced()
        val next = phone.launch()
        settle()
        assertEquals(LibraryPhase.READY, next.store.state.value.phase)
        assertEquals(setOf("from there"), next.bodies)
    }

    /** A restored library that lacks something; the files of the provider that is not in use are damaged as well. */
    @Test fun repairingAnUnusedProviderWithoutItsBaseDeletesNothing() = repairsAnUnusedProvider("base.json")

    /** The base is whole here, so what the restored library lacks counts as deleted. */
    @Test fun repairingAnUnusedProviderWithoutItsJournalDeletesNothing() = repairsAnUnusedProvider("journal.json")

    private fun repairsAnUnusedProvider(damage: String) {
        for (isRemoved in listOf(false, true)) phoneTest {
            val from = Cloud(1)
            val phone = phone { listOf(TestBackend(SyncProviderId.ICLOUD, from, it), TestBackend(SyncProviderId.GIT, Cloud(2), it)) }
            val app = phone.launch()
            app.sync.switchTo(SyncProviderId.ICLOUD)
            app.add("one")
            app.add("two")
            app.synced()
            val old = File(phone.storage.protocolLocations(phone.backends.filterIsInstance<TestBackend>().first().key!!)!!.folder, damage)
            app.sync.setEnabled(false)
            val complete = phone.disk.bytes(phone.storage.snippetsFile)!!
            phone.kill()
            if (isRemoved) phone.disk.remove(old) else phone.disk.put(old, "damaged".toByteArray())
            phone.disk.put(phone.storage.snippetsFile, "damaged".toByteArray())
            val next = phone.launch()
            settle()
            phone.disk.put(
                phone.storage.snippetsFile,
                SnippetLibraryCodec.encode(SnippetLibraryCodec.decode(complete).filter { it.content == "one" }),
            )
            assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN))
            next.sync.setEnabled(true)
            settle()
            assertEquals(SyncRunState.CannotStart(SyncStartIssue.CHECKPOINT_UNREADABLE), next.state)
            next.sync.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT)
            assertEquals(setOf("one", "two"), from.bodies(), "$damage removed: $isRemoved, ${next.state}")
            assertEquals(setOf("one", "two"), next.bodies, "$damage removed: $isRemoved, ${next.state}")
        }
    }
}
