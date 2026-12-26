package com.khm.snippets.android.app

import android.content.Intent
import android.os.StrictMode
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.security.KeystoreSshSigner
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.testing.MemorySecretStore
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import java.io.File
import kotlinx.coroutines.launch

/**
 * What differs between build types. Debug builds log what blocks the main thread or leaks, and
 * read the launch extras of tests and of the demo ([LaunchOptionsReader]).
 */
object BuildVariant {
    fun onProcessStart() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls().penaltyLog().build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder().detectActivityLeaks().detectLeakedClosableObjects().detectLeakedRegistrationObjects().penaltyLog().build(),
        )
    }

    /** Applies the extras of the first activity of a container, before the activity uses it. */
    fun onLaunch(application: SnippetsApplication, intent: Intent?) {
        if (!application.container.beginLaunch()) return
        val options = LaunchOptionsReader.read(intent)
        if (options.seed != null) {
            if (application.container.fakesOrNull == null) application.replaceContainer(demoContainer(application))
            application.container.fakes.seed(options.seed)
        } else if (options.reset) {
            application.replaceContainer(throwawayContainer(application))
        }
        application.container.apply {
            beginLaunch()
            if (options.authAnswer != null) {
                val scripted = authenticator.scripted as? FakeDeviceAuthenticator ?: FakeDeviceAuthenticator().also { authenticator.scripted = it }
                scripted.answer = options.authAnswer
            }
            if (options.secureClipSeconds != null) clipboard.secureClipLifetimeMillis = options.secureClipSeconds * MILLIS_PER_SECOND
            if (options.recoveryClipSeconds != null) clipboard.secretClipLifetimeMillis = options.recoveryClipSeconds * MILLIS_PER_SECOND
            if (options.reset) appScope.launch { settings.resetHints() }
        }
    }

    /** The real library in an empty folder that the next launch empties again. The vault key, Git keys and tokens die with the process. */
    private fun throwawayContainer(application: SnippetsApplication): AppContainer {
        val container = AppContainer(application) { services ->
            val root = File(services.context.cacheDir, "UiTesting/${System.nanoTime()}")
            val secrets = MemorySecretStore()
            // Also the one launch that may use a Git server on the development machine.
            val git = GitServices(secrets, File(root, "Git"), File(root, "GitScratch"), allowsLoopback = true, signer = KeystoreSshSigner(TEST_SSH_KEY))
            CoreBackends(services, root = File(root, "Library"), vaultKeys = InMemoryVaultKeyStore(), git = git, secrets = lazyOf(secrets))
        }
        container.authenticator.scripted = FakeDeviceAuthenticator()
        container.appScope.launch(container.dispatchers.io) {
            // Folders of earlier launches; this one's name is newer.
            File(application.cacheDir, "UiTesting").listFiles().orEmpty().sortedBy { it.lastModified() }.dropLast(1).forEach { it.deleteRecursively() }
        }
        container.open()
        return container
    }

    /** Not the key of this device, which an earlier use of the app may have put on a server. */
    private const val TEST_SSH_KEY = "snippets.ui-testing.ssh"
    private const val MILLIS_PER_SECOND = 1_000L
}
