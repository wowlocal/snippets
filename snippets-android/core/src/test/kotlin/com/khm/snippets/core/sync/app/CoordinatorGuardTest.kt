package com.khm.snippets.core.sync.app

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.LibraryProjection
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.state.SyncStateCodec
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.sync.engine.RemoteBatch
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.SecureSnippetStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Test
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the bridge, the selection and the coordinator guard against. Each of these once broke without a test noticing. */
class CoordinatorGuardTest {

    private fun PhoneTest.git(cloud: Cloud, name: String = "aaaaaaa1", vault: TestVault? = null, pacing: SyncRoundPacing? = null) =
        phone(name, vault) { listOf(TestBackend(SyncProviderId.GIT, cloud, it, pacing), TestBackend(SyncProviderId.ICLOUD, Cloud(2), it)) }

    private fun Phone.backend(id: SyncProviderId) = backends.filterIsInstance<TestBackend>().first { it.id == id }
    private val Phone.git get() = backend(SyncProviderId.GIT)

    private suspend fun Phone.launchSynced(): Phone.App = launch().also { app ->
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
        app.assertSynced()
    }

    private suspend fun Phone.App.synced() = assertEquals(SyncActionResult.Done, sync.syncByHand(), "$state")

    private fun Cloud.live() = held().filterValues { !it.deleted }

    // The bridge

    /**
     * Another device keeps both versions of a secret and has made the losing one ordinary. The vault
     * gets the receipt for that copy. If the process died with the receipt on disk and the copy
     * not, the copy would look deleted by the user, for every device.
     */
    @Test fun anOrdinaryConflictCopyIsOnDiskBeforeItsReceipt() = phoneTest {
        val app = git(Cloud(), vault = TestVault.SHARED).launch()
        val bridge = StoreLibraryBridge(app.store, app.vault, app.storage, app.metadata, app.ledger, app.disk, app.disk, dispatcher)
        val conflict = SecureConflict()
        val evidence = bridge.prepareConflictCopyEvidence(listOf(conflict.survivor))
        val copyId = evidence.single().id
        val copy = MergeFixtures.plainEnvelope(
            copyId, 900, "bbbbbbb2", "made ordinary",
            x = mapOf(
                ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY to
                    ConflictCopies.conflictCopyProvenance(conflict.survivor.id, conflict.variant.fingerprint),
            ),
        )
        val reading = bridge.snapshot(SyncBase.EMPTY)
        val onDisk = ArrayList<Set<UUID>>()
        app.disk.afterStep = { step ->
            if (step == "write:vault.json") {
                onDisk.add(app.disk.bytes(app.storage.snippetsFile)?.let(SnippetLibraryCodec::decode).orEmpty().mapTo(HashSet()) { it.id })
            }
        }
        val outcome = bridge.applyRemote(
            RemoteBatch(
                listOf(conflict.survivor, copy), listOf(conflict.survivor.id, copyId).associateWith(reading::primaryState),
                preparedConflictCopyEvidence = evidence,
            ),
        )
        assertTrue(outcome.isComplete, "$outcome")
        assertEquals(setOf(copyId), app.vault.document!!.localConflictInstallReceipts!!.keys)
        assertEquals(listOf(setOf(copyId)), onDisk)
    }

    /** Another device has made a secret ordinary and changed it, and this one dies while it files that. */
    @Test fun aSecretMadeOrdinaryElsewhereSurvivesADeathAnywhere() {
        var step = 0
        var isOver = false
        while (!isOver) {
            step += 1
            phoneTest {
                val cloud = Cloud()
                val phone = git(cloud, vault = TestVault.SHARED)
                val app = phone.launchSynced()
                val id = app.add("old", isSecure = true)
                app.synced()
                val away = git(cloud, "bbbbbbb2", TestVault.SHARED).launchSynced()
                away.move(id, isSecure = false)
                away.edit(id, "new")
                away.synced()
                phone.disk.log.clear()
                phone.disk.dieAt(step, after = true)
                try {
                    app.sync.syncByHand()
                } catch (_: ProcessDeath) {
                    // The next launch is what counts.
                }
                settle()
                isOver = !phone.disk.hasDied
                val point = "step $step ${phone.disk.log.takeLast(3)}"
                val next = phone.launch(starts = false)
                // With both files written it is the new one. Before, the old one is as good: it is fetched again.
                assertTrue(next.texts[id] in setOf("old" to true, "new" to false), "$point: ${next.texts}")
                next.sync.start()
                next.synced()
                assertEquals(mapOf(id to ("new" to false)), next.texts, point)
                assertFalse(cloud.live().getValue(id).secure, point)
            }
        }
        assertTrue(step > 5, "only $step steps")
    }

