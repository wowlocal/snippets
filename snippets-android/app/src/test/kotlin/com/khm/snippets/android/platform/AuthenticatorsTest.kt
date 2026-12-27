package com.khm.snippets.android.platform

import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.platform.security.AuthenticationBinding
import com.khm.snippets.android.ui.components.withoutSuggestions
import com.khm.snippets.core.diagnostics.DiagnosticAuthenticationOutcome
import com.khm.snippets.core.diagnostics.DiagnosticAuthenticationPurpose
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AuthenticatorsTest {
    @Test
    fun theScreenLockIsAlwaysAnOptionAndApi29NeverAsksForAStrongBiometricWithIt() {
        for (sdk in 28..29) {
            assertEquals(BIOMETRIC_WEAK or DEVICE_CREDENTIAL, allowedAuthenticators(sdk))
            assertEquals(AuthenticationBinding.AppGate, AuthenticationBinding.forSdk(sdk))
        }
        for (sdk in 30..36) {
            assertEquals(BIOMETRIC_STRONG or DEVICE_CREDENTIAL, allowedAuthenticators(sdk))
            assertEquals(AuthenticationBinding.Keystore, AuthenticationBinding.forSdk(sdk))
        }
    }

    @Test
    fun everyErrorCodeHasAMeaning() {
        for (code in listOf(BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_CANCELED)) {
            assertEquals(AuthResult.Cancelled, authResultOf(code, "ignored"))
        }
        assertEquals(AuthResult.NoScreenLock, authResultOf(BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL, "x"))
        assertEquals(AuthResult.Blocked("wait", AuthBlock.Lockout), authResultOf(BiometricPrompt.ERROR_LOCKOUT, "wait"))
        assertEquals(AuthResult.Blocked("wait", AuthBlock.Lockout), authResultOf(BiometricPrompt.ERROR_LOCKOUT_PERMANENT, "wait"))
        assertEquals(AuthResult.Blocked("slow", AuthBlock.Timeout), authResultOf(BiometricPrompt.ERROR_TIMEOUT, "slow"))
        assertEquals(AuthResult.Blocked("busy", AuthBlock.Unavailable), authResultOf(BiometricPrompt.ERROR_HW_UNAVAILABLE, "busy"))
    }

    @Test
    fun theVaultGetsClosedResultsAndTheSystemsSentenceStaysReadable() = runTest {
        val fake = FakeDeviceAuthenticator()
        val vault = DeviceVaultAuthenticator(fake)
        val expected = listOf(
            AuthResult.Success to VaultAuthenticationResult.SUCCESS,
            AuthResult.Cancelled to VaultAuthenticationResult.CANCELLED,
            AuthResult.NotApproved to VaultAuthenticationResult.FAILED,
            AuthResult.NoScreenLock to VaultAuthenticationResult.UNAVAILABLE,
            AuthResult.Blocked("m", AuthBlock.Lockout) to VaultAuthenticationResult.LOCKOUT,
            AuthResult.Blocked("m", AuthBlock.Timeout) to VaultAuthenticationResult.UNAVAILABLE,
        )
        for ((answer, result) in expected) {
            fake.answer = answer
            assertEquals(result, vault.authenticate(VaultAuthenticationReason.Insert("Token")))
            assertEquals(answer, vault.lastResult)
        }
        assertEquals(AuthReason.InsertSnippet("Token"), fake.requests.last())
        vault.authenticate(VaultAuthenticationReason.Other("Do a thing"))
        assertEquals(AuthReason.Other("Do a thing"), fake.requests.last())
    }

    @Test
    fun gitSetupAsksWithItsOwnWording() = runTest {
        val fake = FakeDeviceAuthenticator()
        val vault = DeviceVaultAuthenticator(fake)
        val expected = listOf(
            VaultAuthenticationReason.ShareVaultWithGitLibrary to AuthReason.GitCreateRecoveryCode,
            VaultAuthenticationReason.NewGitRecoveryCode to AuthReason.GitNewRecoveryCode,
            VaultAuthenticationReason.ReplaceGitKeys to AuthReason.GitReplaceKeys,
            VaultAuthenticationReason.FollowReplacedGitKeys to AuthReason.GitMoveSecureSnippets,
        )
        for ((reason, prompt) in expected) {
            vault.authenticate(reason)
            assertEquals(prompt, fake.requests.last())
        }
    }

    @Test
    fun snippetsCloudAsksWithItsOwnWording() = runTest {
        val fake = FakeDeviceAuthenticator()
        val vault = DeviceVaultAuthenticator(fake)
        val expected = listOf(
            VaultAuthenticationReason.ApproveCloudDevice("4F7K-2QXM") to AuthReason.CloudApproveDevice("4F7K-2QXM"),
            VaultAuthenticationReason.SignInCloudDevice("4F7K-2QXM") to AuthReason.CloudSignInDevice("4F7K-2QXM"),
            VaultAuthenticationReason.ShowCloudAccountKey to AuthReason.CloudShowAccountKey,
            VaultAuthenticationReason.RevealCloudKit to AuthReason.CloudRevealKit,
            VaultAuthenticationReason.ReplaceCloudKit to AuthReason.CloudReplaceKit,
        )
        for ((reason, prompt) in expected) {
            vault.authenticate(reason)
            assertEquals(prompt, fake.requests.last())
        }
    }

    @Test
    fun promptsAreRecordedByPurposeNeverByName() = runTest {
        val diagnostics = FakeDiagnosticsArchive()
        val app = AppAuthenticator(FakeDeviceAuthenticator(AuthResult.NotApproved), MonotonicClock { 5 }, diagnostics)
        assertEquals(AuthResult.NotApproved, app.authenticate(AuthReason.CopySnippet("Private name")))
        app.scripted = FakeDeviceAuthenticator()
        assertEquals(AuthResult.Success, app.authenticate(AuthReason.MakeSecure))
        assertEquals(
            listOf<DiagnosticEvent>(
                DiagnosticEvent.Authentication(DiagnosticAuthenticationPurpose.COPY, DiagnosticAuthenticationOutcome.REFUSED, 0),
                DiagnosticEvent.Authentication(DiagnosticAuthenticationPurpose.MAKE_SECURE, DiagnosticAuthenticationOutcome.APPROVED, 0),
            ),
            diagnostics.events,
        )
        assertTrue(diagnostics.events.none { "Private" in it.toString() })
    }

    @Test
    fun searchFieldsAskForNoSuggestions() {
        val text = 0x1
        val autoCorrect = 0x8000
        val noSuggestions = 0x80000
        assertEquals(text or noSuggestions, withoutSuggestions(text or autoCorrect))
        val number = 0x2
        assertEquals(number, withoutSuggestions(number))
    }
}
