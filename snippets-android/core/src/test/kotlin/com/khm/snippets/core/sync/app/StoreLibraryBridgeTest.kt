package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.projection.LibrarySyncFailure.Problem
import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.StateSandbox
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateCodec
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.StoreFixture
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.RemoteBatch
import com.khm.snippets.core.sync.engine.envelope
import com.khm.snippets.core.sync.engine.tombstone
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.FakeClock
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.MutablePolicy
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultSession
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The bridge over the real store and vault, with real files and their real writer. */
class StoreLibraryBridgeTest {
    private val a = UUID.fromString("10000000-0000-4000-8000-00000000000a")
    private val b = UUID.fromString("20000000-0000-4000-8000-00000000000b")

    private class Device(private val sandbox: StateSandbox, snippets: List<Snippet>, private val vaultOnDisk: TestVault?) {
        val locations = sandbox.locations
        val keys = InMemoryVaultKeyStore()
        val origins = ArrayList<ChangeOrigin>()

        // What is there when the app starts: the vault is read as soon as its store is made.
        init {
            locations.syncStateFile.writeBytes(SyncStateCodec.encode(SyncState.fresh(NAME)))
            if (snippets.isNotEmpty()) locations.snippetsFile.writeBytes(SnippetLibraryCodec.encode(snippets))
            if (vaultOnDisk != null) {
                locations.vaultFile.writeBytes(VaultFile.encode(vaultOnDisk.document()))
                keys.store(vaultOnDisk.libraryKey, vaultOnDisk.kid)
            }
        }

        val ledger = DeletionLedger()
        val metadata = ProjectionMetadata(locations)
        val session = VaultSession(keys, FakeAuthenticator(), FakeClock(), keyStoreContext = EmptyCoroutineContext)
        val policy = MutablePolicy(libraryOwnsVault = true, syncIsEnabled = true)
        val provider = locations.protocolLocations("0123456789abcdef0123456789abcdef")!!
        val vault = SecureSnippetStore(session, keys, locations, NAME, policy, SyncBookkeeping(locations, metadata, { NAME }) { provider }, now = AppleTime::now)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = LibraryStore(locations, scope, timing = StoreFixture.PATIENT, now = AppleTime::now)
        val bridge = StoreLibraryBridge(store, vault, locations, metadata, ledger)

        suspend fun open() {
            vault.clock = HlcGenerator(NAME) { AppleTime.hlcMillis(AppleTime.now()) }
            store.syncDelegate = StoreChangeListener(ledger, origins::add)
            store.load { VaultRows(vault) }
            if (vaultOnDisk != null) unlock()
            origins.clear()
        }

        suspend fun unlock() = session.unlock(VaultAuthenticationReason.Reveal("a snippet")).fill(0)

        suspend fun snapshot() = bridge.snapshot(SyncBase.EMPTY)

        /** Files [envelopes] as a round does that read the library just now. */
        suspend fun apply(vararg envelopes: SyncEnvelope) = snapshot().let { reading ->
            bridge.applyRemote(RemoteBatch(envelopes.toList(), envelopes.associate { it.id to reading.primaryState(it.id) }))
        }

        val shown: Map<UUID, String> get() = store.state.value.ordinary.associate { it.id to it.content }
        val onDisk: Map<UUID, String>
            get() = SnippetLibraryCodec.decode(locations.snippetsFile.readBytes()).associate { it.id to it.content }

        /** Every file below the root, byte for byte. */
        fun files(): Map<String, List<Byte>> = locations.snippetsFile.parentFile.walkTopDown().filter(File::isFile)
            .filter { !it.name.endsWith(".lock") }.associate { it.path to it.readBytes().toList() }

        fun close() {
            scope.cancel()
            sandbox.destroy()
        }
    }

    private fun device(
        vararg snippets: Pair<UUID, String>,
        vault: TestVault? = TestVault.SHARED,
        test: suspend Device.() -> Unit,
    ) = runBlocking {
        val library = snippets.map { (id, body) -> Snippet(id, body, "", body, createdAt = 810_000_000.0, updatedAt = 810_000_000.0) }
        val device = Device(StateSandbox("bridge"), library, vault)
        try {
            device.open()
            device.test()
        } finally {
            device.close()
        }
    }

    // Applying

    @Test fun aRemoteChangeIsShownSavedAndNoEditOfTheUser() = device(a to "here") {
        val remote = envelope(b, "there", content = "from there")
        assertEquals(listOf(b), apply(remote).changedIds)
        assertEquals(mapOf(a to "here", b to "from there"), shown)
        assertEquals(shown, onDisk)
        assertEquals(setOf(ChangeOrigin.REMOTE_SYNC), origins.toSet())
        // The sidecar knows whose version this is, so the next reading is no new edit of it.
        assertEquals(remote.envelopeHash(), metadata.load()!!.envelopes.getValue(b).envelopeHash())
        assertEquals(remote.hlc, snapshot().envelopes.getValue(b).hlc)
        assertEquals(emptySet(), snapshot().userDeletions)
    }

