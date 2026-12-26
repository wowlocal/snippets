package com.khm.snippets.core.vault

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.library.LibraryTransaction
import com.khm.snippets.core.library.LibraryTransaction.CrashMarker
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateFile
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The process dies before and after **every** durable step of every operation that
 * changes the vault: file writes and removals, key-store changes, and the sync sidecar.
 * Then the app starts again as it always does (`state.json`, the store,
 * [SecureSnippetStore.reconcileInterruptedMove]) and every snippet must exist exactly
 * once and be readable.
 *
 * Each test also pins the exact steps, and from which step on the operation counts as
 * done. Those are Swift's: `LibraryTransaction.perform` writes the destination, then the
 * marker, then removes the source, and `SecureSnippetStore.reconcileInterruptedMove`
 * lets the vault win a duplicate unless the marker says `demoting`.
 */
class SecureStoreCrashTest {

    /** Counts the durable steps of one operation, from 1, and stops or fails at one of them. */
    private class Steps {
        var crashBefore = 0
        var crashAfter = 0
        var failAt = 0
        val log = ArrayList<String>()
        private var count = 0

        fun <T> step(name: String, action: () -> T): T {
            count += 1
            val index = count
            if (index == crashBefore) throw SimulatedCrash()
            if (index == failAt) throw IOException("step $index failed")
            val result = action()
            log.add(name)
            if (index == crashAfter) throw SimulatedCrash()
            return result
        }

        fun restart() {
            count = 0
            crashBefore = 0
            crashAfter = 0
            failAt = 0
            log.clear()
        }
    }

    private class SteppedIo(private val steps: Steps) : VaultFileIo, DurableFileIo {
        override fun read(file: File): FileRead = FileRead.read(file)

        override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) =
            steps.step("write:${destination.name}") { DurableFileIo.Default.writeAtomically(data, destination, temporaryDirectory) }

        override fun synchronize(file: File) = DurableFileIo.Default.synchronize(file)

        override fun removeDurably(file: File) = steps.step("remove:${file.name}") { DurableFileIo.Default.removeDurably(file) }

        override fun moveAside(source: File, destination: File) = DurableFileIo.Default.moveAside(source, destination)

