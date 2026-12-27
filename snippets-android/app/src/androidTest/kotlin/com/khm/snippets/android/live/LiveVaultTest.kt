package com.khm.snippets.android.live

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.shared.InsertResult
import com.khm.snippets.android.platform.security.AuthenticationBinding
import com.khm.snippets.android.platform.security.ScreenLock
import com.khm.snippets.android.platform.security.SystemPrompt
import com.khm.snippets.android.platform.security.shell
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.editRow
import com.khm.snippets.core.crypto.RecoveryKey
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Secure snippets with everything real: a screen lock, the system prompt, the Android Keystore, the vault file. */
@RunWith(AndroidJUnit4::class)
class LiveVaultTest {
    @get:Rule(order = 0) val screenLock = ScreenLock()

    @get:Rule(order = 1) val rule = createEmptyComposeRule()

    private lateinit var app: LiveApp
    private lateinit var prompt: SystemPrompt
    private var recoveryKey = ""

    @Before
    fun prepare() {
        app = LiveApp(rule, keys = null)
        prompt = SystemPrompt()
    }

    @After
    fun close() {
        runBlocking { app.container.vault.removeVault() }
        app.close()
    }

    /** Creates a snippet and makes it secure, through the screens. Leaves its editor open on the Content tab. */
    private fun secureSnippet(body: String) {
        app.launch(systemPrompt = true)
        app.tap("library" + TestTags.Empty.ACTION)
        app.type(EditorTags.BODY, body)
        app.type(EditorTags.NAME, NAME)
        app.toDetails()
        app.tap(EditorTags.SECURE)
        app.waitFor(TestTags.SECRET_CODE)
        recoveryKey = checkNotNull(app.container.recoveryKeys.request.value).key.symbols
        app.tap(TestTags.SECRET_DONE)
        prompt.approve("Make this snippet secure")
        app.waitUntil("secure") { app.entries().singleOrNull()?.isSecure == true }
        app.tap(EditorTags.TAB_CONTENT)
    }

    private fun body() = (runBlocking { app.container.vault.reveal(app.entries().single().id) } as com.khm.snippets.android.data.VaultResult.Success).value

    private fun clip(): Pair<String?, Boolean> {
        var clip: Pair<String?, Boolean> = null to false
        app.instrumentation.runOnMainSync {
            val primary = app.application.getSystemService(ClipboardManager::class.java).primaryClip
            clip = primary?.getItemAt(0)?.text?.toString() to (primary?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true)
        }
        return clip
    }

    @Test
    fun promoteRevealEditCopyAndDemote() {
        secureSnippet("sk-first")
        assertFalse("sk-first" in app.everythingOnDisk())

        // Making it secure opened the session: no prompt now.
        app.tap(TestTags.SECURE_REVEAL)
        app.waitFor(TestTags.SECURE_BODY)
        // The body is kept from accessibility services and so from test input: typed with keys, which
        // also shows that it has the focus after a reveal.
        rule.waitForIdle()
        Thread.sleep(FOCUS_MILLIS)
        shell("input text more")
        val edited = "sk-first" to "more"
        // Leaving saves the edit and locks.
        app.activity.moveToState(Lifecycle.State.CREATED)
        app.waitUntil("locked") { app.container.vault.state.value is VaultState.Locked }
        app.activity.moveToState(Lifecycle.State.RESUMED)
        app.waitForText(TestTags.SECURE_REASON, "Locked when you left the app.")

        // A new process: the key comes from the Keystore, behind the prompt.
        app.launch(systemPrompt = true)
        val row = TestTags.row(app.entries().single().id.toString())
        app.waitFor(row)
        rule.onNodeWithTag(row).editRow()
        app.tap(TestTags.SECURE_REVEAL)
        prompt.dismiss("Reveal “$NAME”")
        app.waitFor(TestTags.SECURE_REVEAL)
        assertTrue(rule.onAllNodes(hasTestTag(TestTags.DIALOG_ERROR)).fetchSemanticsNodes().isEmpty())
        app.tap(TestTags.SECURE_REVEAL)
        prompt.approve("Reveal “$NAME”")
        app.waitFor(TestTags.SECURE_BODY)
        val second = body()
        assertTrue("the edit was not saved before the lock: $second", edited.second in second && second.length == edited.first.length + edited.second.length)

        // Copying asks again, although the session is open, and ends it.
        app.tap(EditorTags.COPY)
        prompt.approve("Copy “$NAME”")
        app.waitFor(TestTags.COUNTDOWN_ROW)
        assertEquals(second to true, clip())
        assertTrue(app.container.vault.state.value is VaultState.Locked)
        app.tap(TestTags.COUNTDOWN_CLEAR)

        app.toDetails()
        app.tap(EditorTags.SECURE)
        app.waitFor("dialog.make-ordinary")
        app.tap(TestTags.DIALOG_CONFIRM)
        prompt.approve("Make this secure snippet ordinary")
        app.waitUntil("ordinary") { app.entries().singleOrNull()?.isSecure == false }
        assertEquals(second, app.entries().single().snippet.content)
        assertEquals(second, app.disk().single().content)
        app.launch(systemPrompt = true)
        assertEquals(second, app.entries().single().snippet.content)
    }

