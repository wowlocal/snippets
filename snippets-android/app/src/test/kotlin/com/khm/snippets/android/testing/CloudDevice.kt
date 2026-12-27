package com.khm.snippets.android.testing

import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.core.CoreSnippetsCloud
import com.khm.snippets.android.data.core.asProvider
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.sync.AppCloudSecretStore
import com.khm.snippets.core.cloud.testing.CloudTestServer
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryConnection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitSecretStore
import com.khm.snippets.core.git.GitSettingsStore
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSyncSetup
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.sync.app.GitBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import java.nio.file.Files

/** What a device knows of its Git library, over the end of the process. */
class GitMemory(val fixture: GitFixture) {
    val settings = GitSettingsStore.InMemory()
    val secrets = GitSecretStore.InMemory()
}

/**
 * A device with a real library and a real account at [server], put together as `CoreBackends` does it.
 *
 * @param git Also a Git library, on a real server on this machine.
 */
class CloudDevice(
    private val server: CloudTestServer,
    private val root: File = Files.createTempDirectory("library").toFile(),
    val secrets: MemorySecretStore = MemorySecretStore(),
    private val git: GitMemory? = null,
) : AutoCloseable {
    val owner = FakeDeviceAuthenticator()
    val prompt = DeviceVaultAuthenticator(owner)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val account = server.device(AppCloudSecretStore(secrets), { reason -> library.vault.withOwnerOnce { prompt.authenticate(reason) } })
    private val cloud = CoreSnippetsCloud(account, scope, Dispatchers.IO)
    private val gitConnection = git?.let { GitLibraryConnection(it.settings, it.secrets, allowsInsecureLoopback = true) }
    private val gitEngine = git?.fixture?.engine()
    val library: RealLibrary = RealLibrary(
        root, backends = listOfNotNull(gitConnection?.let { GitBackend(it, httpEngine = gitEngine) }, cloud.backend), owner = owner,
    ) { SyncConnections(git = gitConnection?.asProvider(), snippetsCloud = cloud.connection()) }

    init {
        library.open()
        cloud.start(library.sync::connectionsChanged)
    }

    private val gitForm get() = checkNotNull(git).fixture.let { GitSetupForm(it.url, "main", it.username, it.password) }

    val gitSetup: GitSyncSetup by lazy {
        GitSyncSetup(checkNotNull(gitConnection), library.coordination, library.secure, prompt, null, File(root, "setup"), gitEngine)
    }

    /** As the Git screens do it. The answer is the recovery code. */
    suspend fun createGitLibrary(): String {
        check(gitSetup.inspect(gitForm) == GitInspection.Empty)
        return gitSetup.createLibrary(gitForm, GitLibraryMode.ENCRYPTED, confirmedPrivate = true).recoveryCode.text.also { library.sync.connectionsChanged() }
    }

    suspend fun joinGitLibrary(code: String) {
        val found = gitSetup.inspect(gitForm) as GitInspection.Library
        gitSetup.connect(gitForm, found.datasetId, found.mode, code)
        library.sync.connectionsChanged()
    }

    /** The process ends, and another one opens the same files. */
    fun relaunch(): CloudDevice {
        scope.cancel()
        library.scope.cancel()
        return CloudDevice(server, root, secrets, git)
    }

    override fun close() {
        scope.cancelAndWait()
        library.close()
    }
}
