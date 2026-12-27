package com.khm.snippets.android.app

import android.content.Context
import android.os.StrictMode
import android.os.SystemClock
import android.text.format.DateFormat
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.DiagnosticsArchive
import com.khm.snippets.android.data.FileDiagnosticsArchive
import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.KeywordAdvisor
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.LibraryQueryEngine
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetResolver
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.core.CoreKeywordAdvisor
import com.khm.snippets.android.data.core.CoreLibraryQueryEngine
import com.khm.snippets.android.data.core.CoreSnippetResolver
import com.khm.snippets.android.feature.editor.EditorNotices
import com.khm.snippets.android.feature.editor.UnsavedTexts
import com.khm.snippets.android.feature.git.GitCodePresenter
import com.khm.snippets.android.feature.git.GitFlow
import com.khm.snippets.android.feature.icloud.ICloudFlow
import com.khm.snippets.android.feature.shared.LibraryCommands
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.feature.shared.TransferRequests
import com.khm.snippets.android.platform.AlarmClipClearScheduler
import com.khm.snippets.android.platform.AndroidDocuments
import com.khm.snippets.android.platform.AndroidShareSheet
import com.khm.snippets.android.platform.AndroidSnippetClipboard
import com.khm.snippets.android.platform.AndroidTimeFormatter
import com.khm.snippets.android.platform.AppAuthenticator
import com.khm.snippets.android.platform.AppInfo
import com.khm.snippets.android.platform.BiometricDeviceAuthenticator
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.DiagnosticsObserver
import com.khm.snippets.android.platform.Documents
import com.khm.snippets.android.platform.IcuDateRenderer
import com.khm.snippets.android.platform.PlatformInfo
import com.khm.snippets.android.platform.ResumedActivity
import com.khm.snippets.android.platform.ScreenCaptureState
import com.khm.snippets.android.platform.ShareSheet
import com.khm.snippets.android.platform.ShortcutRouter
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.platform.security.KeystoreSecretStore
import com.khm.snippets.android.platform.security.KeystoreVaultKeyStore
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticLifecycle
import com.khm.snippets.android.feature.cloud.CloudFlow
import com.khm.snippets.android.feature.library.LibraryViewModel
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.platform.qrScanner
import com.khm.snippets.core.cloud.CloudAccountOperations
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.diagnostics.DiagnosticsFileLog
import com.khm.snippets.core.vault.VaultKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import com.khm.snippets.android.platform.WindowFocus

/**
 * The app's object graph, built once per process by [com.khm.snippets.android.SnippetsApplication]
 * (manual DI). Everything screens use is reached through here and typed by its contract.
 *
 * @param memoryDiagnostics Tests: a log in memory. By default the app's log on disk.
 * @param scanner Null in a build without one (`build.gradle.kts`).
 * @param swipeTipDelay Between the first copy and the tip about it. A test decides when it is over.
 * @param makeBackends What stands behind the data contracts. The app never passes anything:
 *   fakes exist in debug builds only (`FakeAppBackends`).
 */