    /** The iCloud transport tells its events that the sign-in is refused, in every round again. */
    @Test fun aRefusedSignInIsNotTriedAgainAndAgain() = phoneTest {
        val phone = git(Cloud())
        val app = phone.launchSynced()
        val backend = phone.backend(SyncProviderId.GIT)
        var refusals = 0
        backend.beforeCall = {
            refusals += 1
            if (refusals < 50) backend.transport.notify(SyncTransportEvent.AuthenticationRequired)
            throw SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("signed_out"))
        }
        app.add("text")
        assertEquals(SyncActionResult.NotSynced, app.sync.syncByHand())
        assertEquals<Any>(SyncRunState.Engine(SyncEngineState.NeedsAuthentication("signed_out")), app.sync.status.value.state)
        settle()
        assertEquals(1, refusals)
        // Also when only the transport knows it.
        backend.beforeCall = {}
        assertEquals(SyncActionResult.Done, app.sync.syncByHand())
        val before = backend.transport.fetches
        backend.transport.notify(SyncTransportEvent.AuthenticationRequired)
        settle()
        assertTrue(backend.transport.fetches > before)
    }

    /**
     * A reading names a snippet or its deletion, whenever the user deletes it: neither would be a
     * snippet lost without a reason, both a deletion of something that is still there.
     */
    @Test fun aReadingAlwaysExplainsWhatIsMissing() {
        val seen = HashSet<Boolean>()
        for (steps in 0..40) for (isDeletedFirst in listOf(true, false)) phoneTest {
            // Another one than the store's, or going there would leave no gap for the user.
            val elsewhere = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) = dispatcher.dispatch(context, block)
            }
            val app = git(Cloud()).launch()
            val kept = app.add("kept")
            val id = app.add("deleted")
            val bridge = StoreLibraryBridge(app.store, app.vault, app.storage, app.metadata, app.ledger, app.disk, app.disk, elsewhere)
            suspend fun late(action: suspend () -> Unit) {
                repeat(steps) { yield() }
                action()
            }
            // From there too, as the engine does.
            val reading = app.scope.async(elsewhere) { if (isDeletedFirst) late {}; bridge.snapshot(SyncBase.EMPTY) }
            app.scope.launch { if (!isDeletedFirst) late {}; app.store.delete(id) }
            val snapshot = reading.await()
            val isThere = snapshot.envelopes[id]?.deleted == false
            assertEquals(!isThere, id in snapshot.userDeletions.orEmpty(), "steps $steps first $isDeletedFirst")
            assertEquals(false, snapshot.envelopes[kept]?.deleted)
            seen.add(isThere)
        }
        assertEquals(setOf(true, false), seen, "the deletion never met the reading")
    }

    /** The file is gone under the running app. Nobody deleted the secrets, and no other device may think so. */
    @Test fun aVaultFileThatVanishesStopsSyncAndDeletesNothing() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud, vault = TestVault.SHARED)
        val app = phone.launchSynced()
        val secret = app.add("secret", isSecure = true)
        app.add("ordinary")
        app.synced()
        val file = phone.disk.bytes(phone.storage.vaultFile)!!
        phone.disk.remove(phone.storage.vaultFile)
        val away = git(cloud, "bbbbbbb2", TestVault.SHARED).launchSynced()
        away.add("from there")
        away.synced()
        assertEquals(SyncActionResult.NotSynced, app.sync.syncByHand())
        assertEquals(HaltReason.VAULT_UNREADABLE, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        assertTrue(cloud.live().getValue(secret).secure)
        assertNull(phone.disk.bytes(phone.storage.vaultFile), "nothing is made up in its place")

        phone.disk.put(phone.storage.vaultFile, file)
        assertEquals(SyncActionResult.Done, app.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "${app.state}")
        assertEquals(setOf("secret", "ordinary", "from there"), app.bodies)
        assertTrue(cloud.live().getValue(secret).secure)
    }

    // The coordinator

    /** Another engine answered the stop, with a connection of its own: this one's knows nothing of that. */
    @Test fun aStopThatWasAnsweredElsewhereOpensANewConnection() = phoneTest {
        val cloud = Cloud().apply { account = 1 }
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.synced()
        cloud.account = 2
        app.sync.syncByHand()
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(app.engineState).reason)
        val before = phone.git.transport
        cloud.account = 1
        val state = SyncStateCodec.decode(phone.disk.bytes(phone.storage.syncStateFile)!!)
        phone.disk.put(phone.storage.syncStateFile, SyncStateCodec.encode(state.copy(halt = null)))
        app.sync.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        settle()
        assertTrue(phone.git.transport !== before, "${app.state}")
        assertEquals(1, phone.connections.live)
        app.assertSynced()
    }

    /** What sync itself files is no change of the user: it would answer every round with another one. */
    @Test fun whatARoundFetchesStartsNoOther() = phoneTest {
        for (pacing in listOf(null, SyncRoundPacing(30.0, 120.0, 120.0))) {
            val cloud = Cloud()
            val app = git(cloud, pacing = pacing).launchSynced()
            val away = git(cloud, "bbbbbbb2", pacing = pacing).launchSynced()
            away.add("from there")
            away.synced()
            app.synced()
            assertEquals(setOf("from there"), app.bodies)
            val transport = (app.backends.first() as TestBackend).transport
            val fetches = transport.fetches
            wait(40.0)
            assertEquals(fetches, transport.fetches)
            // The control: the user's own change does start one.
            app.add("from here")
            wait(40.0)
            assertEquals(fetches + 1, transport.fetches)
        }
    }

    /**
     * A round that cannot be interrupted holds the old engine open. The other provider waits: two
     * engines would file the same library.
     */
    @Test fun theNextProviderWaitsForTheOldEngine() = phoneTest {
        val phone = git(Cloud())
        val app = phone.launchSynced()
        app.add("one")
        val gate = CompletableDeferred<Unit>()
        phone.git.beforeCall = { if (it == "submit") withContext(NonCancellable) { gate.await() } }
        app.scope.launch { app.sync.syncByHand() }
        settle()
        assertEquals(SyncEngineState.Syncing, app.engineState)
        val location = phone.git.key
        assertEquals(SyncActionResult.Busy, app.sync.switchTo(SyncProviderId.ICLOUD))
        assertEquals(SyncProviderId.GIT, app.selection.current.provider)
        assertEquals(SyncActionResult.Done, app.sync.setEnabled(false))
        // Off, and still at work: nothing that needs it to be over may begin.
        assertTrue(app.sync.isGitActive)
        assertFalse(app.sync.mayRemoveGit())
        assertFailsWith<SecureSnippetStore.Failure.ForgetWaitForSync> { app.vault.forgetEverything() }
        // Who wants to take its key or session away waits for the end.
        val stopped = app.scope.launch { app.sync.awaitStopped() }
        wait(3_600.0)
        assertFalse(stopped.isCompleted)
        app.sync.setEnabled(true)
        assertNull((app.state as? SyncRunState.Engine)?.state, "no second engine: ${app.state}")
        assertEquals(1, phone.connections.live)

        gate.complete(Unit)
        phone.git.beforeCall = {}
        settle()
        assertTrue(stopped.isCompleted)
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.ICLOUD), "${app.state}")
        assertEquals(location, phone.git.key)
        assertEquals(1, phone.connections.live)
        app.sync.setEnabled(false)
        assertFalse(app.sync.isGitActive)
        assertNotNull(app.selection.activity.holdOff()).close()
    }

    // The provider that is left

    /** Without the key only the library can open the vault here again, so it stays the one it belongs to. */
    @Test fun aVaultThatStillNeedsTheLibraryKeepsItsProvider() = phoneTest {
        val phone = git(Cloud(), vault = TestVault.SHARED)
        val app = phone.launchSynced()
        app.add("secret", isSecure = true)
        app.synced()
        app.sync.setEnabled(false)
        val key = phone.git.key
        phone.git.key = null
        val held = phone.vaultKeys.load(TestVault.SHARED.kid)
        phone.vaultKeys.delete(TestVault.SHARED.kid)
        app.sync.connectionsChanged()
        assertEquals(SyncProviderId.GIT, app.selection.current.provider)
        assertTrue(app.selection.policy.libraryOwnsVault)

        phone.vaultKeys.store(held, TestVault.SHARED.kid)
        app.sync.connectionsChanged()
        assertNull(app.selection.current.provider)
        assertFalse(app.selection.policy.libraryOwnsVault)
        assertEquals(setOf("secret"), app.bodies)

        // The way back is the usual one, and nothing was forgotten.
        phone.git.key = key
        assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
        assertEquals(setOf("secret"), app.bodies)
    }

    /** The sync files name secrets of a vault that is not here: one made now would be a second one beside it. */
    @Test fun aVanishedVaultKeepsTheProviderItBelongsTo() = phoneTest {
        val phone = git(Cloud(), vault = TestVault.SHARED)
        val app = phone.launchSynced()
        app.add("secret", isSecure = true)
        app.synced()
        app.sync.setEnabled(false)
        phone.git.key = null
        phone.kill()
        phone.disk.remove(phone.storage.vaultFile)
        val next = phone.launch(unlocks = false)
        settle()
        assertEquals(SyncProviderId.GIT, next.selection.current.provider)
        assertTrue(next.selection.policy.libraryOwnsVault)
    }

    // The stop that could not be saved

    /** Nothing but the user goes past it: not the app coming back, not a new connection, not the next launch. */
    @Test fun anUnsavedStopStaysAStop() = phoneTest {
        val cloud = Cloud().apply { account = 1 }
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.synced()
        cloud.account = 2
        phone.disk.failing = { it == "write:state.json" || it == "write:selection.json" }
        app.sync.syncByHand()
        settle()
        // Whoever starts now would go on with the account that nobody has reviewed.
        val opened = phone.connections.opened
        app.sync.setForeground(false)
        app.sync.setForeground(true)
        app.sync.connectionsChanged()
        app.sync.checkForChanges()
        assertTrue(app.sync.pushWaitingChange(), "a stop of the user's is no reason to try again")
        settle()
        assertEquals(opened, phone.connections.opened)
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(app.engineState).reason)

        // The disk has room again, and nobody has to do anything for it.
        phone.disk.failing = { false }
        wait(61.0)
        val next = phone.launch()
        settle()
        assertFalse(next.selection.current.isEnabled)
        assertEquals(HaltReason.ACCOUNT_CHANGED, assertIs<SyncEngineState.Halted>(next.engineState).reason)
        assertEquals(opened, phone.connections.opened)

        // The user turns sync on again and gets the review.
        next.sync.setEnabled(true)
        settle()
        assertEquals(SyncRecoveryAction.USE_CURRENT_ACCOUNT, next.sync.status.value.recoveryAction, "${next.state}")
        assertNull(next.selection.current.switchedOffBy)
    }

    /** A write may fail and be on disk all the same. When it cannot be taken back, it counts: the next launch reads it. */
    @Test fun aSwitchThatCannotBeTakenBackIsMade() = phoneTest {
        val phone = git(Cloud())
        val app = phone.launchSynced()
        app.sync.setEnabled(false)
        var writes = 0
        phone.disk.failing = { it == "write:selection.json" && ++writes > 1 }
        phone.disk.afterStep = { if (it == "write:selection.json") throw IOException("the directory was not forced") }
        assertEquals(SyncActionResult.Done, app.sync.setEnabled(true))
        phone.disk.failing = { false }
        phone.disk.afterStep = {}
        settle()
        assertEquals(2, writes)
        assertTrue(app.selection.current.isEnabled)
        app.assertSynced()
        assertEquals(app.selection.current, SelectionStore(phone.storage, phone.disk).current)
    }

    // The marks of the user's deletions

    /** A mark that stayed would vouch for a deletion of the same snippet that nobody asked for. */
    @Test fun aDeletionThatIsInTheJournalIsNoLongerPending() = phoneTest {
        val cloud = Cloud()
        val app = git(cloud).launchSynced()
        val id = app.add("one")
        app.synced()
        app.delete(id)
        assertEquals(setOf(id), app.ledger.pending)
        app.synced()
        assertEquals(emptySet(), app.ledger.pending)
        assertEquals(emptySet(), cloud.live().keys)
    }

    // Leaving the app

    /** Nothing waits, and the round that runs brings something: the system may not end the app yet. */
    @Test fun leavingTheAppWaitsForARoundThatOnlyFetches() = phoneTest {
        val phone = git(Cloud())
        val app = phone.launchSynced()
        val gate = CompletableDeferred<Unit>()
        phone.git.beforeCall = { if (it == "fetch") gate.await() }
        app.scope.launch { app.sync.syncByHand() }
        settle()
        val left = app.scope.async { app.sync.pushWaitingChange() }
        settle()
        assertFalse(left.isCompleted)
        gate.complete(Unit)
        assertTrue(left.await())
    }

    /** What is typed while a round fetches is left for the one after it. */
    @Test fun leavingTheAppSendsWhatARoundLeftForTheNext() = sendsTheRest { assertTrue(it.sync.pushWaitingChange()) }

    /** Setup replaces the keys of a library only when this says that nothing of this device is missing in it. */
    @Test fun setupIsNotToldThatEverythingIsSentTooEarly() =
        sendsTheRest { assertEquals(GitSyncRoundResult.SYNCED, it.sync.syncNow()) }

    private fun sendsTheRest(finish: suspend (Phone.App) -> Unit) = phoneTest {
        val clouds = listOf(Cloud(1), Cloud(2))
        fun phoneOf(name: String) = phone(name, TestVault.SHARED) {
            listOf(TestBackend(SyncProviderId.GIT, clouds[0], it), TestBackend(SyncProviderId.ICLOUD, clouds[1], it))
        }
        val phone = phoneOf("bbbbbbb2")
        val app = phone.launchSynced()
        val id = app.add("before", isSecure = true)
        app.synced()
        val away = phoneOf("aaaaaaa1").launchSynced()
        app.edit(id, "after")
        away.sync.switchTo(SyncProviderId.ICLOUD)
        app.sync.switchTo(SyncProviderId.ICLOUD)
        val sealed = { TestVault.SHARED.reveal(LibraryProjection.vaultRecord(clouds[1].live().getValue(id))!!) }
        // The losing side of a conflict is sent first, and the winner only by the round after that.
        assertEquals("after", sealed(), "the switch follows it to its end")

        app.edit(id, "sent by the first round")
        var fetches = 0
        phone.backends.filterIsInstance<TestBackend>().single { it.id == SyncProviderId.ICLOUD }.beforeCall = { call ->
            if (call == "fetch" && ++fetches == 1) {
                assertEquals("sent by the first round", sealed())
                app.edit(id, "typed meanwhile")
            }
        }
        finish(app)
        assertEquals("typed meanwhile", sealed())
        assertTrue(phone.isJournalEmpty)
    }

    /** Locking the vault comes right before removing it, and must not be what the removal is refused for. */
    @Test fun lookingAfterTheProviderIsNoWorkOfSync() = phoneTest {
        val phone = git(Cloud(), vault = TestVault.SHARED)
        val app = phone.launchSynced()
        app.unlock()
        app.sync.setEnabled(false)
        settle()
        var looks = 0
        phone.git.before = {
            looks += 1
            assertNotNull(app.selection.activity.holdOff(), "$it counts as work").close()
        }
        app.session.lock()
        settle()
        phone.git.before = {}
        assertTrue(looks > 0)
        app.vault.forgetEverything()
    }

    // Records that cannot be sent

    /** It stays here for as long as the user leaves it so. No try in the background and no further round changes that. */
    @Test fun aSnippetTooLargeToSendIsNamedAndHoldsNothingElseUp() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        val large = app.add("x".repeat(700_000), name = "Large")
        app.add("small")
        assertTrue(app.sync.pushWaitingChange())
        assertEquals(setOf("small"), cloud.bodies())
        app.assertSynced()
        assertEquals(mapOf(large to SyncHoldReason.RECORD_TOO_LARGE), app.sync.status.value.heldRecords)
        val rounds = phone.git.transport.fetches
        assertTrue(app.sync.pushWaitingChange())
        assertEquals(rounds, phone.git.transport.fetches, "there is nothing to leave for")

        // Setup may not take this for everything, and is told what it is about.
        assertEquals(GitSyncRoundResult.HELD_BACK, app.sync.syncNow())
        assertEquals(setOf(large), app.sync.heldRecords.keys)

        app.edit(large, "short")
        assertTrue(app.sync.pushWaitingChange())
        assertEquals(setOf("small", "short"), cloud.bodies())
        assertEquals(GitSyncRoundResult.SYNCED, app.sync.syncNow())
        assertEquals(emptyMap(), app.sync.status.value.heldRecords)
    }

    // A restored library and the providers that could not hear of it

    /**
     * The files of a provider cannot be read while the library is restored from an older copy, and
     * can be again later, as after an update of the app. They still say that "two" was here.
     */
    @Test fun aProviderThatCanBeReadAgainTakesTheRestoredLibraryForNoDeletion() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.add("two")
        app.synced()
        app.sync.setEnabled(false)
        val base = phone.provider.baseFile
        val readable = phone.disk.bytes(base)!!
        phone.kill()
        phone.disk.put(base, """{"schemaVersion":99}""".toByteArray())
        val restored = phone.restoreOnly("one")
        phone.disk.put(base, readable)
        restored.sync.setEnabled(true)
        settle()
        restored.synced()
        assertEquals(setOf("one", "two"), cloud.bodies())
        assertEquals(setOf("one", "two"), restored.bodies)
    }

    /** Once the repair is done, what the user deletes is deleted again, also when the app starts in between. */
    @Test fun aRepairedProviderBelievesTheNextDeletion() = phoneTest {
        val cloud = Cloud()
        val phone = git(cloud)
        val app = phone.launchSynced()
        app.add("one")
        app.add("two")
        app.synced()
        app.sync.setEnabled(false)
        phone.kill()
        phone.disk.put(phone.provider.journalFile, "damaged".toByteArray())
        val restored = phone.restoreOnly("one")
        restored.sync.setEnabled(true)
        settle()
        assertEquals(SyncActionResult.Done, restored.sync.performRecovery(SyncRecoveryAction.REPAIR_CHECKPOINT), "${restored.state}")
        assertEquals(setOf("one", "two"), restored.bodies)
        restored.sync.setEnabled(false)
        restored.delete(restored.store.state.value.ordinary.single { it.content == "two" }.id)
        val next = phone.launch()
        next.sync.setEnabled(true)
        settle()
        next.synced()
        assertEquals(setOf("one"), cloud.bodies())
        assertEquals(setOf("one"), next.bodies)
    }

    private val Phone.provider get() = storage.protocolLocations(git.key!!)!!

    /** The library is damaged, and the user accepts a copy that holds [body] alone. */
    private suspend fun Phone.restoreOnly(body: String): Phone.App {
        val complete = SnippetLibraryCodec.decode(disk.bytes(storage.snippetsFile)!!)
        disk.put(storage.snippetsFile, "damaged".toByteArray())
        val next = launch()
        disk.put(storage.snippetsFile, SnippetLibraryCodec.encode(complete.filter { it.content == body }))
        assertEquals(SyncActionResult.Done, next.sync.performRecovery(SyncRecoveryAction.CHECK_AGAIN), "${next.state}")
        return next
    }

    // A library file that is missing

    /** Either file proves that there were snippets. */
    @Test fun anySyncFileRemembersThatThereWasALibrary() = phoneTest {
        val phone = git(Cloud())
        val app = phone.launchSynced()
        app.add("one")
        app.synced()
        phone.kill()
        phone.disk.remove(phone.storage.snippetsFile)
        phone.disk.remove(phone.storage.syncLibraryMetadataFile)
        val next = phone.launch()
        settle()
        assertEquals(LibraryPhase.QUARANTINED, next.store.state.value.phase)
    }
}
