package com.khm.snippets.android.app

import com.khm.snippets.android.R
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.core.CoreGitLibrarySetup
import com.khm.snippets.android.data.core.CoreICloudLinking
import com.khm.snippets.android.data.core.CoreLibraryBackup
import com.khm.snippets.android.data.core.CoreLibraryRepository
import com.khm.snippets.android.data.core.CoreSecureVault
import com.khm.snippets.android.data.core.CoreSnippetsCloud
import com.khm.snippets.android.data.core.CoreSync
import com.khm.snippets.android.data.core.asProvider
import com.khm.snippets.android.platform.PreferencesAppSettings
import com.khm.snippets.android.platform.security.SecretRead
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.android.platform.security.diagnosticFailure
import com.khm.snippets.android.platform.sync.AppCloudSecretStore
import com.khm.snippets.android.platform.sync.AppICloudSessionStore
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.platform.sync.SyncSchedule
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.android.platform.sync.WorkManagerSyncSchedule
import com.khm.snippets.core.backup.EncryptedBackupService
import com.khm.snippets.core.cloud.CloudAccountOperations
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticStorageArea
import com.khm.snippets.core.diagnostics.DiagnosticStorageOperation
import com.khm.snippets.core.git.GitSyncSetup
import com.khm.snippets.core.icloud.CloudKitWebClient
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreTiming
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultKeyStore
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The real library: `snippets.json` and `vault.json` under one storage root, the vault's key in
 * the Android Keystore.
 *
 * [open] keeps the order `:core` asks for: the state file and its device id, the vault store, the
 * move a crash interrupted, `snippets.json`. All of it runs off the main thread; until it is done
 * the library is loading and refuses every change.
 *
 * One process, one instance per [root].
 *
 * @param root Tests give each case a folder of its own.
 * @param io The disk of the ordinary library; a test makes it fail.
 * @param git Tests give each case a connection of its own.
 * @param schedule Who runs sync while the app is not open.
 */
