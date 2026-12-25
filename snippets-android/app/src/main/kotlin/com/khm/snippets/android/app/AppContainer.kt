package com.khm.snippets.android.app

import android.content.Context
import android.os.SystemClock
import android.text.format.DateFormat
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.DiagnosticsArchive
import com.khm.snippets.android.data.FileDiagnosticsArchive
import com.khm.snippets.android.data.KeywordAdvisor
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.LibraryQueryEngine
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetResolver
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.core.CoreKeywordAdvisor
import com.khm.snippets.android.data.core.CoreLibraryQueryEngine
import com.khm.snippets.android.data.core.CoreSnippetResolver
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.feature.shared.LibraryCommands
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
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.IcuDateRenderer
import com.khm.snippets.android.platform.PlatformInfo
import com.khm.snippets.android.platform.PreferencesAppSettings
import com.khm.snippets.android.platform.ResumedActivity
import com.khm.snippets.android.platform.ScreenCaptureState
import com.khm.snippets.android.platform.ShareSheet
import com.khm.snippets.android.platform.ShortcutRouter
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.platform.security.KeystoreSecretStore
import com.khm.snippets.android.platform.security.KeystoreVaultKeyStore
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticLifecycle
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.diagnostics.DiagnosticsFileLog
import com.khm.snippets.core.vault.VaultKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * The app's object graph, built once per process by [com.khm.snippets.android.SnippetsApplication]
 * (manual DI). Everything screens use is reached through here and typed by its contract.
 *
 * SEAM: [library], [vault], [backup] and [sync] are fakes ([fakes]) until the library store, the
 * vault store and the sync coordinator of `:core` are wired. Everything else is real:
 * [authenticator], [settings], [diagnostics], [vaultKeys], [secrets], [documents], the clipboard,
 * [resolver], [keywordAdvisor] and [newQueryEngine]. `docs/app-architecture.md` lists what a
 * replacement must provide.
 *
 * @param hermetic Tests: the scripted authenticator, settings and diagnostics in memory, nothing
 *   left behind on the device.
 */
class AppContainer(
    context: Context,
    val dispatchers: AppDispatchers = AppDispatchers(),
    hermetic: Boolean = false,
) {
    private val appContext = context.applicationContext
    private var launchApplied = false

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

    /** The activity window has focus: only then does Android answer a clipboard read. */
    val windowFocus = MutableStateFlow(false)

    private val scriptedAuthenticator = FakeDeviceAuthenticator()
    private val memoryDiagnostics = FakeDiagnosticsArchive()
    private val diagnosticsLog = if (hermetic) {
        null
    } else {
        DiagnosticsFileLog(
            folder = File(appContext.noBackupFilesDir, DIAGNOSTICS_FOLDER),
            app = app.forDiagnostics(),
            // One writer thread, kept free of the shared pools: log lines stay in order.
            executor = dispatchers.io.limitedParallelism(1).asExecutor(),
            clock = clock,
        )
    }

    /** Where every layer records its typed events (`core.diagnostics`). */
    val diagnostics: Diagnostics = diagnosticsLog ?: memoryDiagnostics
    val diagnosticsArchive: DiagnosticsArchive = diagnosticsLog?.let { FileDiagnosticsArchive(it, dispatchers.io) } ?: memoryDiagnostics

    /** The system prompt; `ui-testing-auth` and [hermetic] tests answer it from a script. */
    val authenticator = AppAuthenticator(
        system = BiometricDeviceAuthenticator(appContext, resumedActivity, dispatchers.main),
        scripted = scriptedAuthenticator,
        clock = clock,
        diagnostics = diagnostics,
        usesScripted = hermetic,
    )

    /** For `core.vault`: where the vault key lives, and the prompt in front of it. */
    val vaultKeys: VaultKeyStore by lazy { KeystoreVaultKeyStore(appContext, diagnostics) }
    val vaultAuthenticator: DeviceVaultAuthenticator by lazy { DeviceVaultAuthenticator(authenticator) }

    /** For sync: library keys and tokens that background work reads without the owner. */
    val secrets: SecretStore by lazy { KeystoreSecretStore(appContext, diagnostics) }

    val fakes = FakeBackends(appScope, clock, authenticator = scriptedAuthenticator, prompt = authenticator, diagnostics = memoryDiagnostics)
    val settings: AppSettings = if (hermetic) fakes.settings else PreferencesAppSettings(appContext)
    val library: LibraryRepository get() = fakes.library
    val vault: SecureVault get() = fakes.vault
    val backup: LibraryBackup get() = fakes.backup
    val sync: SyncController get() = fakes.sync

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
    val operations = SnippetOperations(library, vault, resolver, clipboard, recoveryKeys, appScope, diagnostics)

    /** What the library is told by content from outside: clear the query, focus the search field. */
    val libraryCommands = LibraryCommands()
    val transfers = TransferRequests()

    init {
        diagnostics.record(DiagnosticEvent.AppStarted(app.forDiagnostics(), syncEnabled = sync.status.value.isEnabled))
        if (diagnosticsLog != null) appScope.launch(dispatchers.io) { diagnosticsLog.refreshSummary() }
        appScope.launch { DiagnosticsObserver(diagnostics).observe(vault.state, sync.status) }
    }

    /**
     * Applies the launch extras of the first activity of this process. Later activities (a
     * configuration change, a restore after process death with the same intent) change nothing.
     */
    fun applyLaunchOptions(options: LaunchOptions) {
        if (launchApplied) return
        launchApplied = true
        options.authAnswer?.let {
            scriptedAuthenticator.answer = it
            authenticator.usesScripted = true
        }
        options.seed?.let(fakes::seed)
        options.secureClipSeconds?.let { clipboard.secureClipLifetimeMillis = it * MILLIS_PER_SECOND }
        if (options.resetHints) appScope.launch { settings.resetHints() }
    }

    fun onAppForegrounded() {
        diagnostics.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE))
        // The screen lock may have been set or removed in system settings meanwhile.
        fakes.vault.refresh()
    }

    /** The app left the foreground: pending writes are flushed and the vault locks. */
    fun onAppBackgrounded() {
        diagnostics.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.ENTERED_BACKGROUND))
        appScope.launch {
            library.flush()
            // API 28-29: the screen-lock step of a prompt stops our activity, and nobody left.
            if (!authenticator.isPromptAnActivity) vault.lock(VaultLockCause.LeftApp)
        }
    }

    private companion object {
        const val MILLIS_PER_SECOND = 1_000L
        const val DIAGNOSTICS_FOLDER = "Diagnostics/Logs"
    }
}
