package com.khm.snippets.android.testing

import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.core.CoreLibraryBackup
import com.khm.snippets.android.data.core.CoreLibraryRepository
import com.khm.snippets.android.data.core.CoreSecureVault
import com.khm.snippets.android.data.core.LocalSyncController
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.core.backup.EncryptedBackupService
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreTiming
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultProviderPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/** A disk whose writes of `snippets.json` can be made to fail. */
class FailingDisk : DurableFileIo by DurableFileIo.Default {
    @Volatile var isFull = false
    override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) {
        if (isFull && destination.name == "snippets.json") throw IOException("no space left")
        DurableFileIo.Default.writeAtomically(data, destination, temporaryDirectory)
    }
}

/**
 * The app's library over real files and real cryptography, assembled as `CoreBackends` does it,
 * without Android: a scripted prompt, a key store in memory. [relaunch] is a new process on the
 * same files.
 */
class RealLibrary(
    val root: File = Files.createTempDirectory("library").toFile(),
    val keys: InMemoryVaultKeyStore = InMemoryVaultKeyStore(),
    val policy: VaultProviderPolicy = VaultProviderPolicy.LocalOnly,
    power: PowerCut = PowerCut(),
) : AutoCloseable {
    private val mainThread = Executors.newSingleThreadExecutor { Thread(it, "test-main") }.asCoroutineDispatcher()
    val scope = CoroutineScope(SupervisorJob() + mainThread)
    val now = AtomicLong(1_000)
    val clock = MonotonicClock { now.get() }
    val owner = FakeDeviceAuthenticator()
    val disk = FailingDisk()
    private val files = power.files(disk)
    private val vaultFiles = power.vaultFiles()
    private val keyStore = power.keys(keys)
    val diagnostics = FakeDiagnosticsArchive()
    val locations = StorageLocations(root)
    val store = LibraryStore(locations, scope, Dispatchers.IO, files, StoreTiming(saveDelayMillis = 0, lockTimeoutMillis = 250, flushLockTimeoutMillis = 250, flushPauseMillis = 0))
    val library = CoreLibraryRepository(store, scope, diagnostics)
    val vault = CoreSecureVault(
        store, keyStore, DeviceVaultAuthenticator(owner), owner, clock, scope, mainThread, Dispatchers.IO, policy, diagnostics,
        showLibrary = library::show,
    )
    private val service = CompletableDeferred<EncryptedBackupService>()
    val backup = CoreLibraryBackup(store, vault, owner, Dispatchers.IO, library::show, iterations = 1_000, service = service::await)
    val sync = LocalSyncController(store, locations)
    lateinit var secure: SecureSnippetStore

    fun open(): RealLibrary = apply {
        runBlocking {
            store.load { deviceId ->
                secure = SecureSnippetStore(vault.session, keyStore, locations, deviceId, policy, io = vaultFiles, libraryIo = files)
                VaultRows(secure)
            }
            vault.open(secure)
            service.complete(EncryptedBackupService(secure, store, ownerCheck = DeviceVaultAuthenticator(owner)))
            library.show()
        }
    }

    /** The process ends here, whatever it was doing, and another one opens the same files. */
    fun relaunch(power: PowerCut = PowerCut()): RealLibrary {
        scope.cancel()
        return RealLibrary(root, keys, policy, power).open()
    }

    override fun close() {
        scope.cancel()
        mainThread.close()
        root.deleteRecursively()
    }
}

fun realLibraryTest(block: suspend CoroutineScope.(RealLibrary) -> Unit) = RealLibrary().open().use { library ->
    runBlocking { withTimeout(30_000) { block(library) } }
}

fun <T> Outcome<T, *>.value(): T = (this as? Outcome.Success)?.value ?: error("$this")
fun <T> VaultResult<T>.value(): T = (this as? VaultResult.Success)?.value ?: error("$this")
