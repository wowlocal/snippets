package com.khm.snippets.android.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On API 28-29 a prompt can stop our activity by itself (its screen-lock step), so a stop during a
 * prompt does not yet say that the user left. It does once the prompt has ended and we are still
 * in the background: Home dismisses the fingerprint dialog.
 */
@RunWith(AndroidJUnit4::class)
class LeavingDuringAPromptTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val authenticator = FakeDeviceAuthenticator()
    private lateinit var container: AppContainer
    private lateinit var prompt: CompletableDeferred<AuthResult>

    /** The vault is open and another action asks for the owner. */
    @Before
    fun openTheVaultAndShowAPrompt() {
        onMain {
            container = AppContainer(instrumentation.targetContext, hermetic = true, offer = AppHarness.GIT_ONLY)
            container.fakes.seed(DemoLibrary.standard())
            container.authenticator.scripted = authenticator
            container.onAppForegrounded()
        }
        runBlocking { assertTrue(container.vault.reveal(DemoLibrary.id(Demo.ATLAS_TOKEN)) is VaultResult.Success) }
        assertTrue(container.vault.state.value is VaultState.Unlocked)
        authenticator.isPromptAnActivity = true
        prompt = authenticator.holdNext()
        val before = authenticator.requests.size
        container.appScope.launch {
            container.authenticator.authenticate(AuthReason.ImportBackup)
            authenticator.isPromptAnActivity = false
        }
        runBlocking { withTimeout(TIMEOUT) { while (authenticator.requests.size == before) delay(10) } }
    }

    @Test
    fun leavingLocksTheVaultOnceThePromptIsGone() {
        onMain { container.onAppBackgrounded() }
        prompt.complete(AuthResult.Cancelled)
        val locked = runBlocking { withTimeoutOrNull(TIMEOUT) { container.vault.state.first { it is VaultState.Locked } } }
        assertEquals(VaultLockCause.LeftApp, (locked as? VaultState.Locked)?.lastLock)
    }

    @Test
    fun theScreenLockStepOfThePromptDoesNotLockTheVault() {
        onMain { container.onAppBackgrounded() }
        assertStaysOpen()
        // The answer reaches us after the activity has started again.
        onMain { container.onAppForegrounded() }
        prompt.complete(AuthResult.Success)
        assertStaysOpen()
    }

    private fun assertStaysOpen() = runBlocking {
        delay(QUIET)
        assertTrue(container.vault.state.value is VaultState.Unlocked)
    }

    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private companion object {
        const val TIMEOUT = 5_000L
        const val QUIET = 500L
    }
}
