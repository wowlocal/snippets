package com.khm.snippets.android.live

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.StrictMode
import android.os.SystemClock
import android.os.strictmode.Violation
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.AppDiagnostics
import com.khm.snippets.android.app.CoreBackends
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.fake.FakeAppSettings
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.security.KeystoreKeys
import com.khm.snippets.android.platform.security.KeystoreSecretStore
import com.khm.snippets.android.platform.security.KeystoreSshSigner
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.platform.sync.SyncSchedule
import com.khm.snippets.android.platform.sync.WorkManagerSyncSchedule
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.VaultKeyStore
import java.io.File
import java.io.IOException
import java.util.Collections
import kotlinx.coroutines.cancel

/** A disk that can be full, for `snippets.json` only. While it [isLocked] the library does not open. */
internal class FullDisk(@Volatile var isLocked: Boolean = false) : DurableFileIo by DurableFileIo.Default {
    @Volatile var isFull = false
    override fun read(file: File): FileRead {
        // Not an `IOException`: to the store that is a damaged file, and it opens quarantined.
        if (isLocked && file.name == "snippets.json") throw SecurityException("the storage is not ready yet")
        return DurableFileIo.Default.read(file)
    }
    override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) {
        if (isFull && destination.name == "snippets.json") throw IOException("no space left")
        DurableFileIo.Default.writeAtomically(data, destination, temporaryDirectory)
    }
}

/** Work that outlives a test would run in the next one. */
internal object NoSchedule : SyncSchedule {
    override fun setOn(isOn: Boolean) = Unit
    override fun pushSoon() = Unit
}

/**
 * The real activity on the real library, in a storage root of its own. [launch] again is a new
 * process on the same files: a fresh container, nothing carried over in memory.
 *
 * @param keys Null: the Android Keystore.
 * @param schedule Null: WorkManager, whose work runs in the container that is the application's then.
 */
