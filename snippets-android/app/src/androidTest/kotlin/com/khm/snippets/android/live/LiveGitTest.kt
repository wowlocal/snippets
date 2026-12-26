package com.khm.snippets.android.live

import android.content.pm.ActivityInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.feature.git.GitTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.git.GitSyncRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * The Git screens on the real setup, storage and Keystore, against a real `git http-backend` and a
 * real `sshd` on the development machine. Run through `tools/git-host/run.sh`; skipped otherwise.
 */
@RunWith(AndroidJUnit4::class)
class LiveGitTest {
    @get:Rule val rule = createEmptyComposeRule()

    @Before
    fun host() = GitHost.assumeReachable()

    // region Hands

    private fun installation(): LiveApp {
        lateinit var app: LiveApp
        app = LiveApp(rule) { LiveSync(java.io.File(app.root, "SyncCache")) }
        return app
    }

    private fun LiveApp.openGit() {
        waitUntil("the shortcut is heard") { container.shortcuts.dispatchOnMain(this) }
        waitFor(SettingsTags.SCREEN)
        tap(TestTags.settingsRow("sync"))
        waitFor(SyncTags.SCREEN)
        tap(TestTags.settingsRow("provider"))
        waitFor(GitTags.SCREEN)
        waitUntil("the saved connection is read") {
            rule.onAllNodes(hasTestTag(GitTags.REPOSITORY), true).fetchSemanticsNodes().isNotEmpty() ||
                rule.onAllNodes(hasTestTag(GitTags.SUMMARY), true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun com.khm.snippets.android.platform.ShortcutRouter.dispatchOnMain(app: LiveApp): Boolean {
        var heard = false
        app.instrumentation.runOnMainSync { heard = dispatch(AppShortcut.Settings) }
        return heard
    }

    private fun LiveApp.fill(tag: String, text: String) {
        waitFor(tag)
        rule.onNode(hasTestTag(tag)).performScrollTo().performTextReplacement(text)
    }

    private fun LiveApp.press(tag: String) {
        waitFor(tag)
        val node = rule.onNode(hasTestTag(tag), useUnmergedTree = true)
        try {
            node.performScrollTo()
        } catch (_: AssertionError) {
            // Not in a scrolling container.
        }
        node.performClick()
    }

    private fun LiveApp.connect(repository: GitHost.Repository, token: String = repository.token) {
        fill(GitTags.REPOSITORY, repository.url)
        fill(GitTags.USERNAME, repository.username)
        fill(GitTags.TOKEN, token)
        press(GitTags.CONNECT)
    }

    /** The code on the screen; says that it is saved. */
    private fun LiveApp.takeCode(): String {
        waitFor(GitTags.CODE_SHOW)
        waitFor(TestTags.SECRET_CODE)
        val code = shownCode()
        press(TestTags.SECRET_DONE)
        return code
    }

    /** The device's public key below it is a secret block, too. */
    private fun LiveApp.shownCode(): String = rule.onNode(
        hasTestTag(TestTags.SECRET_CODE) and hasAnyAncestor(hasTestTag(GitTags.CODE_SHOW)), useUnmergedTree = true,
    ).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.single().text

    private fun LiveApp.textOf(tag: String): String =
        rule.onNode(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.joinToString { it.text }

    private fun LiveApp.enterCode(code: String) {
        fill(GitTags.CODE_ENTRY_FIELD, code)
        press(GitTags.CODE_ENTRY_SUBMIT)
    }

    private fun LiveApp.create(repository: GitHost.Repository): String {
        connect(repository)
        waitFor(GitTags.DIALOG_MODE)
        press(TestTags.DIALOG_CONFIRM)
        return takeCode()
    }

    private fun LiveApp.switchNow() {
        waitFor(SyncTags.DIALOG_SWITCH)
        press(TestTags.DIALOG_CONFIRM)
        waitUntil("Git syncs") { container.sync.status.value.isActive(SyncProviderKind.Git) }
        waitFor(GitTags.ROW_SYNC)
    }

    private fun LiveApp.status(text: String) = waitFor(hasTestTag(GitTags.STATUS) and hasText(text))

    private fun LiveApp.problem(code: String) = waitFor(TestTags.problem(GitTags.AREA, code))

    /** The code opens the library's envelope: what a new device would do with it. */
    private fun opens(repository: GitHost.Repository, code: String): Boolean {
        val dataset = Regex("\"datasetID\"\\s*:\\s*\"([^\"]+)\"").find(repository.git("show", "main:snippets-sync.json"))!!.groupValues[1]
        val envelope = repository.git("show", "main:keys/recovery.json").toByteArray()
        return try {
            GitSyncRecovery.Kit.fromCode(code, UUID.fromString(dataset)).use { GitSyncRecovery.open(envelope, it).isNotEmpty() }
        } catch (_: GitSyncRecovery.Failure) {
            false
        }
    }

    // endregion

    @Test
    fun aLibraryIsCreatedHereAndJoinedByASecondInstallationThatFollowsItsNewKeys() {
        val repository = GitHost.newRepository()
        installation().use { first ->
            first.launch().openGit()
            val code = first.create(repository)
            assertTrue(opens(repository, code))
            assertTrue(repository.files().containsAll(listOf("README.md", "keys/recovery.json", "keys/vault.json", "snippets-sync.json")))
            first.switchNow()
            assertEquals("127.0.0.1/${repository.name} · main", first.textOf(GitTags.SUMMARY_TITLE))
            assertFalse("no code and no token on the disk", first.everythingOnDisk().let { it.contains(code) || it.contains(repository.token) })

            first.leave()
            installation().use { second ->
                second.launch().openGit()
                second.connect(repository)
                second.waitFor(GitTags.CODE_ENTRY)
                second.enterCode(code.dropLast(1) + if (code.last() == '0') '1' else '0')
                second.waitFor(hasText("That is not a valid recovery code. Check it for typos."))
                second.enterCode(code.lowercase())
                second.switchNow()

                // The first installation, which has been running all along, replaces the keys.
                second.leave()
                first.launch().openGit()
                first.press(GitTags.ROW_SWITCH)
                first.switchNow()
                first.press(GitTags.ROW_REPLACE_KEYS)
                first.waitFor(GitTags.DIALOG_REPLACE_KEYS)
                first.press(TestTags.DIALOG_CONFIRM)
                val newCode = first.takeCode()
                assertNotEquals(code, newCode)
                first.status("Keys replaced. Reconnect your other devices with the new recovery code.")
                assertTrue(opens(repository, newCode) && !opens(repository, code))

                first.leave()
                second.launch().openGit()
                second.press(GitTags.ROW_SWITCH)
                second.waitFor(SyncTags.DIALOG_SWITCH)
                second.press(TestTags.DIALOG_CONFIRM)
                second.waitFor(SyncTags.DIALOG_SWITCH_ATTENTION)
                second.press(TestTags.DIALOG_DISMISS)
                second.problem("git_library_replaced")
                second.press(GitTags.ROW_RECONNECT)
                second.waitFor(GitTags.DIALOG_REPLACEMENT)
                second.press(TestTags.DIALOG_CONFIRM)
                second.waitFor(GitTags.CODE_ENTRY)
                second.enterCode(code)
                second.waitFor(hasText("That recovery code does not open this library."))
                second.enterCode(newCode)
                second.status("Connected.")
                second.waitUntil("the replaced library is synced") {
                    second.container.sync.status.value.state is com.khm.snippets.android.data.SyncState.Idle
                }
            }
        }
    }

    @Test
    fun aWrongTokenSaysSoAtItsFieldAndANewOneWorks() {
        val repository = GitHost.newRepository()
        installation().use { app ->
            app.launch().openGit()
            app.connect(repository, token = "not-the-token")
            app.problem("authentication")
            app.press(TestTags.problem(GitTags.AREA, "authentication") + TestTags.Problem.ACTION)
            app.fill(GitTags.TOKEN, repository.token)
            app.press(GitTags.CONNECT)
            app.waitFor(GitTags.DIALOG_MODE)
            app.press(TestTags.DIALOG_DISMISS)
            app.status("Nothing was created.")
            assertFalse(repository.hasBranch())
        }
    }

    @Test
    fun aBranchWithOtherFilesIsLeftAloneAndAnotherUsed() {
        val repository = GitHost.newRepository()
        repository.commit("main", "README.md" to "Hello")
        val head = repository.git("rev-parse", "main")
        installation().use { app ->
            app.launch().openGit()
            app.connect(repository)
            app.waitFor(GitTags.DIALOG_FOREIGN_BRANCH)
            app.press(TestTags.DIALOG_CONFIRM)
            app.waitFor(GitTags.DIALOG_MODE)
            app.press(TestTags.DIALOG_CONFIRM)
            app.takeCode()
            app.waitFor(SyncTags.DIALOG_SWITCH)
            app.press(TestTags.DIALOG_DISMISS)
            assertEquals("127.0.0.1/${repository.name} · snippets", app.textOf(GitTags.SUMMARY_TITLE))
            app.waitFor(hasTestTag(GitTags.SUMMARY_STATUS) and hasText("Not syncing with it yet: tap Switch and Sync."))
            assertEquals(head, repository.git("rev-parse", "main"))
            // Removed and connected again: the key is still here.
            app.press(GitTags.ROW_REMOVE)
            app.waitFor(GitTags.DIALOG_REMOVE)
            app.press(TestTags.DIALOG_CONFIRM)
            app.status("Removed from this device.")
            app.fill(GitTags.BRANCH, "snippets")
            app.connect(repository)
            app.waitFor(SyncTags.DIALOG_SWITCH)
        }
    }

    /**
     * The connection breaks at every request of a creation in turn, before the host has seen the
     * request and after it has carried it out. Whatever happens, a library that exists has been
     * shown its code.
     */
    @Test
    fun aConnectionLostAtAnyStepNeverLosesACode() {
        for (kind in listOf("drop", "drop-answer")) {
            var request = 0
            while (true) {
                val repository = GitHost.newRepository()
                installation().use { app ->
                    app.launch().openGit()
                    repository.fault(kind, skip = request)
                    app.connect(repository)
                    app.waitUntil("a question, a code or a problem ($kind, request $request)") {
                        app.isShown(GitTags.DIALOG_MODE) || app.isShown(TestTags.problem(GitTags.AREA, "unreachable"))
                    }
                    var code: String? = null
                    if (app.isShown(GitTags.DIALOG_MODE)) {
                        app.press(TestTags.DIALOG_CONFIRM)
                        app.waitUntil("a code or a problem ($kind, request $request)") {
                            app.isShown(TestTags.SECRET_CODE) || app.isShown(TestTags.problem(GitTags.AREA, "unreachable"))
                        }
                        if (app.isShown(TestTags.SECRET_CODE)) code = app.takeCode()
                    }
                    if (repository.hasBranch()) {
                        assertNotNull("$kind, request $request: a library without a code", code)
                        assertTrue(opens(repository, code!!))
                    }
                    if (code == null) {
                        // Try Again goes through once the host answers.
                        repository.heal()
                        app.press(TestTags.problem(GitTags.AREA, "unreachable") + TestTags.Problem.ACTION)
                        app.waitUntil("the second attempt") { app.isShown(GitTags.DIALOG_MODE) || app.isShown(GitTags.STATUS) }
                    }
                }
                val broke = repository.requests().size > request
                if (!broke) break
                request += 1
            }
            assertTrue("$kind was tried at $request requests", request >= 3)
        }
    }

    private fun LiveApp.isShown(tag: String): Boolean = rule.onAllNodes(hasTestTag(tag), true).fetchSemanticsNodes().isNotEmpty()

    /** The push is on its way when the device is turned, the app left and its activity destroyed. */
    @Test
    fun turningLeavingAndRecreatingDuringThePushStillShowsTheCode() {
        val repository = GitHost.newRepository()
        installation().use { app ->
            app.launch().openGit()
            app.connect(repository)
            app.waitFor(GitTags.DIALOG_MODE)
            repository.fault("delay", match = "POST git-receive-pack", seconds = 4.0)
            app.press(TestTags.DIALOG_CONFIRM)
            app.waitFor(TestTags.progressStep(2))
            rule.onNode(hasTestTag(TestTags.TOPBAR_BACK)).assertIsNotEnabled()
            app.activity.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            app.waitFor(GitTags.SCREEN)
            app.activity.recreate()
            app.waitFor(GitTags.SCREEN)
            app.activity.moveToState(Lifecycle.State.CREATED)
            app.waitUntil("the library is there") { repository.hasBranch() && app.container.gitCodes.request.value != null }
            app.activity.moveToState(Lifecycle.State.RESUMED)
            app.waitFor(TestTags.SECRET_CODE)
            app.activity.recreate()
            app.waitFor(TestTags.SECRET_CODE)
            app.activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            app.waitFor(TestTags.SECRET_CODE)
            val code = app.takeCode()
            assertTrue(opens(repository, code))
            app.status("Connected.")
        }
    }

    @Test
    fun aProcessThatDiesWithTheCodeOnScreenSaysSoAndMakesANewOne() {
        val repository = GitHost.newRepository()
        installation().use { app ->
            app.launch().openGit()
            app.connect(repository)
            app.waitFor(GitTags.DIALOG_MODE)
            app.press(TestTags.DIALOG_CONFIRM)
            app.waitFor(TestTags.SECRET_CODE)
            val lost = app.shownCode()

            app.launch().openGit()
            app.problem("code_not_shown")
            assertNull(app.container.gitCodes.request.value)
            app.press(TestTags.problem(GitTags.AREA, "code_not_shown") + TestTags.Problem.ACTION)
            app.waitFor(GitTags.DIALOG_NEW_CODE)
            app.press(TestTags.DIALOG_CONFIRM)
            val code = app.takeCode()
            assertNotEquals(lost, code)
            assertTrue(opens(repository, code) && !opens(repository, lost))
            app.waitUntil("the card has gone") { !app.isShown(TestTags.problem(GitTags.AREA, "code_not_shown")) }
        }
    }

    /** JSch on Conscrypt with a key that never leaves the Keystore. */
    @Test
    fun sshAsksForTrustOnceAndAgainWhenTheHostKeyChanges() {
        val repository = GitHost.newRepository()
        GitHost.authorize("")
        val fingerprint = GitHost.newHostKey()
        installation().use { app ->
            app.launch().openGit()
            app.fill(GitTags.REPOSITORY, repository.ssh)
            app.waitFor(GitTags.SSH_PUBLIC_KEY)
            assertFalse(app.isShown(GitTags.TOKEN))
            app.press(GitTags.CONNECT)
            app.waitFor(GitTags.HOST_KEY)
            assertEquals(fingerprint, app.shownFingerprint(GitTags.HOST_KEY_FINGERPRINT))
            app.press(GitTags.HOST_KEY_CANCEL)
            app.problem("ssh_host_key_unknown")
            app.press(TestTags.problem(GitTags.AREA, "ssh_host_key_unknown") + TestTags.Problem.ACTION)
            app.waitFor(GitTags.HOST_KEY)
            app.press(GitTags.HOST_KEY_TRUST)

            // Trusted, but this device's key is not in the repository yet.
            app.problem("ssh_permission_denied")
            GitHost.authorize(app.devicePublicKey())
            app.press(GitTags.CONNECT)
            app.waitFor(GitTags.DIALOG_MODE)
            app.press(TestTags.DIALOG_CONFIRM)
            assertTrue(opens(repository, app.takeCode()))
            app.switchNow()
            assertEquals("Encrypted · SSH", app.textOf(GitTags.SUMMARY_MODE))

            for (type in listOf("ecdsa", "rsa")) {
                val replaced = GitHost.newHostKey(type)
                app.press(GitTags.ROW_SYNC)
                app.problem("git_ssh_host_key_changed")
                app.press(TestTags.problem(GitTags.AREA, "git_ssh_host_key_changed") + TestTags.Problem.ACTION)
                app.waitFor(GitTags.HOST_KEY)
                assertEquals(replaced, app.shownFingerprint(GitTags.HOST_KEY_FINGERPRINT))
                assertTrue(app.isShown(GitTags.HOST_KEY_PREVIOUS))
                app.press(GitTags.HOST_KEY_TRUST)
                app.status("Connected.")
                app.waitUntil("a round over the new key") { app.container.sync.status.value.state is com.khm.snippets.android.data.SyncState.Idle }
            }

            // A host this client cannot talk to says so instead of failing without a word.
            GitHost.newHostKey("ed25519")
            app.press(GitTags.ROW_SYNC)
            app.problem("git_unsupported_ssh_algorithms")
        }
    }

    private fun LiveApp.shownFingerprint(tag: String): String {
        val block = rule.onNode(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNode()
        fun texts(node: androidx.compose.ui.semantics.SemanticsNode): List<String> =
            node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty() + node.children.flatMap(::texts)
        return texts(block).joinToString("").filterNot { it.isWhitespace() }
    }

    private fun LiveApp.devicePublicKey(): String = kotlinx.coroutines.runBlocking { container.gitSetup.devicePublicKey()!! }
}
