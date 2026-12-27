package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.core.asProvider
import com.khm.snippets.android.platform.DeviceAuthenticator
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.cloud.CloudStage
import kotlinx.coroutines.CoroutineScope

/**
 * Every fake of one app, wired to each other: one library store behind the repository and the
 * vault, one set of [controls]. A test or a debug launch reaches them here to seed a library,
 * pick the authentication answer, add latency or failures, or move sync to any state.
 *
 * @param scope Runs the vault session timer.
 * @param prompt What the vault authenticates with; [authenticator] unless the app passes the
 *   system prompt.
 * @param clock The monotonic clock vault deadlines are measured on.
 * @param offer The providers of the build; Git alone unless a test asks for more.
 * @param now Seconds since 2001, the clock of `createdAt` and `updatedAt`.
 */
class FakeBackends(
    scope: CoroutineScope,
    clock: MonotonicClock,
    now: () -> Double = AppleTime::now,
    val authenticator: FakeDeviceAuthenticator = FakeDeviceAuthenticator(),
    prompt: DeviceAuthenticator = authenticator,
    val diagnostics: FakeDiagnosticsArchive = FakeDiagnosticsArchive(),
    val offer: SyncOffer = SyncOffer(hasICloud = false, hasSnippetsCloud = false),
) {
    val controls = FakeControls()
    val store = FakeLibraryStore(now)
    val library = FakeLibraryRepository(store, controls)
    val vault = FakeSecureVault(store, prompt, clock, scope, controls)
    val sync = FakeSyncController(controls, now, offersChoice = offer.hasChoice)
    val git = FakeGitLibrarySetup(controls)
    val iCloud = FakeICloudLinking(controls)
    val snippetsCloud = FakeSnippetsCloud(controls)
    val settings = FakeAppSettings()
    val backup = FakeLibraryBackup(store, vault, controls)

    init {
        library.keepSecurely = vault::keepIfOpen
        git.sync = sync
        snippetsCloud.connectionChanged = sync::connectionsChanged
        sync.readConnections = {
            val cloud = snippetsCloud.state.value
            SyncConnections(
                iCloud = SyncProvider.ICloud.takeIf { iCloud.state.value is ICloudState.Linked },
                git = git.saved?.asProvider(),
                snippetsCloud = cloud.library?.takeIf { cloud.stage == CloudStage.READY }?.let { SyncProvider.SnippetsCloud(it.displayId) },
            )
        }
    }

    /** Replaces the library with [entries]; a secure entry among them brings a locked vault. */
    fun seed(entries: List<SeedEntry>) {
        store.seed(entries)
        vault.setVault(exists = entries.any { it.secureBody != null })
    }
}