class AppContainer(
    context: Context,
    val dispatchers: AppDispatchers = AppDispatchers(),
    memoryDiagnostics: AppDiagnostics? = null,
    scanner: QrScanner? = qrScanner(context),
    val swipeTipDelay: suspend () -> Unit = { delay(LibraryViewModel.SWIPE_TIP_DELAY_MILLIS) },
    makeBackends: (AppServices) -> AppBackends = { CoreBackends(it) },
) {
    private val appContext = context.applicationContext

    /** Outlives every screen: undo, clipboard timers, final saves of a closed editor. */
    val appScope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.main)

    /** `SystemClock.elapsedRealtime`: vault sessions and clip deadlines survive deep sleep. */
    val clock: MonotonicClock = MonotonicClock(SystemClock::elapsedRealtime)

    val platform = PlatformInfo()
    val app = AppInfo.read(appContext)
    val screenCapture = ScreenCaptureState()
    val shortcuts = ShortcutRouter()
    val recoveryKeys = RecoveryKeyPresenter()
    val resumedActivity = ResumedActivity()
    val overlays = Overlays()
    val incoming = IncomingRequests()
    val pendingEdits = PendingEdits()

    val windowFocus = WindowFocus()

    private val privateFolder = privateFolder(appContext)
    private val diagnosticsLog = if (memoryDiagnostics != null) {
        null
    } else {
        DiagnosticsFileLog(
            folder = File(privateFolder, DIAGNOSTICS_FOLDER),
            app = app.forDiagnostics(),
            // One writer thread, kept free of the shared pools: log lines stay in order.
            executor = dispatchers.io.limitedParallelism(1).asExecutor(),
            clock = clock,
        )
    }

    /** Where every layer records its typed events (`core.diagnostics`). */
    val diagnostics: Diagnostics = diagnosticsLog ?: checkNotNull(memoryDiagnostics).sink
    val diagnosticsArchive: DiagnosticsArchive =
        diagnosticsLog?.let { FileDiagnosticsArchive(it, dispatchers.io) } ?: checkNotNull(memoryDiagnostics).archive

    /** The system prompt; a test can put a scripted one in its place. */
    val authenticator = AppAuthenticator(
        system = BiometricDeviceAuthenticator(appContext, resumedActivity, dispatchers.main),
        clock = clock,
        diagnostics = diagnostics,
    )

    /** For `core.vault`: where the vault key lives, and the prompt in front of it. */
    private val lazyVaultKeys = lazy<VaultKeyStore> { KeystoreVaultKeyStore(appContext, diagnostics) }
    val vaultKeys: VaultKeyStore by lazyVaultKeys
    val vaultAuthenticator = DeviceVaultAuthenticator(authenticator)

    /** For sync: library keys and tokens that background work reads without the owner. */
    private val lazySecrets = lazy<SecretStore> { KeystoreSecretStore(appContext, diagnostics) }

    internal val backends: AppBackends = makeBackends(
        AppServices(
            appContext, privateFolder, dispatchers, appScope, clock, diagnostics, authenticator, vaultAuthenticator, lazyVaultKeys, lazySecrets,
        ),
    )
    val settings: AppSettings get() = backends.settings
    val library: LibraryRepository get() = backends.library
    val vault: SecureVault get() = backends.vault
    val backup: LibraryBackup get() = backends.backup
    val sync: SyncController get() = backends.sync
    val offer: SyncOffer get() = backends.offer
    val gitSetup: GitLibrarySetup get() = backends.gitSetup
    val gitFlowStore: GitFlowStore get() = backends.gitFlowStore
    val iCloud: ICloudLinking? get() = backends.iCloud
    val snippetsCloud: CloudAccountOperations? get() = backends.snippetsCloud

    val resolver: SnippetResolver = CoreSnippetResolver(IcuDateRenderer.current { DateFormat.is24HourFormat(appContext) })
    val keywordAdvisor: KeywordAdvisor = CoreKeywordAdvisor()

    /** A search engine with its own index; one per screen that searches. */
    fun newQueryEngine(): LibraryQueryEngine = CoreLibraryQueryEngine(dispatchers.default)

    val clipboard = ClipboardService(
        clipboard = AndroidSnippetClipboard(appContext),
        clock = clock,
        scope = appScope,
        backstop = AlarmClipClearScheduler(appContext),
        platform = platform,
    )
    val timeFormatter: TimeFormatter = AndroidTimeFormatter(appContext)
    val shareSheet: ShareSheet = AndroidShareSheet(appContext)
    val documents: Documents = AndroidDocuments(appContext, dispatchers.io)
    val operations = SnippetOperations(library, vault, resolver, clipboard, recoveryKeys, appScope, diagnostics, windowFocus::await)

    val editorNotices = EditorNotices(settings, library, appScope)
    val unsavedTexts = UnsavedTexts(library, vault, operations, editorNotices, appScope, clock, pendingEdits)

    /** What the library is told by content from outside: clear the query, focus the search field. */
    val libraryCommands = LibraryCommands()
    val transfers = TransferRequests()

    /** The library and the settings are here: the first frame shows what it will go on showing. */
    val isReady: Boolean
        get() = settings.isLoaded.value && library.snapshot.value.availability != LibraryAvailability.Loading

    // Setting up sync outlives the screens it is started from: see each class.
    val switcher = ProviderSwitcher(sync, library, overlays, appScope)
    val gitCodes = GitCodePresenter()
    val gitFlow = GitFlow(gitSetup, sync, switcher, gitCodes, gitFlowStore, overlays, appScope, dispatchers.io) { authenticator.isDeviceSecure }
    val iCloudFlow: ICloudFlow? = iCloud?.let { ICloudFlow(it, sync, switcher, overlays, clock, scanner, appScope) }
    val cloudFlow: CloudFlow? = snippetsCloud?.let {
        CloudFlow(it, sync, switcher, scanner, overlays, appScope, lastPrompt = vaultAuthenticator::lastResult)
    }

    init {
        appScope.launch { diagnostics.record(DiagnosticEvent.AppStarted(app.forDiagnostics(), syncEnabled = backends.isSyncLeftOn())) }
        if (diagnosticsLog != null) appScope.launch(dispatchers.io) { diagnosticsLog.refreshSummary() }
        appScope.launch { DiagnosticsObserver(diagnostics).observe(vault.state, sync.status) }
    }

    /** Starts loading the library. Once, right after the container is built. */
    fun open() = backends.open()

    /** See [AppBackends.runSyncTask]. */
    suspend fun runSyncTask(task: SyncTask): Boolean = backends.runSyncTask(task)

    private var wasLaunched = false

    /**
     * True for the first activity of this container, whose launch extras count. Later ones (a
     * configuration change, a restore after process death with the same intent) change nothing.
     */
    internal fun beginLaunch(): Boolean = !wasLaunched.also { wasLaunched = true }

    @Volatile private var isInForeground = false

    fun onAppForegrounded() {
        isInForeground = true
        diagnostics.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE))
        unsavedTexts.onForegrounded()
        appScope.launch { backends.onForegrounded() }
    }

    /**
     * The app left the foreground: what is typed goes into the library and onto the disk, the vault
     * saves and locks, and sync gets its last chance.
     */
    fun onAppBackgrounded() {
        isInForeground = false
        diagnostics.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.ENTERED_BACKGROUND))
        backends.onBackgrounded()
        // API 28-29: the screen-lock step of a prompt stops our activity, and nobody left. Its answer
        // comes after our next start; a prompt that ends while we are stopped was left behind.
        val mayBeThePrompt = authenticator.isPromptAnActivity
        if (mayBeThePrompt) {
            appScope.launch {
                authenticator.awaitNoPrompt()
                if (!isInForeground) vault.lock(VaultLockCause.LeftApp)
            }
        }
        appScope.launch {
            pendingEdits.saveAll()
            val saving = launch { library.flush() }
            // A disk that does not answer must not keep secrets on the screen.
            withTimeoutOrNull(FLUSH_PATIENCE_MILLIS) { saving.join() }
            if (!mayBeThePrompt) vault.lock(VaultLockCause.LeftApp)
            saving.join()
            backends.onLibrarySaved()
        }
    }

    private companion object {
        const val DIAGNOSTICS_FOLDER = "Diagnostics/Logs"
        const val FLUSH_PATIENCE_MILLIS = 2_000L

        /** One `stat` that everything else is built on; the only disk access allowed on the main thread. */
        fun privateFolder(context: Context): File {
            val before = StrictMode.allowThreadDiskWrites()
            try {
                return context.noBackupFilesDir
            } finally {
                StrictMode.setThreadPolicy(before)
            }
        }
    }
}