        override fun exists(file: File): Boolean = DurableFileIo.Default.exists(file)
    }

    private class SteppedKeys(private val steps: Steps, private val inner: InMemoryVaultKeyStore) : VaultKeyStore by inner {
        override fun store(key: ByteArray, keyId: String) = steps.step("key:store") { inner.store(key, keyId) }

        override fun delete(keyId: String) = steps.step("key:delete") { inner.delete(keyId) }
    }

    /** One device: its files and its key store outlive [launch]es. */
    private class Device(label: String) {
        val scratch = Scratch(label)
        val keys = InMemoryVaultKeyStore()

        fun marker(): CrashMarker = LibraryTransaction(scratch.locations).pendingMarker()

        fun library(): List<Snippet> =
            if (scratch.library.isFile) SnippetLibraryCodec.decode(Files.readAllBytes(scratch.library.toPath())) else emptyList()

        fun vault(): VaultDocument? = scratch.vaultFile().load().valueOrNull

        fun writeLibrary(vararg snippets: Snippet) {
            Files.write(scratch.library.toPath(), SnippetLibraryCodec.encode(snippets.toList()))
        }

        /** The app starts. */
        fun launch(): Launch {
            SyncStateFile(scratch.locations).loadOrCreate(1_000) { SyncState(THIS_DEVICE) }
            return Launch(this)
        }
    }

    private class Launch(val device: Device) {
        val steps = Steps()
        private val sync = RecordingSync().also { sync ->
            sync.onEvent = { event ->
                val kind = event.substringBefore(':')
                if (kind in setOf("promotion", "demotion", "pruned")) steps.step("sync:$kind") {}
            }
        }
        private val stepped = SteppedKeys(steps, device.keys)
        private val io = SteppedIo(steps)
        val session = VaultSession(
            stepped, FakeAuthenticator(), FakeClock(), VaultSession.DEFAULT_IDLE_WINDOW_MILLIS, null, EmptyCoroutineContext,
        )
        val store = SecureSnippetStore(
            session, stepped, device.scratch.locations, THIS_DEVICE, sync = sync, io = io, libraryIo = io, now = { at(5_000.0) },
        )

        suspend fun unlock() {
            if (store.hasVault) session.unlock(VaultAuthenticationReason.Reveal("a snippet")).fill(0)
        }
    }

    private fun onDevice(label: String, block: suspend (Device) -> Unit) = runTest {
        val device = Device(label)
        try {
            block(device)
        } finally {
            device.scratch.destroy()
        }
    }

    /**
     * Runs [operation] once undisturbed, which must take exactly [steps], and then once
     * per crash point on a fresh device. [verify] sees the device after the next launch
     * has reconciled, and how many steps had been completed when the process died.
     */
    private fun crashEverywhere(
        label: String,
        steps: List<String>,
        prepare: suspend (Launch) -> Unit,
        operation: suspend (Launch) -> Unit,
        verify: suspend (next: Launch, completed: Int, point: String) -> Unit,
    ) {
        onDevice("$label-clean") { device ->
            prepare(device.launch())
            val launch = device.launch()
            launch.unlock()
            launch.steps.restart()
            operation(launch)
            assertEquals(steps, launch.steps.log, label)
            val next = device.launch()
            assertEquals(0, next.store.reconcileInterruptedMove(), "$label: nothing was interrupted")
            assertSame(CrashMarker.None, device.marker())
            verify(next, steps.size, "$label: no crash")
        }
        for (step in 1..steps.size) for (after in listOf(false, true)) onDevice("$label-$step-$after") { device ->
            val point = "$label: crash ${if (after) "after" else "before"} step $step (${steps[step - 1]})"
            prepare(device.launch())
            val launch = device.launch()
            launch.unlock()
            launch.steps.restart()
            if (after) launch.steps.crashAfter = step else launch.steps.crashBefore = step
            assertFailsWith<SimulatedCrash>(point) { operation(launch) }
            assertFalse(device.scratch.locations.guard.isHeld, point)

            val next = device.launch()
            next.store.reconcileInterruptedMove()
            assertEquals(0, next.store.reconcileInterruptedMove(), "$point: reconcile is idempotent")
            verify(next, if (after) step else step - 1, point)
        }
    }

    /** Every snippet of [secure] and [ordinary] exists exactly once, in that place, with that body, and there are no others. */
    private suspend fun assertHolds(next: Launch, ordinary: Map<UUID, String>, secure: Map<UUID, String>, point: String) {
        val library = next.device.library()
        val vault = next.device.vault()
        assertEquals(vault, next.store.document, "$point: memory and disk differ")
        assertEquals(ordinary.keys.sorted(), library.map { it.id }.sorted(), "$point: ordinary snippets")
        assertEquals(ordinary, library.associate { it.id to it.content }, point)
        assertEquals(secure.keys.sorted(), vault?.records.orEmpty().map { it.id }.sorted(), "$point: secure snippets")
        val libraryText = String(Files.readAllBytes(next.device.scratch.library.toPath()), Charsets.UTF_8)
        for (body in secure.values) assertFalse(libraryText.contains(body), "$point: plaintext of a secure snippet stayed behind")
        if (vault == null) return
        assertEquals(KeyPresence.PRESENT, next.device.keys.presence(vault.kid), "$point: the vault's key is gone")
        next.unlock()
        for ((id, body) in secure) assertEquals(body, next.store.content(id), point)
        next.session.lock()
    }

    private val other = id(1) to "ORDINARY-BODY"
    private val moving = id(2) to "MOVING-BODY"
    private val resident = id(3) to "RESIDENT-BODY"

    private fun ordinary(entry: Pair<UUID, String>, index: Int) = snippet(index, content = entry.second)

    /** A vault holding [resident]; the library holds [other] and [moving]. */
    private suspend fun residentVault(launch: Launch) {
        launch.store.createVaultIfNeeded { true }
        launch.unlock()
        launch.device.writeLibrary(ordinary(resident, 3))
        launch.store.promote(resident.first)
        launch.device.writeLibrary(ordinary(other, 1), ordinary(moving, 2))
        launch.session.lock()
    }

    private suspend fun movedIntoVault(launch: Launch) {
        residentVault(launch)
        launch.unlock()
        launch.store.promote(moving.first)
        launch.session.lock()
    }

    /** The next move of the same snippet works and leaves no marker, whatever the crash left. */
    private suspend fun assertMovesStillWork(next: Launch, point: String) {
        next.unlock()
        val wasSecure = next.store.isSecure(moving.first)
        if (wasSecure) next.store.demote(moving.first) else next.store.promote(moving.first)
        assertSame(CrashMarker.None, next.device.marker(), point)
        val relaunched = next.device.launch()
        assertEquals(0, relaunched.store.reconcileInterruptedMove(), point)
        assertHolds(
            relaunched,
            ordinary = if (wasSecure) mapOf(other, moving) else mapOf(other),
            secure = if (wasSecure) mapOf(resident) else mapOf(resident, moving), "$point, then moved again",
        )
    }

    @Test fun makingASnippetSecure() = crashEverywhere(
        "promote",
        listOf("sync:promotion", "write:snippets.json", "write:state.json", "write:vault.json", "write:snippets.json", "write:state.json"),
        ::residentVault,
        { it.store.promote(moving.first) },
    ) { next, completed, point ->
        // Done once the vault holds it: before that, nothing but the original library is on disk.
        if (completed >= 4) {
            assertHolds(next, mapOf(other), mapOf(resident, moving), point)
        } else {
            assertHolds(next, mapOf(other, moving), mapOf(resident), point)
        }
        assertMovesStillWork(next, point)
    }

    @Test fun makingASecureSnippetOrdinary() = crashEverywhere(
        "demote",
        listOf("sync:demotion", "write:snippets.json", "write:state.json", "write:vault.json", "write:state.json"),
        ::movedIntoVault,
        { it.store.demote(moving.first) },
    ) { next, completed, point ->
        // Done once the marker is durable. Between the plaintext and the marker, the vault
        // wins the duplicate, as in Swift: the move is undone, and nothing is lost.
        if (completed >= 3) {
            assertHolds(next, mapOf(other, moving), mapOf(resident), point)
        } else {
            assertHolds(next, mapOf(other), mapOf(resident, moving), point)
        }
        assertMovesStillWork(next, point)
    }

    /** A step that fails with an I/O error instead: the app goes on, and the next launch must still find every snippet once. */
    @Test fun aFailedStepOfAMoveLosesNothingEither() {
        for (demoting in listOf(false, true)) for (step in 2..6) onDevice("fail-$demoting-$step") { device ->
            val point = "${if (demoting) "demote" else "promote"}: step $step fails"
            if (demoting) movedIntoVault(device.launch()) else residentVault(device.launch())
            val launch = device.launch()
            launch.unlock()
            launch.steps.restart()
            launch.steps.failAt = step
            val failed = try {
                if (demoting) launch.store.demote(moving.first) else launch.store.promote(moving.first)
                false
            } catch (_: SecureSnippetStore.Failure.Transaction) {
                true
            }
            // The marker is best effort: its writes never fail a move. A demotion has five steps.
            assertEquals(step !in (if (demoting) listOf(3, 5, 6) else listOf(3, 6)), failed, point)

            val next = device.launch()
            next.store.reconcileInterruptedMove()
            val secure = if (demoting) step == 2 else step >= 5 || step == 3
            assertHolds(
                next,
                ordinary = if (secure) mapOf(other) else mapOf(other, moving),
                secure = if (secure) mapOf(resident, moving) else mapOf(resident), point,
            )
        }
    }

    /** The repair itself is interrupted, with a demotion to finish and an unrelated duplicate to resolve the other way. */
    @Test fun reconcilingCanBeInterruptedToo() = crashEverywhere(
        "reconcile",
        listOf("write:snippets.json", "write:vault.json", "write:snippets.json", "write:state.json"),
        { launch ->
            movedIntoVault(launch)
            launch.device.writeLibrary(ordinary(other, 1), ordinary(moving, 2), ordinary(resident, 3))
            val state = SyncStateFile(launch.device.scratch.locations)
            state.update(1_000, makeFresh = null) { it.copy(demoting = moving.first) }
        },
        { assertEquals(2, it.store.reconcileInterruptedMove()) },
    ) { next, _, point -> assertHolds(next, mapOf(other, moving), mapOf(resident), point) }

    @Test fun creatingTheVault() = crashEverywhere(
        "create",
        listOf("key:store", "write:vault.json"),
        { it.device.writeLibrary(ordinary(other, 1), ordinary(moving, 2)) },
        { it.store.createVaultIfNeeded { true } },
    ) { next, completed, point ->
        assertEquals(completed == 2, next.store.hasVault, point)
        assertHolds(next, mapOf(other, moving), emptyMap(), point)
        // Setup continues with the vault that landed, or starts over; either way one vault that works.
        next.store.createVaultIfNeeded { true }
        next.unlock()
        next.store.promote(moving.first)
        assertHolds(next.device.launch(), mapOf(other), mapOf(moving), point)
    }

    @Test fun deletingASecureSnippet() = crashEverywhere(
        "delete", listOf("write:vault.json"), ::movedIntoVault, { it.store.delete(moving.first) },
    ) { next, completed, point ->
        assertHolds(next, mapOf(other), if (completed == 1) mapOf(resident) else mapOf(resident, moving), point)
    }

    @Test fun removingTheVaultFromThisDevice() = crashEverywhere(
        "forget", listOf("sync:pruned", "remove:vault.json", "key:delete"), ::movedIntoVault, { it.store.forgetEverything(true) },
    ) { next, completed, point ->
        // All of it is there and readable until the file is gone; the key never goes first.
        assertHolds(next, mapOf(other), if (completed >= 2) emptyMap() else mapOf(resident, moving), point)
        assertEquals(completed < 2, next.store.hasVault, point)
        next.store.forgetEverything(true)
        assertNull(next.device.vault(), point)
        if (completed != 2) assertEquals(emptyList(), next.device.keys.storedKeyIds, point)
    }

    private val follow = VaultAuthenticationReason.Other("Move secure snippets to the library's new key")

    @Test fun movingTheVaultUnderItsLibrarysNewKey() {
        val code = RecoveryKey.generate()
        val replacement = RealVault("k-replacement")
        val identity = LibraryVaultIdentity(
            replacement.document.kid, replacement.document.vaultSalt, replacement.document.kdf,
            KeyWrap.wrap(replacement.key, code, KeyWrap.Purpose.RECOVERY, replacement.document.kid, replacement.keyring.salt()),
        )
        crashEverywhere(
            "reseal", listOf("key:store", "write:vault.json", "key:delete"), ::movedIntoVault,
            { it.store.resealIntoLibraryVault(identity, code, follow) },
        ) { next, completed, point ->
            assertHolds(next, mapOf(other), mapOf(resident, moving), point)
            assertEquals(completed >= 2, next.device.vault()!!.kid == identity.kid, point)
            // Trying again finishes it, without the code once the key had been stored.
            next.store.resealIntoLibraryVault(identity, if (completed >= 1) null else code, follow)
            val last = next.device.launch()
            assertEquals(identity.kid, last.device.vault()!!.kid, point)
            assertHolds(last, mapOf(other), mapOf(resident, moving), "$point, then again")
        }
    }

    // Linking to an iCloud library: every interruption ends with linking again, with a new code.

    private val macVault = RealVault("k-from-the-mac")
    private fun linked() = LinkedVault(
        VaultScope(macVault.document.kid, macVault.document.vaultSalt, macVault.document.kdf, wrapRecovery = null), macVault.key,
    )

    @Test fun linkingAPhoneThatHasNoVault() = crashEverywhere(
        "link", listOf("key:store", "write:vault.json"), { it.device.writeLibrary(ordinary(other, 1), ordinary(moving, 2)) },
        { it.store.adoptLinkedVault(linked()) },
    ) { next, completed, point ->
        assertEquals(completed == 2, next.store.hasVault, point)
        assertHolds(next, mapOf(other, moving), emptyMap(), point)
        next.store.adoptLinkedVault(linked())
        next.unlock()
        next.store.promote(moving.first)
        assertEquals(macVault.document.kid, next.device.vault()!!.kid, point)
        assertHolds(next.device.launch(), mapOf(other), mapOf(moving), "$point, then linked again")
    }

    @Test fun linkingAPhoneWhoseSecureSnippetsMoveUnderTheLibrarysKey() = crashEverywhere(
        "link-move", listOf("key:store", "write:vault.json", "key:delete"), ::movedIntoVault,
        { it.store.moveIntoLinkedVault(linked(), follow) },
    ) { next, completed, point ->
        // Every body is readable at every point, under one vault or the other.
        assertHolds(next, mapOf(other), mapOf(resident, moving), point)
        assertEquals(completed >= 2, next.device.vault()!!.kid == macVault.document.kid, point)
        next.store.moveIntoLinkedVault(linked(), follow)
        assertEquals(macVault.document.kid, next.device.vault()!!.kid, point)
        assertHolds(next.device.launch(), mapOf(other), mapOf(resident, moving), "$point, then linked again")
    }

    @Test fun linkingToALibraryWithoutAVault() = crashEverywhere(
        "link-without", listOf("remove:vault.json"),
        { launch ->
            launch.store.createVaultIfNeeded { true }
            launch.device.writeLibrary(ordinary(other, 1))
        },
        { it.store.adoptLinkedVault(null) },
    ) { next, completed, point ->
        assertEquals(completed == 0, next.store.hasVault, point)
        next.store.adoptLinkedVault(null)
        assertNull(next.device.vault(), point)
        assertHolds(next, mapOf(other), emptyMap(), point)
    }

    @Test fun replacingTheLibrarysKeys() {
        var published: LibraryVaultIdentity? = null
        crashEverywhere(
            "rotate", listOf("key:store", "write:vault.json", "key:delete"),
            { launch ->
                published = null
                movedIntoVault(launch)
            },
            { launch ->
                val pending = launch.store.prepareVaultRotation(RecoveryKey.generate(), follow)
                launch.store.checkVaultRotation(pending)
                // Here the setup replaces the library, which now names the new vault.
                published = pending.identity
                launch.store.commitVaultRotation(pending)
            },
        ) { next, completed, point ->
            assertHolds(next, mapOf(other), mapOf(resident, moving), point)
            val identity = published
            if (identity == null) {
                // The library was never replaced, so the old vault is still the library's.
                assertTrue(completed <= 1, point)
                return@crashEverywhere
            }
            assertEquals(completed >= 2, next.device.vault()!!.kid == identity.kid, point)
            // The new key was stored before the library named it, so following the library needs no code.
            next.store.resealIntoLibraryVault(identity, null, follow)
            val last = next.device.launch()
            assertEquals(identity.kid, assertNotNull(last.device.vault()).kid, point)
            assertHolds(last, mapOf(other), mapOf(resident, moving), "$point, then reconnected")
        }
    }
}
