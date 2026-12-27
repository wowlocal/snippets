package com.khm.snippets.android.testing

import com.khm.snippets.android.app.AppDispatchers
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.core.CoreLibraryBackup
import com.khm.snippets.android.data.core.CoreLibraryRepository
import com.khm.snippets.android.data.core.CoreSecureVault
import com.khm.snippets.android.data.core.CoreSync
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.sync.SyncSchedule
import com.khm.snippets.core.backup.EncryptedBackupService
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreTiming
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.sync.app.SyncBackend
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.SecureSnippetStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** A disk whose writes of `snippets.json` can be made to fail. */
class FailingDisk : DurableFileIo by DurableFileIo.Default {
    @Volatile var isFull = false

    /** Throw to fail the write of a file. */
    @Volatile var failing: (File) -> Unit = {}
    override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) {
        failing(destination)
        if (isFull && destination.name == "snippets.json") throw IOException("no space left")
        DurableFileIo.Default.writeAtomically(data, destination, temporaryDirectory)
    }
}

/** Remembers what sync asked of the system. */
class RecordingSchedule : SyncSchedule {
    @Volatile var isOn: Boolean? = null
    @Volatile var pushes = 0
    override fun setOn(isOn: Boolean) { this.isOn = isOn }
    override fun pushSoon() { pushes += 1 }
}

/**
 * The app's library over real files and real cryptography, assembled as `CoreBackends` does it,
 * without Android: a scripted prompt, a key store in memory. [relaunch] is a new process on the
 * same files.
 */
class RealLibrary(
    val root: File = Files.createTempDirectory("library").toFile(),
    val keys: InMemoryVaultKeyStore = InMemoryVaultKeyStore(),
    val backends: List<SyncBackend> = emptyList(),
    var connections: SyncConnections = SyncConnections(),
    val owner: FakeDeviceAuthenticator = FakeDeviceAuthenticator(),
    power: PowerCut = PowerCut(),
    /** Instead of [connections]. */
    private val readConnections: (suspend () -> SyncConnections)? = null,
) : AutoCloseable {
    private val mainThread = Executors.newSingleThreadExecutor { Thread(it, "test-main") }.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + mainThread)
    val now = AtomicLong(1_000)
    val clock = MonotonicClock { now.get() }
    val disk = FailingDisk()
    private val files = power.files(disk)
    private val vaultFiles = power.vaultFiles()
    private val keyStore = power.keys(keys)
    val diagnostics = FakeDiagnosticsArchive()
    val locations = StorageLocations(root)
    val store = LibraryStore(locations, scope, Dispatchers.IO, files, StoreTiming(saveDelayMillis = 0, lockTimeoutMillis = 250, flushLockTimeoutMillis = 250, flushPauseMillis = 0))
    val library: CoreLibraryRepository = CoreLibraryRepository(store, scope, { id, typed -> vault.keepIfOpen(id, typed) }, diagnostics)
    val schedule = RecordingSchedule()
    val sync = CoreSync(store, locations, backends, true, schedule, scope, AppDispatchers(mainThread), files) {
        readConnections?.invoke() ?: connections
    }
    lateinit var coordination: GitSyncCoordination
    val vault: CoreSecureVault = CoreSecureVault(
        store, keyStore, DeviceVaultAuthenticator(owner), owner, clock, scope, mainThread, Dispatchers.IO, sync.policy, sync.vaultOwner, diagnostics,
        showLibrary = library::show,
    )
    private val service = CompletableDeferred<EncryptedBackupService>()
    val backup = CoreLibraryBackup(store, vault, owner, Dispatchers.IO, library::show, iterations = 1_000, service = service::await)
    lateinit var secure: SecureSnippetStore

    fun open(): RealLibrary = apply {
        runBlocking {
            store.load { deviceId ->
                secure = SecureSnippetStore(vault.session, keyStore, locations, deviceId, sync.policy, sync.bookkeeping(), io = vaultFiles, libraryIo = files)
                VaultRows(secure)
            }
            coordination = sync.open(secure, vault.session)
            vault.open(secure)
            service.complete(EncryptedBackupService(secure, store, ownerCheck = DeviceVaultAuthenticator(owner)))
            library.show()
            sync.start()
        }
    }

    /** The process ends here, whatever it was doing, and another one opens the same files. */
    fun relaunch(power: PowerCut = PowerCut()): RealLibrary {
        scope.cancel()
        return RealLibrary(root, keys, backends, connections, power = power).open()
    }

    override fun close() {
        scope.cancelAndWait()
        mainThread.close()
        root.deleteRecursively()
    }
}

/**
 * What was cancelled still has its `finally` blocks to run. Left behind it runs into the next test, and what it does
 * there (on a main dispatcher that is gone, for one) is held against that one.
 */
fun CoroutineScope.cancelAndWait() {
    val job = coroutineContext.job
    job.cancel()
    runBlocking { withTimeoutOrNull(10_000) { job.join() } }
}

fun realLibraryTest(block: suspend CoroutineScope.(RealLibrary) -> Unit) = RealLibrary().open().use { library ->
    runBlocking { withTimeout(30_000) { block(library) } }
}

fun <T> Outcome<T, *>.value(): T = (this as? Outcome.Success)?.value ?: error("$this")
fun <T> VaultResult<T>.value(): T = (this as? VaultResult.Success)?.value ?: error("$this")