    @Test fun textThatIsNotSavedYetIsNeverReplaced() = device(a to "old") {
        val reading = snapshot()
        store.update(a, SnippetChanges(content = "typed")).value()
        assertEquals("old", onDisk[a], "typing has not reached the file")
        val outcome = bridge.applyRemote(
            RemoteBatch(listOf(envelope(a, "a", content = "from there", ms = 2_000_000_000_000)), mapOf(a to reading.primaryState(a))),
        )
        assertEquals(listOf(a), outcome.retryIds)
        assertEquals(emptyList(), outcome.changedIds)
        assertEquals("typed", shown[a])
        assertEquals("typed", snapshot().envelopes.getValue(a).fields!!.content.toString(Charsets.UTF_8))
    }

    @Test fun aDeletionFromElsewhereIsNotMarkedAsTheUsers() = device(a to "here", b to "too") {
        store.delete(b).value()
        assertEquals(setOf(b), snapshot().userDeletions)
        apply(tombstone(a, ms = 2_000_000_000_000, device = "bbbbbbb2"))
        assertEquals(emptyMap(), shown)
        assertEquals(setOf(b), snapshot().userDeletions)
    }

    /** What the user deletes after the library was read is no part of that reading. */
    @Test fun aReadingComesWithTheDeletionsThatMadeIt() = device(a to "one", b to "two") {
        val before = snapshot()
        val token = store.delete(a).value().undo!!
        assertEquals(emptySet(), before.userDeletions)
        assertEquals(setOf(a), snapshot().userDeletions)
        assertEquals(PrimaryState.Absent, snapshot().primaryState(a))
        store.restore(token).value()
        assertEquals(emptySet(), snapshot().userDeletions)
    }

    // The vault

    @Test fun sealedTextIsFiledWithoutTheKey() = device {
        session.lock()
        val remote = TestVault.SHARED.envelope(a, "a secret", 2_000, "bbbbbbb2")
        assertEquals(listOf(a), apply(remote).changedIds)
        assertEquals("a secret", TestVault.SHARED.reveal(vault.document!!.record(a)!!))
        assertEquals(vault.document, VaultFile.decode(locations.vaultFile.readBytes()))
        assertTrue(locations.snippetsFile.let { !it.exists() || "a secret" !in it.readText() })
    }

    @Test fun lookingAtRemoteRecordsChangesNothingAndTellsTheVaultsApart() {
        val conflict = SecureConflict()
        val stranger = TestVault.RIVAL.envelope(b, "theirs", 2_000, "bbbbbbb2")
        val plain = envelope(a, "plain")
        val records = listOf(conflict.survivor, stranger, plain)
        fun looks(vault: TestVault?, isLocked: Boolean, applicable: Set<UUID>, deferred: Set<UUID>, incompatible: Set<UUID>) =
            device(vault = vault) {
                if (isLocked) session.lock()
                snapshot()
                val before = files()
                repeat(2) {
                    val looked = bridge.prepareRemote(records)
                    assertEquals(applicable, looked.applicable.map { it.id }.toSet())
                    assertEquals(deferred, looked.deferredIds.toSet())
                    assertEquals(incompatible, looked.incompatibleVaultIds.toSet())
                }
                assertEquals(before, files())
                assertEquals(emptyList(), origins)
            }
        val secret = SecureConflict.SOURCE_ID
        looks(TestVault.SHARED, isLocked = false, setOf(a, secret), emptySet(), setOf(b))
        looks(TestVault.SHARED, isLocked = true, setOf(a), setOf(secret), setOf(b))
        looks(null, isLocked = false, setOf(a), setOf(secret, b), emptySet())
        looks(TestVault.RIVAL, isLocked = false, setOf(a, b), emptySet(), setOf(secret))
    }

