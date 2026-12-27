package com.khm.snippets.android.data

import com.khm.snippets.core.git.GitConnectionStatus
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRecoveryCode
import com.khm.snippets.core.git.GitRepositoryVisibility
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSetupStep
import com.khm.snippets.core.git.GitSshPresentedHostKey
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Whether files of the Git setup turned out to be damaged. What they said is then read as "nothing
 * saved", so that it can be entered again; the screens have to say that something was.
 */
interface GitRecords {
    /** Which repository this device was connected to cannot be read any more. */
    val isConnectionLost: Boolean

    /** The SSH hosts the user had confirmed are unknown again. */
    val areHostKeysLost: Boolean

    object Intact : GitRecords {
        override val isConnectionLost: Boolean get() = false
        override val areHostKeysLost: Boolean get() = false
    }
}

/**
 * Connecting this device to a Git library and looking after the library's keys: `GitSyncSetup`
 * of `:core` as the screens drive it. See there for what each function guarantees.
 *
 * Every function throws [GitSetupFailure] and nothing else. A prompt the user dismissed is
 * [GitSetupFailure.VaultAuthentication] with the result `CANCELLED`, whoever asked.
 *
 * A function that returns a [GitRecoveryCode], or fails with
 * [GitSetupFailure.undeliveredRecoveryCode], hands over the only copy there is: call it from a
 * scope that outlives the screen, and show the code before suspending again.
 */
interface GitLibrarySetup : GitRecords {
    /** What the running operation is doing; null when none runs. */
    val step: StateFlow<GitSetupStep?>

    /** Plain `http` to this device itself is allowed: debug builds under test only. */
    val allowsLoopback: Boolean

    suspend fun inspect(form: GitSetupForm): GitInspection
    suspend fun repositoryVisibility(form: GitSetupForm): GitRepositoryVisibility
    suspend fun createLibrary(form: GitSetupForm, mode: GitLibraryMode, confirmedPrivate: Boolean): GitRecoveryCode
    suspend fun connect(form: GitSetupForm, datasetId: UUID, mode: GitLibraryMode, recoveryCode: CharSequence?)
    suspend fun needsPlainTextConsent(datasetId: UUID, mode: GitLibraryMode, form: GitSetupForm): Boolean
    suspend fun replacesActiveLibrary(form: GitSetupForm, datasetId: UUID?): Boolean

    suspend fun replaceRecoveryCode(): GitRecoveryCode

    /** The new code when the library got its vault from this device; null when it was opened with [recoveryCode]. */
    suspend fun setUpSecureSnippets(recoveryCode: CharSequence?): GitRecoveryCode?
    suspend fun rotateKeys(): GitRecoveryCode
    suspend fun disconnect()

    suspend fun status(): GitConnectionStatus?
    suspend fun savedForm(): GitSetupForm?
    suspend fun showsTokenHelp(address: String): Boolean

    /** One line for the host's list of keys; null where SSH is not available. Creates the key on first use. */
    suspend fun devicePublicKey(): String?

    /** The untrusted key the last failed connection to the form's host presented. */
    fun presentedHostKey(form: GitSetupForm): GitSshPresentedHostKey?

    /** `SHA256:…` of the key this device trusts for the form's host. */
    suspend fun trustedHostKeyFingerprint(form: GitSetupForm): String?
    suspend fun trustPresentedHostKey(form: GitSetupForm, fingerprint: String): Boolean

    /** The screen is done: closes connections and removes the setup's cache. */
    suspend fun finish()
}
