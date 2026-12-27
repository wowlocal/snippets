package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultAuthenticationResult
import com.khm.snippets.core.vault.VaultFileError
import com.khm.snippets.core.vault.VaultKeyStoreException
import com.khm.snippets.core.vault.VaultSession

/** What a refusal of the vault store means to the app. */
internal fun vaultErrorOf(failure: SecureSnippetStore.Failure, setupRequired: VaultError = VaultError.GitVaultSetupRequired): VaultError = when (failure) {
    is SecureSnippetStore.Failure.NewerMetadata -> VaultError.NewerMetadata
    is SecureSnippetStore.Failure.Transaction -> VaultError.WriteFailed
    is SecureSnippetStore.Failure.NoSuchRecord,
    is SecureSnippetStore.Failure.NotSecure,
    is SecureSnippetStore.Failure.AlreadySecure,
    -> VaultError.SnippetMissing
    is SecureSnippetStore.Failure.SetupCancelled,
    is SecureSnippetStore.Failure.SetupChanged,
    is SecureSnippetStore.Failure.InvalidSetupTicket,
    -> VaultError.SetupChanged
    is SecureSnippetStore.Failure.RecoveryUnavailable -> VaultError.NoRecoveryKey
    is SecureSnippetStore.Failure.InvalidUtf8 -> VaultError.InvalidText
    is SecureSnippetStore.Failure.VaultKeyMissing -> VaultError.KeyNotOnDevice
    is SecureSnippetStore.Failure.LibraryVaultSetupRequired -> setupRequired
    is SecureSnippetStore.Failure.LibraryVaultUndecided -> VaultError.CloudVaultUndecided
    is SecureSnippetStore.Failure.ForgetRequiresSyncOff -> VaultError.SyncIsOn
    is SecureSnippetStore.Failure.ForgetWaitForSync -> VaultError.SyncIsFinishing
    is SecureSnippetStore.Failure.VaultUnreadable -> VaultError.Unknown
}

/**
 * How an operation of the vault ended, from what `:core` threw. Null for anything that is not one
 * of its closed failures.
 *
 * @param answer The last answer of the system prompt: it has the sentence of a lockout, which the
 *   exception cannot carry.
 * @param keyMissing What a key that is not here means now ([VaultError.KeyNotOnDevice],
 *   [VaultError.GitVaultSetupRequired] or [VaultError.ICloudVaultSetupRequired]).
 */
internal fun vaultFailureOf(failure: Exception, answer: AuthResult?, keyMissing: VaultError): VaultResult<Nothing>? = when (failure) {
    is VaultSession.Failure.Authentication -> authenticationFailure(failure.result, answer)
    // The session was locked while its prompt was up: the user left, and knows.
    is VaultSession.Failure.Locked -> VaultResult.Cancelled
    is VaultSession.Failure.NoKey -> VaultResult.Failure(keyMissing)
    is VaultSession.Failure.KeyStore -> VaultResult.Failure(
        if (failure.cause is VaultKeyStoreException.AuthenticationRequired) VaultError.AuthenticationNotApproved else VaultError.Unknown,
    )
    is SecureSnippetStore.Failure -> VaultResult.Failure(
        if (keyMissing == VaultError.ICloudVaultSetupRequired) vaultErrorOf(failure, setupRequired = keyMissing) else vaultErrorOf(failure),
    )
    is RecoveryKey.Failure -> VaultResult.Failure(recoveryKeyErrorOf(failure))
    is KeyWrap.Failure.WrongKey -> VaultResult.Failure(VaultError.RecoveryKeyMismatch)
    is VaultFileError -> VaultResult.Failure(VaultError.WriteFailed)
    else -> null
}

private fun authenticationFailure(result: VaultAuthenticationResult, answer: AuthResult?): VaultResult<Nothing> = when {
    result == VaultAuthenticationResult.CANCELLED -> VaultResult.Cancelled
    answer is AuthResult.Blocked -> VaultResult.Failure(VaultError.AuthenticationBlocked(answer.systemMessage))
    answer == AuthResult.NoScreenLock -> VaultResult.Failure(VaultError.ScreenLockRequired)
    else -> VaultResult.Failure(VaultError.AuthenticationNotApproved)
}

private fun recoveryKeyErrorOf(failure: RecoveryKey.Failure): VaultError = when (failure) {
    is RecoveryKey.Failure.WrongLength -> VaultError.RecoveryKeyWrongLength(RecoveryKey.CHARACTER_COUNT, failure.count)
    is RecoveryKey.Failure.InvalidCharacter -> VaultError.RecoveryKeyInvalidCharacter(failure.character)
    else -> VaultError.RecoveryKeyTypo
}
