package com.khm.snippets.android.app

import android.content.Context
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.DiagnosticsArchive
import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.platform.AppAuthenticator
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.core.cloud.CloudAccountOperations
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.vault.VaultKeyStore
import kotlinx.coroutines.CoroutineScope
import java.io.File

/** What stands behind the data contracts: [CoreBackends] in the app, fakes in tests and in the debug demo. */
interface AppBackends {
    val library: LibraryRepository
    val vault: SecureVault
    val backup: LibraryBackup
    val sync: SyncController
    val settings: AppSettings

    /** The providers of this build. */
    val offer: SyncOffer

    /** Connects this device to a Git library. */
    val gitSetup: GitLibrarySetup

    /** What the Git screen remembers across processes. */
    val gitFlowStore: GitFlowStore

    /** Links this device to an iCloud library; null in a build without an Apple API token. */
    val iCloud: ICloudLinking?

    /**
     * The Snippets Cloud account; null in a build without the flag or without a server. Failures are
     * [com.khm.snippets.core.cloud.CloudAccountFailure].
     */
    val snippetsCloud: CloudAccountOperations?

    /** Starts loading. Until it is done, [library] shows itself as loading. */
    fun open()

    /** The app came back: the screen lock, a file or free space may have changed meanwhile. */
    suspend fun onForegrounded()

    /** The app left the foreground. Its last edits are still being saved. */
    fun onBackgrounded()

    /** The library is saved and the app is in the background: the last chance to hand a change to sync. */
    suspend fun onLibrarySaved()

    /** Whether sync was on when the app was last used. There before the library is. */
    suspend fun isSyncLeftOn(): Boolean

    /**
     * For the system, which may have started this process only for it. Waits until the library is open.
     *
     * @return false when trying again later may help.
     */
    suspend fun runSyncTask(task: SyncTask): Boolean
}

/** What an implementation of [AppBackends] gets from the [AppContainer]. */
class AppServices(
    val context: Context,
    /** `noBackupFilesDir`: app-private, in no backup and no device transfer, like the key of the vault. */
    val privateFolder: File,
    val dispatchers: AppDispatchers,
    /** Lives as long as the process, on the main thread. */
    val scope: CoroutineScope,
    val clock: MonotonicClock,
    val diagnostics: Diagnostics,
    val authenticator: AppAuthenticator,
    val vaultAuthenticator: DeviceVaultAuthenticator,
    vaultKeys: Lazy<VaultKeyStore>,
    secrets: Lazy<SecretStore>,
) {
    /** The Android Keystore. */
    val vaultKeys: VaultKeyStore by vaultKeys

    /** Small secrets that background work reads without the owner. The Android Keystore, too. */
    val secrets: SecretStore by secrets
}

/** Where events go, and what Settings › Diagnostics shows of them. */
class AppDiagnostics(val sink: Diagnostics, val archive: DiagnosticsArchive)