internal class LiveApp(
    val rule: ComposeTestRule,
    private val keys: VaultKeyStore? = InMemoryVaultKeyStore(),
    private val schedule: SyncSchedule? = NoSchedule,
) : AutoCloseable {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    val root = File(application.cacheDir, "live-${System.nanoTime()}")
    var disk = FullDisk()
        private set
    val owner = FakeDeviceAuthenticator()

    /** The installation's SSH key, in the Android Keystore. */
    val sshKey = KeystoreSshSigner("snippets.test.ssh-${System.nanoTime()}")
    val diagnostics = FakeDiagnosticsArchive()
    lateinit var container: AppContainer
        private set
    val backends: CoreBackends get() = container.backends as CoreBackends
    private var scenario: ActivityScenario<MainActivity>? = null
    val activity: ActivityScenario<MainActivity> get() = checkNotNull(scenario)

    /** A new graph on the same files. @param systemPrompt The real prompt instead of the scripted one. */
    fun prepare(systemPrompt: Boolean = false, isLocked: Boolean = false): LiveApp = apply {
        scenario?.close()
        scenario = null
        // The process before is gone, and with it whatever it would still have written.
        disk.isFull = true
        disk = FullDisk(isLocked)
        instrumentation.runOnMainSync {
            val previous = if (::container.isInitialized) container else null
            container = AppContainer(application, memoryDiagnostics = AppDiagnostics(diagnostics, diagnostics)) { services ->
                // Real keys in the Android Keystore, in a folder and under a name of this app only.
                val secrets = KeystoreSecretStore(File(root, "Secrets"), diagnostics, KeystoreKeys(), "snippets.test.secrets")
                CoreBackends(
                    services, root = root, vaultKeys = keys, settings = FakeAppSettings(), io = disk, backupIterations = 1_000,
                    schedule = schedule ?: WorkManagerSyncSchedule(services.context),
                    git = GitServices(secrets, File(root, "Git"), File(root, "GitScratch"), allowsLoopback = true, signer = sshKey),
                )
            }
            previous?.appScope?.cancel()
            if (!systemPrompt) container.authenticator.scripted = owner
            application.replaceContainer(container)
            container.open()
        }
    }

    fun launch(intent: Intent = Intent(application, MainActivity::class.java), systemPrompt: Boolean = false): LiveApp = apply {
        prepare(systemPrompt)
        scenario = ActivityScenario.launch(intent.setClass(application, MainActivity::class.java))
        rule.waitUntil(TIMEOUT) { container.library.snapshot.value.availability != LibraryAvailability.Loading }
    }

    /**
     * Turns the screen and returns when the new activity is there. The rule must not be used in
     * between: it waits, without a limit, for a frame of the window it saw first, and the frame
     * never comes when the turn has just closed that window (`waitForNextChoreographerFrame`).
     */
    fun turnToLandscape() {
        var before: Activity? = null
        activity.onActivity {
            before = it
            it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        val deadline = SystemClock.uptimeMillis() + TIMEOUT
        while (true) {
            var turned = false
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                turned = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).any {
                    it !== before && it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                        it.window.decorView.isAttachedToWindow
                }
            }
            if (turned) return
            if (SystemClock.uptimeMillis() > deadline) throw AssertionError("The screen did not turn.")
            Thread.sleep(20)
        }
    }

    /** Its window goes, so that another installation can have the screen. */
    fun leave() {
        scenario?.close()
        scenario = null
    }

    fun entries() = container.library.snapshot.value.entries

    /** What a process that starts now would find. */
    fun disk(): List<Snippet> = File(root, "snippets.json").let { if (it.exists()) SnippetLibraryCodec.decode(it.readBytes()) else emptyList() }

    fun everythingOnDisk(): String = root.walk().filter { it.isFile }.joinToString("\n") { it.readText(Charsets.ISO_8859_1) }

    fun node(tag: String): SemanticsNodeInteraction = rule.onNodeWithTag(tag, useUnmergedTree = true)

    fun waitFor(tag: String) = waitFor(hasTestTag(tag))

    fun waitFor(matcher: SemanticsMatcher) = try {
        // No root is not an error here: an activity that is being made again has none for a while.
        rule.waitUntil(TIMEOUT) { rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }
    } catch (timeout: ComposeTimeoutException) {
        throw AssertionError("${matcher.description} did not appear. On screen: ${tagsOnScreen()}", timeout)
    }

    /** Tags and places only: a text could be a code or a secret. */
    private fun tagsOnScreen(): String = rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.TestTag), useUnmergedTree = true)
        .fetchSemanticsNodes(atLeastOneRootRequired = false).joinToString { "${it.config[SemanticsProperties.TestTag]} ${it.boundsInWindow}" }

    fun waitForText(tag: String, text: String) = waitFor(hasTestTag(tag) and hasText(text))

    fun waitUntil(what: String, timeoutMillis: Long = TIMEOUT, condition: () -> Boolean) = try {
        rule.waitUntil(what, timeoutMillis, condition)
    } catch (timeout: ComposeTimeoutException) {
        throw AssertionError("$what: ${container.sync.status.value.state}, ${entries().size} snippets", timeout)
    }

    fun tap(tag: String) {
        waitFor(tag)
        node(tag).performClick()
    }

    fun type(tag: String, text: String) {
        waitFor(tag)
        node(tag).performTextReplacement(text)
    }

    fun toDetails() = tap(EditorTags.TAB_DETAILS)

    override fun close() {
        scenario?.close()
        root.deleteRecursively()
        sshKey.delete()
    }

    companion object {
        const val TIMEOUT = 10_000L
    }
}

/** Collects what this app does on the main thread that belongs elsewhere: files, and nothing the platform does by itself. */
internal class MainThreadWatch : AutoCloseable {
    private val found = Collections.synchronizedList(ArrayList<Violation>())
    private lateinit var before: StrictMode.ThreadPolicy

    init {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            before = StrictMode.getThreadPolicy()
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites().detectNetwork().detectCustomSlowCalls()
                    .penaltyListener({ it.run() }, { violation -> found += violation }).build(),
            )
        }
    }

    /**
     * Commits a violation and waits until it was noticed: an empty [ours] means nothing without
     * that. Forgets what was found so far.
     */
    fun proveItself(file: File) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { file.exists() || file.createNewFile() }
        val deadline = System.currentTimeMillis() + LiveApp.TIMEOUT
        while (synchronized(found) { found.isEmpty() }) {
            check(System.currentTimeMillis() < deadline) { "StrictMode does not report to the test" }
            Thread.sleep(REPORT_MILLIS)
        }
        settle()
        found.clear()
    }

    /** StrictMode reports what a main-thread message did after the message has ended. */
    private fun settle() {
        repeat(3) { InstrumentationRegistry.getInstrumentation().runOnMainSync { } }
        Thread.sleep(REPORT_MILLIS * 5)
    }

    /** One line per place in the app's own code. */
    fun ours(): List<String> = settle().let { synchronized(found) { found.toList() } }
        .mapNotNull { violation -> violation.stackTrace.firstOrNull { it.className.startsWith("com.khm.snippets") }?.let { "${violation.javaClass.simpleName} at $it" } }
        .distinct()

    override fun close() = InstrumentationRegistry.getInstrumentation().runOnMainSync { StrictMode.setThreadPolicy(before) }

    private companion object {
        const val REPORT_MILLIS = 100L
    }
}
