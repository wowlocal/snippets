package com.khm.snippets.android.platform.sync

import android.os.SystemClock
import com.khm.snippets.android.data.GitRecords
import com.khm.snippets.android.platform.security.KeystoreSshSigner
import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.core.git.GitLibraryConnection
import com.khm.snippets.core.git.GitSecretStore
import com.khm.snippets.core.git.GitSshDevice
import com.khm.snippets.core.git.GitSshHostKeyStore
import com.khm.snippets.core.git.GitSshSigner
import com.khm.snippets.core.git.JschGitSshConnector
import com.khm.snippets.core.git.OkHttpGitHttpEngine
import com.khm.snippets.core.sync.app.GitBackend
import com.khm.snippets.core.sync.app.SyncBackend
import kotlinx.coroutines.CoroutineDispatcher
import java.io.File
import kotlin.time.AbstractLongTimeSource
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/**
 * What Git sync stands on in this app: the one saved connection, the SSH key and the trusted host
 * keys of this device. One per process, shared by the setup and by whatever runs the rounds, so
 * that both see the same connection and use the same SSH connections.
 *
 * Making it touches neither the disk nor the Keystore.
 *
 * @param folder For the settings; in no backup.
 * @param scratchDirectory For the setup's cache; may be emptied by the system at any time.
 * @param allowsLoopback Plain `http` to this device itself. Tests in debug builds only.
 */
class GitServices(
    secrets: SecretStore,
    folder: File,
    val scratchDirectory: File,
    val allowsLoopback: Boolean = false,
    signer: GitSshSigner = KeystoreSshSigner(),
) : GitRecords {
    private val gitSecrets: GitSecretStore = AppGitSecretStore(secrets)
    private val settings = FileGitSettingsStore(File(folder, SETTINGS))
    private val trustedKeys = FileGitTrustedKeys(File(folder, TRUSTED_HOSTS))
    val connection = GitLibraryConnection(settings, gitSecrets, allowsLoopback)
    val hostKeys = GitSshHostKeyStore(trustedKeys)
    override val isConnectionLost: Boolean get() = settings.isLost
    override val areHostKeysLost: Boolean get() = trustedKeys.isLost
    val ssh = GitSshDevice(JschGitSshConnector(signer, hostKeys), signer, hostKeys, KEY_COMMENT)

    /** The form as it was left, and whether a recovery code was never seen. */
    val flowStore = GitFlowStore(File(folder, FLOW))

    /** Goes on while the device sleeps, unlike the default. */
    val timeSource: TimeSource = SleepingTimeSource

    /** What rounds with the saved library are made of. */
    fun backend(io: CoroutineDispatcher): SyncBackend = GitBackend(
        connection, { ssh.connector }, if (allowsLoopback) OkHttpGitHttpEngine(allowsInsecureLoopback = true) else null, timeSource, io,
    )

    private object SleepingTimeSource : AbstractLongTimeSource(DurationUnit.NANOSECONDS) {
        override fun read(): Long = SystemClock.elapsedRealtimeNanos()
    }

    companion object {
        /** The title suggested for the deploy key, and the comment in the key (open-questions.md 27). */
        const val KEY_COMMENT = "snippets-android"
        const val FOLDER = "Git"
        private const val SETTINGS = "connection.json"
        private const val TRUSTED_HOSTS = "ssh-hosts.json"
        private const val FLOW = "setup.json"
    }
}
