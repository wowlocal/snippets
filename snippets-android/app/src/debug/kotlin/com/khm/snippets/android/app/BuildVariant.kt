package com.khm.snippets.android.app

import android.content.Intent
import android.os.StrictMode
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import kotlinx.coroutines.launch
import java.io.File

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
            if (options.reset) appScope.launch { settings.resetHints() }
        }
    }

    /** The real library in an empty folder that the next launch empties again, with a key that dies with the process. */
    private fun throwawayContainer(application: SnippetsApplication): AppContainer {
        val container = AppContainer(application) { services ->
            val root = File(services.context.cacheDir, "UiTesting/${System.nanoTime()}")
            // Also the one launch that may use a Git server on the development machine.
            val git = GitServices(services.secrets, File(root, "Git"), File(root, "GitScratch"), allowsLoopback = true)
            CoreBackends(services, root = File(root, "Library"), vaultKeys = InMemoryVaultKeyStore(), git = git)
        }
        container.authenticator.scripted = FakeDeviceAuthenticator()
        container.appScope.launch(container.dispatchers.io) {
            // Folders of earlier launches; this one's name is newer.
            File(application.cacheDir, "UiTesting").listFiles().orEmpty().sortedBy { it.lastModified() }.dropLast(1).forEach { it.deleteRecursively() }
        }
        container.open()
        return container
    }

    private const val MILLIS_PER_SECOND = 1_000L
}
