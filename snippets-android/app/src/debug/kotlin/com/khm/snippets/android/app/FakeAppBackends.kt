package com.khm.snippets.android.app

import android.content.Context
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.feature.library.LibraryViewModel
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.PreferencesAppSettings
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.platform.qrScanner
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.core.cloud.CloudAccountOperations
import java.io.File
import kotlinx.coroutines.delay

/** The library in memory, for the debug demo and for tests that are about screens. Debug builds only. */
class FakeAppBackends(
    services: AppServices,
    diagnostics: FakeDiagnosticsArchive,
    authenticator: FakeDeviceAuthenticator,
    hermetic: Boolean,
    override val offer: SyncOffer,
) : AppBackends {
    val fakes = FakeBackends(
        services.scope, services.clock, authenticator = authenticator, prompt = services.authenticator, diagnostics = diagnostics, offer = offer,
    )
    override val settings: AppSettings =
        if (hermetic) fakes.settings else PreferencesAppSettings(services.context, services.scope, services.dispatchers.io)
    override val library: LibraryRepository get() = fakes.library
    override val vault: SecureVault get() = fakes.vault
    override val backup: LibraryBackup get() = fakes.backup
    override val sync: SyncController get() = fakes.sync
    override val gitSetup: GitLibrarySetup get() = fakes.git
    override val gitFlowStore = GitFlowStore(File(services.context.cacheDir, "FakeGit/${System.nanoTime()}/setup.json"))
    override val iCloud: ICloudLinking? get() = fakes.iCloud.takeIf { SyncProviderKind.ICloud in offer }

    override val snippetsCloud: CloudAccountOperations? get() = fakes.snippetsCloud.takeIf { SyncProviderKind.SnippetsCloud in offer }

    override fun open() = Unit

    override suspend fun onForegrounded() = fakes.vault.refresh()

    override fun onBackgrounded() = Unit
    override suspend fun onLibrarySaved() = Unit
    override suspend fun isSyncLeftOn(): Boolean = sync.status.value.isEnabled
    override suspend fun runSyncTask(task: SyncTask): Boolean = true
}

/** The fakes behind this container, or null when it has a real library. */
val AppContainer.fakesOrNull: FakeBackends? get() = (backends as? FakeAppBackends)?.fakes

val AppContainer.fakes: FakeBackends get() = checkNotNull(fakesOrNull) { "this container has a real library" }

/** A container on fakes with scripted authentication: with [hermetic], nothing is left behind on the device. */
@Suppress("ktlint:standard:function-naming", "FunctionName")
fun AppContainer(
    context: Context,
    dispatchers: AppDispatchers = AppDispatchers(),
    hermetic: Boolean,
    offer: SyncOffer = SyncOffer(hasICloud = false, hasSnippetsCloud = false),
    scanner: QrScanner? = qrScanner(context),
    swipeTipDelay: suspend () -> Unit = { delay(LibraryViewModel.SWIPE_TIP_DELAY_MILLIS) },
): AppContainer {
    val diagnostics = FakeDiagnosticsArchive()
    val authenticator = FakeDeviceAuthenticator()
    val container = AppContainer(
        context,
        dispatchers,
        memoryDiagnostics = if (hermetic) AppDiagnostics(diagnostics, diagnostics) else null,
        scanner = scanner,
        swipeTipDelay = swipeTipDelay,
    ) { FakeAppBackends(it, diagnostics, authenticator, hermetic, offer) }
    if (hermetic) container.authenticator.scripted = authenticator
    return container
}

/** `demo-seed`: the system prompt stays, unless `ui-testing-auth` says otherwise. */
internal fun demoContainer(context: Context): AppContainer = AppContainer(context, hermetic = false)