class CoreBackends(
    private val services: AppServices,
    root: File = File(services.privateFolder, LIBRARY_FOLDER),
    vaultKeys: VaultKeyStore? = null,
    override val settings: AppSettings = PreferencesAppSettings(services.context, services.scope, services.dispatchers.io),
    private val io: DurableFileIo = DurableFileIo.Default,
    timing: StoreTiming = TIMING,
    vaultIdleWindowMillis: Long = VaultSession.DEFAULT_IDLE_WINDOW_MILLIS,
    backupIterations: Long = PassphraseKdf.ITERATIONS,
    secrets: Lazy<SecretStore> = lazy { services.secrets },
    private val git: GitServices = GitServices(
        LazySecretStore(secrets), File(services.privateFolder, GitServices.FOLDER), File(services.context.cacheDir, GitServices.FOLDER),
    ),
    private val build: ProviderBuild = ProviderBuild.Current,
    schedule: SyncSchedule = WorkManagerSyncSchedule(services.context),
) : AppBackends {
    private val dispatchers = services.dispatchers
    private val locations = StorageLocations(root)

    // Touched first by `load`, off the main thread: the Keystore is slow to answer.
    private val keys: VaultKeyStore by lazy { vaultKeys ?: services.vaultKeys }

    internal val store = LibraryStore(locations, services.scope, dispatchers.io, io, timing, monotonicMillis = services.clock::nowMillis)
    private val repository: CoreLibraryRepository = CoreLibraryRepository(
        store, services.scope, { id, typed -> secureVault.keepIfOpen(id, typed) }, services.diagnostics, dispatchers.default,
    )
    private val linking: CoreICloudLinking? = build.iCloud?.let { apple ->
        CoreICloudLinking(
            client = CloudKitWebClient(
                apple.environment, apple.token, AppICloudSessionStore(LazySecretStore(secrets)), apple.engine(), dispatchers.io,
            ),
            secrets = LazySecretStore(secrets),
            stateFolder = File(services.privateFolder, ICLOUD_FOLDER),
            prompt = services.vaultAuthenticator,
            movePromptTitle = { services.context.getString(R.string.icloud_move_prompt) },
            io = dispatchers.io,
        )
    }
    private val cloud: CoreSnippetsCloud? = build.cloud?.let { snippetsCloud ->
        val account = snippetsCloud.account(
            AppCloudSecretStore(LazySecretStore(secrets)),
            // A prompt of its own takes its turn among those of the vault, as the Git setup's do.
            owner = { reason -> secureVault.withOwnerOnce { services.vaultAuthenticator.authenticate(reason) } },
            dispatchers.io,
        )
        CoreSnippetsCloud(account, services.scope, dispatchers.io)
    }
    override val offer = SyncOffer(hasICloud = linking != null, hasSnippetsCloud = build.hasSnippetsCloud)
    private val coreSync = CoreSync(
        store, locations, listOfNotNull(git.backend(dispatchers.io), linking?.backend, cloud?.backend), offer.hasChoice, schedule,
        services.scope, dispatchers, io,
        readConnections = ::connections,
    )
    override val sync: SyncController get() = coreSync
    private val secureVault: CoreSecureVault = CoreSecureVault(
        store = store,
        keyStore = LazyVaultKeyStore { keys },
        prompt = services.vaultAuthenticator,
        device = services.authenticator,
        clock = services.clock,
        scope = services.scope,
        main = dispatchers.main,
        io = dispatchers.io,
        policy = coreSync.policy,
        owner = coreSync.vaultOwner,
        diagnostics = services.diagnostics,
        idleWindowMillis = vaultIdleWindowMillis,
        showLibrary = repository::show,
    )
    private val backups = CompletableDeferred<EncryptedBackupService>()
    private val opening = Mutex()
    private var secureStore: SecureSnippetStore? = null // under `opening`

    override val library: LibraryRepository get() = repository
    override val vault: SecureVault get() = secureVault
    override val backup: LibraryBackup = CoreLibraryBackup(
        store, secureVault, services.authenticator, dispatchers.io, repository::show, backupIterations, backups::await,
    )
    override val iCloud: ICloudLinking? get() = linking
    override val snippetsCloud: CloudAccountOperations? get() = cloud?.account
    private val gitLibrarySetup =
        CoreGitLibrarySetup(git.allowsLoopback, git.hostKeys, services.vaultAuthenticator, services.scope, dispatchers.io, git) {
            secureVault.withOwnerOnce(it)
        }
    override val gitSetup: GitLibrarySetup get() = gitLibrarySetup
    override val gitFlowStore: GitFlowStore get() = git.flowStore

    private suspend fun connections(): SyncConnections {
        linking?.refresh()
        return SyncConnections(
            iCloud = SyncProvider.ICloud.takeIf { linking?.state?.value is ICloudState.Linked },
            git = withContext(dispatchers.io) { git.connection.asProvider() },
            snippetsCloud = cloud?.connection(),
        )
    }

    override fun open() {
        services.scope.launch(dispatchers.io) { openOnce() }
    }

    private suspend fun openOnce() = opening.withLock {
        if (backups.isCompleted) return@withLock
        try {
            store.load { deviceId ->
                val secure = SecureSnippetStore(
                    secureVault.session, keys, locations, deviceId,
                    policy = coreSync.policy, sync = coreSync.bookkeeping(), libraryIo = io,
                )
                secureStore = secure
                VaultRows(secure)
            }
            val secure = checkNotNull(secureStore)
            val coordination = coreSync.open(secure, secureVault.session)
            secureVault.open(secure)
            linking?.open(secure)
            // `coreSync.open` has asked already, but not the vault: only now can that say whether its key is here.
            linking?.refresh()
            gitLibrarySetup.open(
                GitSyncSetup(
                    git.connection, coordination, secure, services.vaultAuthenticator, git.ssh, git.scratchDirectory,
                    ioDispatcher = dispatchers.io, timeSource = git.timeSource,
                ),
            )
            backups.complete(
                EncryptedBackupService(secure, store, dispatchers.default, dispatchers.io, ownerCheck = services.vaultAuthenticator),
            )
            coreSync.start()
            cloud?.start(coreSync::connectionsChanged)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Exception) {
            // Still loading, and nothing was touched: asked again when the app comes back.
            services.diagnostics.record(
                DiagnosticEvent.StorageFailure(DiagnosticStorageArea.LIBRARY, DiagnosticStorageOperation.READ, diagnosticFailure(failure)),
            )
        }
    }

    override suspend fun isSyncLeftOn(): Boolean = coreSync.isLeftOn()

    override suspend fun onForegrounded() {
        coreSync.setForeground(true)
        if (!backups.isCompleted) open()
        secureVault.refresh()
    }

    override fun onBackgrounded() = coreSync.setForeground(false)

    override suspend fun onLibrarySaved() = coreSync.pushSoon()

    override suspend fun runSyncTask(task: SyncTask): Boolean {
        // The start of the process opened the library, or could not. Nobody comes to the front here,
        // and the next attempt of this work may well run in the same process.
        if (!backups.isCompleted) open()
        return coreSync.run(task)
    }

    companion object {
        /**
         * The editor already waits for a pause in the typing, so the store does not wait again:
         * an edit is on its way to the disk as soon as the editor hands it over.
         */
        val TIMING = StoreTiming(saveDelayMillis = 0)

        /** Under [AppServices.privateFolder]. */
        const val LIBRARY_FOLDER = "Library"
        private const val ICLOUD_FOLDER = "ICloud"
    }
}

/** Reaches the Keystore only when a secret is asked for, which is never on the main thread. */
private class LazySecretStore(private val secrets: Lazy<SecretStore>) : SecretStore {
    override fun read(name: String): SecretRead = secrets.value.read(name)
    override fun write(name: String, value: ByteArray) = secrets.value.write(name, value)
    override fun remove(name: String) = secrets.value.remove(name)
}

/** Reaches the key store only when it is asked something, which is never on the main thread. */
private class LazyVaultKeyStore(private val keys: () -> VaultKeyStore) : VaultKeyStore {
    override fun store(key: ByteArray, keyId: String) = keys().store(key, keyId)
    override fun load(keyId: String) = keys().load(keyId)
    override fun presence(keyId: String) = keys().presence(keyId)
    override fun delete(keyId: String) = keys().delete(keyId)
    override fun addIfAbsent(key: ByteArray, keyId: String) = keys().addIfAbsent(key, keyId)
    override fun availability() = keys().availability()
}
