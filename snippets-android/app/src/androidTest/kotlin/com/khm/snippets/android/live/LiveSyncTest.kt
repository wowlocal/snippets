package com.khm.snippets.android.live

import android.net.ConnectivityManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultWait
import com.khm.snippets.android.feature.git.GitTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.android.platform.sync.WorkManagerSyncSchedule
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Installations that sync through a real `git http-backend`: the whole app, its files and its
 * Keystore. Run through `tools/git-host/run.sh`; skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class LiveSyncTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun host() = GitHost.assumeReachable()

    /** Nothing scheduled by a test runs after it, and the device keeps its network. */
    @After
    fun leaveNothing() {
        WorkManagerSyncSchedule(instrumentation.targetContext).setOn(false)
        shell("cmd connectivity airplane-mode disable")
    }

    private fun shell(command: String) = instrumentation.uiAutomation.executeShellCommand(command).close()

    // region Hands

    private fun LiveApp.write(name: String, body: String, isSecure: Boolean = false): UUID = runBlocking {
        val id = (container.library.create(NewSnippet(name = name, content = body)) as Outcome.Success).value
        if (isSecure) assertTrue(container.vault.makeSecure(id) is VaultResult.Success)
        id
    }

    private fun LiveApp.edit(id: UUID, body: String) = runBlocking {
        if (entry(id)!!.isSecure) {
            assertTrue(container.vault.reveal(id) is VaultResult.Success)
            assertTrue(container.vault.updateBody(id, body) is VaultResult.Success)
        } else {
            assertTrue(container.library.update(id, SnippetEdit(content = body)) is Outcome.Success)
        }
        container.library.flush()
    }

    private fun LiveApp.entry(id: UUID): LibraryEntry? = container.library.snapshot.value.entry(id)

    private fun LiveApp.body(entry: LibraryEntry): String =
        if (entry.isSecure) runBlocking { (container.vault.reveal(entry.id) as VaultResult.Success).value } else entry.snippet.content

    private fun LiveApp.bodies(): List<String> = entries().map { body(it) }.sorted()

    private fun LiveApp.sync() {
        val result = runBlocking { container.sync.syncNow() }
        assertEquals("${container.sync.status.value}", Outcome.Success(Unit), result)
    }

    private fun LiveApp.state(): SyncState = container.sync.status.value.state

    /** A new library with this installation in sync with it. @return its code. */
    private fun LiveApp.createLibrary(repository: GitHost.Repository): String {
        launch().openGit()
        return create(repository).also { switchNow() }
    }

    private fun LiveApp.join(repository: GitHost.Repository, code: String) {
        launch().openGit()
        connect(repository)
        waitFor(GitTags.CODE_ENTRY)
        enterCode(code)
        switchNow()
    }

    private fun GitHost.Repository.commits() = git("rev-list", "--count", "main").toInt()

    // endregion

    @Test
    fun twoInstallationsShareOrdinaryAndSecureSnippetsAndKeepBothSidesOfAConflict() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { first ->
            first.launch()
            val before = first.write("Before", "was here before sync")
            val code = first.createLibrary(repository)
            val greeting = first.write("Greeting", "hello")
            val token = first.write("Token", "s3cret", isSecure = true)
            first.sync()
            first.leave()

            LiveApp(rule).use { second ->
                second.launch()
                second.write("Own", "from the second")
                second.join(repository, code)
                second.waitUntil("everything has come") { second.entries().size == 4 }
                assertTrue(second.entry(before) != null && second.entry(token)!!.isSecure)
                assertEquals(listOf("from the second", "hello", "s3cret", "was here before sync"), second.bodies())
                assertFalse("the body is on the disk", "s3cret" in second.everythingOnDisk())

                second.edit(greeting, "hello, second")
                second.edit(token, "s3cret, second")
                second.sync()
                first.sync()
                assertEquals(second.bodies(), first.bodies())
                assertEquals("s3cret, second", first.body(first.entry(token)!!))
                first.edit(greeting, "hello, first")
                first.sync()
                second.sync()
                assertEquals("hello, first", second.entry(greeting)!!.snippet.content)

                // The same snippet on both, neither knowing of the other.
                first.edit(greeting, "one text")
                second.edit(greeting, "another text")
                first.sync()
                second.sync()
                first.sync()
                second.sync()
                for (app in listOf(first, second)) assertTrue(app.bodies().containsAll(listOf("one text", "another text")))
                assertEquals(first.bodies(), second.bodies())

                // And a secure one: both texts need the vault, so sync waits until somebody opens it.
                first.edit(token, "one secret")
                second.edit(token, "another secret")
                first.sync()
                runBlocking { second.container.vault.lock(VaultLockCause.Manual) }
                assertTrue(runBlocking { second.container.sync.syncNow() } is Outcome.Failure)
                assertEquals(SyncState.WaitingForVault(VaultWait.SecureConflict), second.state())
                second.body(second.entry(token)!!)
                second.sync()
                first.sync()
                second.sync()
                for (app in listOf(first, second)) assertTrue(app.bodies().containsAll(listOf("one secret", "another secret")))
                assertEquals(first.bodies(), second.bodies())

                // A deletion.
                assertTrue(runBlocking { first.container.library.delete(before) } is Outcome.Success)
                first.sync()
                second.sync()
                assertEquals(null, second.entry(before))
            }
        }
    }

    @Test
    fun whatWasWrittenOfflineGoesOutByItselfWhenTheHostAnswersAgain() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            app.createLibrary(repository)
            repository.fault("drop", times = 1_000)
            app.write("Offline", "written offline")
            assertTrue(runBlocking { app.container.sync.syncNow() } is Outcome.Failure)
            assertTrue("${app.state()}", app.state() is SyncState.Offline)
            app.waitFor(hasTestTag(GitTags.SCREEN))
            val before = repository.commits()
            repository.heal()
            app.waitUntil("it was sent without being asked") { app.state() is SyncState.Idle && repository.commits() > before }
        }
    }

    @Test
    fun aChangeIsPushedAfterTheAppWasLeftOnceThereIsANetwork() {
        val repository = GitHost.newRepository()
        val work = WorkManager.getInstance(instrumentation.targetContext)
        fun states(name: String) = work.getWorkInfosForUniqueWork(name).get().map { it.state }
        LiveApp(rule, schedule = null).use { app ->
            app.createLibrary(repository)
            app.sync()
            app.waitUntil("the check is scheduled") { states(WorkManagerSyncSchedule.CHECK) == listOf(WorkInfo.State.ENQUEUED) }
            var before = repository.commits()
            // An automatic round would wait for 30 seconds.
            app.write("Late", "written right before Home")
            app.activity.moveToState(Lifecycle.State.CREATED)
            app.waitUntil("pushed from the background") { repository.commits() > before }
            app.waitUntil("and done") { states(WorkManagerSyncSchedule.PUSH) == listOf(WorkInfo.State.SUCCEEDED) }

            app.activity.moveToState(Lifecycle.State.RESUMED)
            app.sync()
            shell("cmd connectivity airplane-mode enable")
            try {
                // The command returns before the last network has gone; on API 28 that takes a moment.
                val connectivity = instrumentation.targetContext.getSystemService(ConnectivityManager::class.java)
                app.waitUntil("there is no network") { connectivity.activeNetwork == null }
                app.write("Later", "written in a tunnel")
                before = repository.commits()
                app.activity.moveToState(Lifecycle.State.CREATED)
                app.waitUntil("it waits for the network") { states(WorkManagerSyncSchedule.PUSH) == listOf(WorkInfo.State.ENQUEUED) }
                Thread.sleep(QUIET_MILLIS)
                assertEquals(before, repository.commits())
            } finally {
                shell("cmd connectivity airplane-mode disable")
            }
            app.waitUntil("pushed when there was one", NETWORK_MILLIS) { repository.commits() > before }

            app.activity.moveToState(Lifecycle.State.RESUMED)
            assertTrue(runBlocking { app.container.sync.setEnabled(false) } is Outcome.Success)
            app.waitUntil("nothing is scheduled any more") {
                (states(WorkManagerSyncSchedule.CHECK) + states(WorkManagerSyncSchedule.PUSH)).all { it.isFinished }
            }
        }
    }

    /** The process ends while the push is on its way, before the host has it and after. */
    @Test
    fun aProcessThatDiesInARoundLosesAndDoublesNothing() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            val code = app.createLibrary(repository)
            val token = app.write("Token", "s3cret", isSecure = true)
            val greeting = app.write("Greeting", "hello")
            app.sync()
            for (kind in listOf("delay", "drop", "drop-answer")) {
                repository.fault(kind, match = "POST git-receive-pack", seconds = 2.0)
                app.edit(greeting, "edited, $kind")
                app.edit(token, "s3cret, $kind")
                app.write("New", "new, $kind")
                repository.requests()
                app.container.appScope.launch { app.container.sync.syncNow() }
                app.waitUntil("the push is on its way ($kind)") { "POST git-receive-pack" in repository.requests() }
                app.launch()
                app.waitUntil("the next process is in sync ($kind)") { app.state() is SyncState.Idle }
                repository.heal()
                app.sync()
            }
            val expected = listOf("edited, drop-answer", "new, delay", "new, drop", "new, drop-answer", "s3cret, drop-answer")
            assertEquals(expected, app.bodies())
            app.leave()
            LiveApp(rule).use { other ->
                other.join(repository, code)
                other.waitUntil("everything has come") { other.entries().size == expected.size }
                assertEquals(expected, other.bodies())
            }
        }
    }

    @Test
    fun syncIsTurnedOffAndOnInItsPane() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            app.createLibrary(repository)
            app.write("One", "one")
            app.sync()
            app.press(TestTags.TOPBAR_BACK)
            app.press(TestTags.settingsRow("sync-enabled"))
            app.waitFor(hasText("Off. Your snippets stay on this device."))
            assertFalse(app.container.sync.status.value.isEnabled)
            val before = repository.commits()
            app.write("Two", "two")
            // Off is also off for the next process.
            app.launch().openSyncPane()
            app.waitFor(hasText("Off. Your snippets stay on this device."))
            assertEquals(before, repository.commits())
            app.press(TestTags.settingsRow("sync-enabled"))
            app.waitFor(SyncTags.DIALOG_SWITCH)
            app.press(TestTags.DIALOG_CONFIRM)
            app.waitUntil("sync is on and sent it") { app.state() is SyncState.Idle && repository.commits() > before }
            assertEquals(listOf("one", "two"), app.bodies())
        }
    }

    @Test
    fun keysReplacedElsewhereStopSyncUntilTheNewCodeAndLoseNothing() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { first ->
            val code = first.createLibrary(repository)
            val token = first.write("Token", "s3cret", isSecure = true)
            first.sync()
            first.leave()
            LiveApp(rule).use { second ->
                second.join(repository, code)
                second.waitUntil("the token has come") { second.entry(token) != null }
                second.leave()

                first.launch().openGit()
                first.press(GitTags.ROW_REPLACE_KEYS)
                first.waitFor(GitTags.DIALOG_REPLACE_KEYS)
                first.press(TestTags.DIALOG_CONFIRM)
                val newCode = first.takeCode()
                first.status("Keys replaced. Reconnect your other devices with the new recovery code.")
                first.write("After", "written after the replacement")
                first.sync()
                first.leave()

                second.launch()
                second.edit(token, "edited before it knew")
                second.write("Own", "written before it knew")
                second.waitUntil("it noticed") { second.state() == SyncState.NeedsAttention(SyncFailureCode("git_library_replaced")) }
                second.openGit()
                second.press(GitTags.ROW_RECONNECT)
                second.waitFor(GitTags.DIALOG_REPLACEMENT)
                second.press(TestTags.DIALOG_CONFIRM)
                second.waitFor(GitTags.CODE_ENTRY)
                second.enterCode(newCode)
                second.status("Connected.")
                // Sealed anew by the one and edited by the other: only an open vault can compare them.
                second.waitUntil("everything else is merged") {
                    second.state() == SyncState.WaitingForVault(VaultWait.SecureConflict) && second.entries().size == 3
                }
                second.body(second.entry(token)!!)
                second.sync()
                // The copy of the other text is secure, too: the first one needs its open vault for it.
                runBlocking { first.container.sync.syncNow() }
                first.body(first.entry(token)!!)
                first.sync()
                // The new library has no common history with the old one, so both texts of the token stay.
                val expected = listOf("edited before it knew", "s3cret", "written after the replacement", "written before it knew")
                assertEquals(expected, second.bodies())
                assertEquals(expected, first.bodies())
            }
        }
    }

    @Test
    fun aLibraryFileThatIsGoneIsFetchedAgain() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            app.createLibrary(repository)
            val token = app.write("Token", "s3cret", isSecure = true)
            app.write("One", "one")
            app.sync()
            app.loseLibrary()
            app.startEmpty("Start Empty and Fetch from Sync")
            app.waitUntil("everything is back") { app.state() is SyncState.Idle && app.entries().size == 2 }
            assertEquals(listOf("one", "s3cret"), app.bodies())
            app.write("Two", "two")
            app.sync()
            app.launch()
            assertEquals("nothing was deleted anywhere", listOf("one", "s3cret", "two"), app.bodies())
            assertTrue(app.entry(token)!!.isSecure)
        }
    }

    @Test
    fun aLibraryFileThatIsGoneIsReplacedByAnEmptyOneWithoutAConnection() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            app.createLibrary(repository)
            app.write("One", "one")
            app.sync()
            runBlocking {
                assertTrue(app.container.sync.setEnabled(false) is Outcome.Success)
                app.container.gitSetup.disconnect()
                app.container.sync.connectionsChanged()
            }
            val before = repository.commits()
            app.loseLibrary()
            app.startEmpty("Start with an Empty Library")
            app.waitUntil("empty") { app.container.library.snapshot.value.availability == LibraryAvailability.Ready }
            assertEquals(emptyList<String>(), app.bodies())
            app.write("New", "new")
            app.launch()
            assertEquals(listOf("new"), app.bodies())
            assertEquals(before, repository.commits())
        }
    }

    @Test
    fun aDamagedLibraryFileIsKeptAndEverythingIsFetchedAgain() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            app.createLibrary(repository)
            app.write("Token", "s3cret", isSecure = true)
            app.write("One", "one")
            app.sync()
            app.loseLibrary { it.writeText("{damaged") }
            app.startEmpty("Start Empty and Fetch from Sync")
            app.waitUntil("everything is back") { app.state() is SyncState.Idle && app.entries().size == 2 }
            assertEquals(listOf("one", "s3cret"), app.bodies())
            app.write("Two", "two")
            app.sync()
            app.launch()
            assertEquals("nothing was deleted anywhere", listOf("one", "s3cret", "two"), app.bodies())
            assertTrue(app.root.listFiles()!!.any { it.name.startsWith("snippets.json.corrupt-") && it.readText() == "{damaged" })
        }
    }

    /** Nobody comes to the front in a process that WorkManager started, and its next attempt runs in the same one. */
    @Test
    fun workOpensALibraryThatDidNotOpenWhenTheProcessStarted() {
        val repository = GitHost.newRepository()
        LiveApp(rule).use { app ->
            app.createLibrary(repository)
            app.sync()
            val before = repository.commits()
            app.write("Late", "typed before leaving")
            runBlocking { app.container.library.flush() }
            app.stop()
            runBlocking { app.diagnostics.deleteAll() }
            app.prepare(isLocked = true)
            app.waitUntil("it could not be opened") { app.diagnostics.events.any { it is DiagnosticEvent.StorageFailure } }
            assertEquals(LibraryAvailability.Loading, app.container.library.snapshot.value.availability)
            app.disk.isLocked = false
            assertTrue(runBlocking { app.backends.runSyncTask(SyncTask.PushChanges) })
            assertEquals(LibraryAvailability.Ready, app.container.library.snapshot.value.availability)
            assertTrue(repository.commits() > before)
        }
    }

    /** The process ends here. */
    private fun LiveApp.stop() {
        leave()
        disk.isFull = true
        container.appScope.cancel()
    }

    private fun LiveApp.loseLibrary(damage: (File) -> Unit = { assertTrue(it.delete()) }) {
        stop()
        damage(File(root, "snippets.json"))
        launch()
        waitForText(LibraryTags.EMPTY_AREA + TestTags.Empty.TITLE, "Library Recovery Required")
    }

    private fun LiveApp.startEmpty(label: String) {
        rule.onNode(hasText(label)).performScrollTo()
        press(LibraryTags.EMPTY_AREA + TestTags.Empty.ACTION_2)
        waitFor("dialog.start-empty")
        press(TestTags.DIALOG_CONFIRM)
    }

    private companion object {
        const val QUIET_MILLIS = 3_000L

        /** The system takes its time to find the network again. */
        const val NETWORK_MILLIS = 60_000L
    }
}