    /** Both versions stay, each sealed, and the receipt says that the copy was installed here. */
    @Test fun aConflictOfASecretLeavesASealedCopyAndItsReceipt() = device {
        val conflict = SecureConflict()
        val evidence = bridge.prepareConflictCopyEvidence(listOf(conflict.survivor))
        val copy = evidence.single()
        assertNotEquals(conflict.survivor.id, copy.id)
        val reading = snapshot()
        val outcome = bridge.applyRemote(
            RemoteBatch(
                listOf(conflict.survivor), listOf(conflict.survivor.id, copy.id).associateWith(reading::primaryState),
                preparedConflictCopyEvidence = evidence,
            ),
        )
        assertTrue(outcome.isComplete, "$outcome")
        assertEquals(
            setOf("winning secret from device B", "losing secret from device A"),
            vault.document!!.records.map(TestVault.SHARED::reveal).toSet(),
        )
        assertEquals(mapOf(copy.id to copy.envelopeHash()), snapshot().installedConflictPrerequisiteHashes)
        bridge.retainConflictPrerequisiteInstallReceipts(setOf(copy.id))
        assertEquals(setOf(copy.id), snapshot().installedConflictPrerequisiteHashes.keys)
        bridge.retainConflictPrerequisiteInstallReceipts(emptySet())
        assertEquals(emptyMap(), snapshot().installedConflictPrerequisiteHashes)
        assertEquals(2, vault.document!!.records.size)
        assertEquals(setOf(ChangeOrigin.REMOTE_SYNC), origins.toSet())
    }

    // Files that are not as they should be

    @Test fun aLibraryFileThatVanishedIsPutBackAndNotTakenForDeletions() = device(a to "here", b to "too") {
        assertTrue(locations.snippetsFile.delete())
        assertEquals(setOf(a, b), snapshot().envelopes.filterValues { !it.deleted }.keys)
        assertEquals(mapOf(a to "here", b to "too"), onDisk)
    }

    @Test fun aVaultFileThatVanishedStopsTheRound() = device {
        apply(TestVault.SHARED.envelope(a, "a secret", 2_000, "bbbbbbb2"))
        assertTrue(locations.vaultFile.delete())
        assertEquals(Problem.VAULT_MISSING, assertFailsWith<LibrarySyncFailure> { snapshot() }.problem)
        assertEquals(
            Problem.VAULT_MISSING,
            assertFailsWith<LibrarySyncFailure> { bridge.applyRemote(RemoteBatch(listOf(envelope(b, "plain")))) }.problem,
        )
    }

    /** The sidecar has never seen a secret, so only the vault that is still in memory tells. */
    @Test fun aVaultFileThatVanishedBeforeItsFirstRoundStopsItToo() = device(a to "here") {
        assertTrue(locations.vaultFile.delete())
        assertEquals(Problem.VAULT_MISSING, assertFailsWith<LibrarySyncFailure> { snapshot() }.problem)
    }

    @Test fun filesOfALaterBuildAreLeftAlone() = device(a to "here") {
        snapshot()
        val later = """{"schemaVersion":99}""".toByteArray()
        locations.syncLibraryMetadataFile.writeBytes(later)
        assertEquals(Problem.SIDECAR_SCHEMA_UNSUPPORTED, assertFailsWith<LibrarySyncFailure> { snapshot() }.problem)
        assertContentEquals(later, locations.syncLibraryMetadataFile.readBytes())
    }

    // The vault's bookkeeping

    @Test fun aSecretMadeOrdinaryAndBackIsOneRecordWithARisingClock() = device(a to "text") {
        val clocks = arrayListOf(snapshot().envelopes.getValue(a).hlc)
        for (isSecure in listOf(true, false, true)) {
            store.changeOnDisk(ChangeOrigin.LOCAL) { if (isSecure) vault.promote(a, notifyChange = false) else vault.demote(a, notifyChange = false) }.value()
            val live = snapshot().envelopes.filterValues { !it.deleted }
            assertEquals(setOf(a), live.keys)
            assertEquals(isSecure, live.getValue(a).secure)
            clocks.add(live.getValue(a).hlc)
        }
        assertEquals(clocks.sorted(), clocks)
        assertEquals(clocks.size, clocks.toSet().size)
    }

    @Test fun removingTheVaultFromThisPhoneIsNoDeletionForAnyProvider() = device(a to "text") {
        val secret = TestVault.SHARED.envelope(b, "a secret", 2_000, "bbbbbbb2")
        apply(secret)
        val other = locations.protocolLocations("fedcba9876543210fedcba9876543210")!!
        val providers = listOf(provider, other).map { ProviderFiles(locations, it, DurableFileIo.Default) }
        for (files in providers) {
            files.provider.createDirectories()
            files.write(SyncBase.EMPTY.recording(secret))
            files.write(SyncJournal.EMPTY)
        }
        policy.syncIsEnabled = false
        vault.forgetEverything()
        assertNull(vault.document)
        for (files in providers) assertTrue(b !in files.base.load().loadedBase!!.envelopes, files.provider.identifier)
        assertEquals(setOf(a), snapshot().envelopes.keys, "neither a record nor a tombstone")
    }

    private companion object {
        const val NAME = "aaaaaaa1"
    }
}
