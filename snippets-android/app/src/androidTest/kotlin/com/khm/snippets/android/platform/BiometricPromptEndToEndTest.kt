package com.khm.snippets.android.platform

import android.content.Intent
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.platform.security.AuthenticationBinding
import com.khm.snippets.android.platform.security.KeystoreKeys
import com.khm.snippets.android.platform.security.ScreenLock
import com.khm.snippets.android.platform.security.TEST_PIN
import com.khm.snippets.android.platform.security.shell
import com.khm.snippets.core.vault.VaultKeyStoreException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The system prompt itself, answered with the emulator's PIN: what the user confirms there is
 * what opens the vault key in the Keystore.
 */
@RunWith(AndroidJUnit4::class)
class BiometricPromptEndToEndTest {
    @get:Rule val screenLock = ScreenLock()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    private val key = ByteArray(32) { (it + 5).toByte() }
    private lateinit var container: AppContainer
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before
    fun launch() {
        instrumentation.runOnMainSync {
            container = AppContainer(application, hermetic = true)
            // The real prompt, unlike every other test.
            container.authenticator.scripted = null
            application.replaceContainer(container)
        }
        scenario = ActivityScenario.launch(Intent(application, MainActivity::class.java))
    }

    @After
    fun close() {
        container.vaultKeys.delete(KID)
        scenario.close()
    }

    private fun prompt(reason: AuthReason): Deferred<AuthResult> = container.appScope.async { container.authenticator.authenticate(reason) }

    private fun result(pending: Deferred<AuthResult>): AuthResult = runBlocking { withTimeout(TIMEOUT_MILLIS) { pending.await() } }

    /** The prompt belongs to the system: found through accessibility, like a user's screen reader finds it. */
    private fun awaitText(text: String) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (true) {
            val shown = instrumentation.uiAutomation.windows.mapNotNull { it.root }.any { it.contains(text) }
            if (shown) return
            check(System.currentTimeMillis() < deadline) { "the system prompt does not show “$text”" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun AccessibilityNodeInfo.contains(text: String): Boolean =
        this.text?.contains(text) == true || (0 until childCount).any { getChild(it)?.contains(text) == true }

    private fun enterPin(pin: String) {
        shell("input text $pin")
        shell("input keyevent KEYCODE_ENTER")
    }

    private fun readWindows() {
        instrumentation.uiAutomation.serviceInfo = instrumentation.uiAutomation.serviceInfo.apply {
            flags = flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
    }

    @Test
    fun thePinApprovesAndOpensTheKeystoreKeyForAMoment() {
        readWindows()
        container.vaultKeys.store(key, KID)
        Thread.sleep((KeystoreKeys.AUTHENTICATION_VALIDITY_SECONDS + 2) * 1_000L)
        // Before Android 11 the key is not bound to the prompt.
        if (AuthenticationBinding.forSdk() == AuthenticationBinding.Keystore) {
            assertThrows(VaultKeyStoreException.AuthenticationRequired::class.java) { container.vaultKeys.load(KID) }
        }
        val pending = prompt(AuthReason.RevealSnippet("Atlas API token"))
        awaitText("Reveal “Atlas API token”")
        awaitText("Locks after 5 minutes without use, or when you leave")
        enterPin(TEST_PIN)
        assertEquals(AuthResult.Success, result(pending))
        assertArrayEquals(key, container.vaultKeys.load(KID))
    }

    @Test
    fun dismissingThePromptIsACancellationAndTheNextOneIsFresh() {
        readWindows()
        val dismissed = prompt(AuthReason.MakeOrdinary)
        awaitText("Make this secure snippet ordinary")
        // The first Back closes the prompt's keyboard, the next one the prompt.
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (dismissed.isActive) {
            check(System.currentTimeMillis() < deadline) { "the prompt was not dismissed" }
            shell("input keyevent KEYCODE_BACK")
            Thread.sleep(POLL_MILLIS * 5)
        }
        assertEquals(AuthResult.Cancelled, result(dismissed))
        val next = prompt(AuthReason.MakeOrdinary)
        awaitText("Make this secure snippet ordinary")
        enterPin("9999")
        // What is typed before the prompt has refused the wrong PIN is lost.
        awaitText("Wrong PIN")
        // A wrong PIN is the prompt's own business: it stays.
        assertTrue(next.isActive)
        enterPin(TEST_PIN)
        assertEquals(AuthResult.Success, result(next))
    }

    @Test
    fun cancellingTheCoroutineTakesThePromptDown() {
        readWindows()
        val pending = prompt(AuthReason.MakeSecure)
        awaitText("Make this snippet secure")
        pending.cancel()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // There the screen-lock step is an activity of the system, which no app can close: the owner answers it, to no effect.
            enterPin(TEST_PIN)
        }
        val deadline = System.currentTimeMillis() + TIMEOUT_MILLIS
        while (instrumentation.uiAutomation.windows.mapNotNull { it.root }.any { it.contains("Make this snippet secure") }) {
            check(System.currentTimeMillis() < deadline) { "the prompt is still up" }
            Thread.sleep(POLL_MILLIS)
        }
        val next = prompt(AuthReason.MakeSecure)
        awaitText("Make this snippet secure")
        enterPin(TEST_PIN)
        assertEquals(AuthResult.Success, result(next))
    }

    @Test
    fun withoutAScreenLockNothingIsPrompted() {
        screenLock.clear()
        assertEquals(AuthResult.NoScreenLock, result(prompt(AuthReason.MakeSecure)))
    }

    private companion object {
        const val KID = "vault-end-to-end"
        const val TIMEOUT_MILLIS = 10_000L
        const val POLL_MILLIS = 100L
    }
}