    /**
     * The clipboard is read right after the prompt, when Android does not answer yet: the focus comes
     * back about 100 ms later. Without the wait most of these texts had nothing in the placeholder.
     * Not through the screens: the Compose rule waits for idleness, and that hides the fault.
     */
    @Test
    fun aClipboardPlaceholderIsFilledRightAfterThePrompt() {
        secureSnippet("before {clipboard} after")
        val id = app.entries().single().id
        val clipboard = app.application.getSystemService(ClipboardManager::class.java)
        val texts = (1..CLIPBOARD_ROUNDS).map { round ->
            app.instrumentation.runOnMainSync { clipboard.setPrimaryClip(ClipData.newPlainText("other", "value $round")) }
            val inserted = app.container.appScope.async { app.container.operations.textToInsert(id) { } }
            prompt.approve("Insert “$NAME”")
            (runBlocking { inserted.await() } as? InsertResult.Text)?.text
        }
        assertEquals((1..CLIPBOARD_ROUNDS).map { "before value $it after" }, texts)
    }

    @Test
    fun withoutAScreenLockTheVaultWaitsAndTheRecoveryKeyBringsItBack() {
        secureSnippet("sk-kept")
        app.activity.moveToState(Lifecycle.State.CREATED)
        app.waitUntil("locked") { app.container.vault.state.value is VaultState.Locked }
        // From Android 11 on this deletes the Keystore key too.
        screenLock.clear()
        app.activity.moveToState(Lifecycle.State.RESUMED)
        app.waitUntil("noticed") { app.container.vault.state.value == VaultState.Unavailable(VaultUnavailableCause.NoScreenLock) }
        app.waitForText(TestTags.SECURE_MESSAGE, "Set a screen lock to use secure snippets.")

        app.activity.moveToState(Lifecycle.State.CREATED)
        screenLock.set()
        app.activity.moveToState(Lifecycle.State.RESUMED)
        // Before Android 11 the key is not bound to the screen lock, and opens again behind the new one.
        val isBound = AuthenticationBinding.forSdk() == AuthenticationBinding.Keystore
        if (isBound) {
            app.waitUntil("the key is gone") { app.container.vault.state.value == VaultState.KeyMissing(VaultOwner.Device) }
            app.waitFor(TestTags.SECURE_UNAVAILABLE_ACTION)
        } else {
            app.waitUntil("the key is back") { app.container.vault.state.value is VaultState.Locked }
        }
        // The entry is still there, and its name can still be changed.
        app.type(EditorTags.NAME, "Renamed")
        app.waitUntil("renamed") { app.entries().single().snippet.name == "Renamed" }

        if (isBound) {
            val restored = runBlocking { app.container.vault.restoreKey(RecoveryKey.grouped(recoveryKey)) }
            assertEquals(com.khm.snippets.android.data.VaultResult.Success(Unit), restored)
        }
        app.tap(TestTags.SECURE_REVEAL)
        prompt.approve("Reveal “Renamed”")
        app.waitFor(TestTags.SECURE_BODY)
        assertEquals("sk-kept", body())
    }

    private companion object {
        const val NAME = "Atlas token"
        const val CLIPBOARD_ROUNDS = 6

        /** The keyboard and the focus arrive a few frames after the body. Nothing can ask for that: the field has no semantics. */
        const val FOCUS_MILLIS = 1_500L
    }
}
