package com.khm.snippets.android.platform

import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.core.diagnostics.DiagnosticAuthenticationOutcome
import com.khm.snippets.core.diagnostics.DiagnosticAuthenticationPurpose
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import com.khm.snippets.core.vault.VaultAuthenticator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * The authenticator the app uses: [system], unless a test puts a [scripted] one in its place
 * (`ui-testing-auth`; only debug builds have one). Records how every prompt ended, never what it
 * named.
 */
class AppAuthenticator(
    private val system: DeviceAuthenticator,
    private val clock: MonotonicClock,
    private val diagnostics: Diagnostics,
    @Volatile var scripted: DeviceAuthenticator? = null,
) : DeviceAuthenticator {
    private val active: DeviceAuthenticator get() = scripted ?: system
    private val prompts = MutableStateFlow(0)

    override val isDeviceSecure: Boolean get() = active.isDeviceSecure
    override val isPromptAnActivity: Boolean get() = active.isPromptAnActivity

    override suspend fun authenticate(reason: AuthReason): AuthResult {
        val startedAt = clock.nowMillis()
        prompts.update { it + 1 }
        val result = try {
            active.authenticate(reason)
        } finally {
            prompts.update { it - 1 }
        }
        diagnostics.record(DiagnosticEvent.Authentication(purposeOf(reason), outcomeOf(result), clock.nowMillis() - startedAt))
        return result
    }

    /** Returns when no prompt is up, or has been answered. */
    suspend fun awaitNoPrompt() {
        prompts.first { it == 0 }
    }

    private fun purposeOf(reason: AuthReason): DiagnosticAuthenticationPurpose = when (reason) {
        is AuthReason.CopySnippet -> DiagnosticAuthenticationPurpose.COPY
        is AuthReason.InsertSnippet -> DiagnosticAuthenticationPurpose.INSERT
        is AuthReason.RevealSnippet -> DiagnosticAuthenticationPurpose.REVEAL
        AuthReason.MakeSecure -> DiagnosticAuthenticationPurpose.MAKE_SECURE
        AuthReason.MakeOrdinary -> DiagnosticAuthenticationPurpose.MAKE_ORDINARY
        AuthReason.CreateRecoveryKey -> DiagnosticAuthenticationPurpose.CREATE_RECOVERY_KEY
        AuthReason.ExportBackup -> DiagnosticAuthenticationPurpose.EXPORT_BACKUP
        AuthReason.ImportBackup -> DiagnosticAuthenticationPurpose.IMPORT_BACKUP
        AuthReason.GitCreateRecoveryCode, AuthReason.GitNewRecoveryCode,
        AuthReason.GitReplaceKeys, AuthReason.GitMoveSecureSnippets,
        -> DiagnosticAuthenticationPurpose.GIT_LIBRARY
        is AuthReason.CloudApproveDevice, is AuthReason.CloudSignInDevice, AuthReason.CloudShowAccountKey,
        AuthReason.CloudRevealKit, AuthReason.CloudReplaceKit, is AuthReason.Other,
        -> DiagnosticAuthenticationPurpose.OTHER
    }

    private fun outcomeOf(result: AuthResult): DiagnosticAuthenticationOutcome = when (result) {
        AuthResult.Success -> DiagnosticAuthenticationOutcome.APPROVED
        AuthResult.Cancelled -> DiagnosticAuthenticationOutcome.CANCELLED
        AuthResult.NotApproved -> DiagnosticAuthenticationOutcome.REFUSED
        AuthResult.NoScreenLock -> DiagnosticAuthenticationOutcome.NO_SCREEN_LOCK
        is AuthResult.Blocked ->
            if (result.cause == AuthBlock.Lockout) DiagnosticAuthenticationOutcome.LOCKED_OUT else DiagnosticAuthenticationOutcome.UNAVAILABLE
    }
}

/**
 * The [VaultAuthenticator] of `core.vault.VaultSession`, on the app's prompt. `:core` reports a
 * closed result; the one thing it cannot carry is the sentence the system gave for a lockout, so
 * the last answer stays readable here. Prompts are never stacked, so it belongs to the failure
 * the caller has just been given.
 */
class DeviceVaultAuthenticator(private val authenticator: DeviceAuthenticator) : VaultAuthenticator {
    @Volatile
    var lastResult: AuthResult? = null
        private set

    override suspend fun authenticate(reason: VaultAuthenticationReason): VaultAuthenticationResult {
        val result = authenticator.authenticate(authReason(reason))
        lastResult = result
        return when (result) {
            AuthResult.Success -> VaultAuthenticationResult.SUCCESS
            AuthResult.Cancelled -> VaultAuthenticationResult.CANCELLED
            AuthResult.NotApproved -> VaultAuthenticationResult.FAILED
            AuthResult.NoScreenLock -> VaultAuthenticationResult.UNAVAILABLE
            is AuthResult.Blocked ->
                if (result.cause == AuthBlock.Lockout) VaultAuthenticationResult.LOCKOUT else VaultAuthenticationResult.UNAVAILABLE
        }
    }

    private fun authReason(reason: VaultAuthenticationReason): AuthReason = when (reason) {
        is VaultAuthenticationReason.Reveal -> AuthReason.RevealSnippet(reason.snippetName)
        is VaultAuthenticationReason.Copy -> AuthReason.CopySnippet(reason.displayName)
        is VaultAuthenticationReason.Insert -> AuthReason.InsertSnippet(reason.displayName)
        VaultAuthenticationReason.MakeSecure -> AuthReason.MakeSecure
        VaultAuthenticationReason.MakeOrdinary -> AuthReason.MakeOrdinary
        VaultAuthenticationReason.CreateRecoveryKey -> AuthReason.CreateRecoveryKey
        VaultAuthenticationReason.ExportBackup -> AuthReason.ExportBackup
        VaultAuthenticationReason.ImportBackup -> AuthReason.ImportBackup
        VaultAuthenticationReason.ShareVaultWithGitLibrary -> AuthReason.GitCreateRecoveryCode
        VaultAuthenticationReason.NewGitRecoveryCode -> AuthReason.GitNewRecoveryCode
        VaultAuthenticationReason.ReplaceGitKeys -> AuthReason.GitReplaceKeys
        VaultAuthenticationReason.FollowReplacedGitKeys -> AuthReason.GitMoveSecureSnippets
        is VaultAuthenticationReason.ApproveCloudDevice -> AuthReason.CloudApproveDevice(reason.confirmationCode)
        is VaultAuthenticationReason.SignInCloudDevice -> AuthReason.CloudSignInDevice(reason.confirmationCode)
        VaultAuthenticationReason.ShowCloudAccountKey -> AuthReason.CloudShowAccountKey
        VaultAuthenticationReason.RevealCloudKit -> AuthReason.CloudRevealKit
        VaultAuthenticationReason.ReplaceCloudKit -> AuthReason.CloudReplaceKit
        is VaultAuthenticationReason.Other -> AuthReason.Other(reason.text)
    }
}
