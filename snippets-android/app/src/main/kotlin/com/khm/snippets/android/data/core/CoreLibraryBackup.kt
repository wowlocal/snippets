package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.BackupCounts
import com.khm.snippets.android.data.BackupError
import com.khm.snippets.android.data.BackupFile
import com.khm.snippets.android.data.BackupResult
import com.khm.snippets.android.data.ImportConflict
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.OpenedBackup
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.platform.DeviceAuthenticator
import com.khm.snippets.core.backup.BackupImportFailure
import com.khm.snippets.core.backup.BackupMerge
import com.khm.snippets.core.backup.EncryptedBackup
import com.khm.snippets.core.backup.EncryptedBackupService
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.vault.VaultKeyStoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * [LibraryBackup] over `core.backup.EncryptedBackupService`. The owner is asked by the service,
 * which has to be built with an owner check for the case in which it would not ask by itself (a
 * backup that brings the vault's key).
 *
 * @param service Available once the library is loaded; suspends until then.
 * @param iterations PBKDF2 rounds of new backups; a test lowers it.
 */
class CoreLibraryBackup(
    private val store: LibraryStore,
    private val vault: CoreSecureVault,
    private val device: DeviceAuthenticator,
    private val io: CoroutineDispatcher,
    private val showLibrary: suspend () -> Unit,
    private val iterations: Long = PassphraseKdf.ITERATIONS,
    private val service: suspend () -> EncryptedBackupService,
) : LibraryBackup {
    private class Opened(val prepared: EncryptedBackupService.PreparedImport) : OpenedBackup {
        override val counts = BackupCounts(prepared.ordinaryCount, prepared.secureCount)
        override fun close() = prepared.close()
    }

    override suspend fun create(password: CharArray): BackupResult<BackupFile> {
        val service = service()
        if (phase != LibraryPhase.READY) return BackupResult.Failure(BackupError.RecoveryRequired)
        return attempt {
            // Derives the key inside: a session that is open for this one backup stays invisible.
            val export = vault.withOwnerOnce { service.makeEncryptedBackup(password, iterations) }
            BackupFile(export.data, BackupCounts(export.ordinaryCount, export.secureCount))
        }
    }

    override suspend fun open(data: ByteArray, password: CharArray): BackupResult<OpenedBackup> {
        val service = service()
        return attempt { Opened(service.prepareImport(data, password)) }
    }

    override suspend fun restore(backup: OpenedBackup, replaceQuarantined: Boolean): BackupResult<BackupCounts> {
        val service = service()
        val isQuarantined = phase == LibraryPhase.QUARANTINED
        if (isQuarantined && !replaceQuarantined) return BackupResult.Failure(BackupError.RecoveryRequired)
        if (!isQuarantined && replaceQuarantined) return BackupResult.Failure(BackupError.RecoveryNotRequired)
        // Without a screen lock the device cannot hold the key the backup brings.
        if (backup.counts.secure > 0 && !withContext(io) { device.isDeviceSecure }) {
            return BackupResult.Failure(BackupError.Vault(VaultError.ScreenLockRequired))
        }
        return attempt {
            val result = vault.withOwnerOnce {
                service.importPrepared((backup as Opened).prepared, authoritativeRecovery = replaceQuarantined)
            }
            showLibrary()
            BackupCounts(result.ordinaryCount, result.secureCount)
        }
    }

    private val phase: LibraryPhase get() = store.state.value.phase

    private suspend fun <T> attempt(block: suspend () -> T): BackupResult<T> = try {
        BackupResult.Success(block())
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Exception) {
        resultOf(failure)
    }

    private fun resultOf(failure: Exception): BackupResult<Nothing> = when (failure) {
        is EncryptedBackup.Failure -> BackupResult.Failure(errorOf(failure))
        is BackupImportFailure -> BackupResult.Failure(errorOf(failure))
        is VaultKeyStoreException -> BackupResult.Failure(BackupError.Vault(VaultError.WriteFailed))
        else -> when (val known = vault.failureOf(failure)) {
            null -> BackupResult.Failure(BackupError.Unknown)
            VaultResult.Cancelled -> BackupResult.Cancelled
            is VaultResult.Failure -> BackupResult.Failure(BackupError.Vault(known.error))
            is VaultResult.Success -> BackupResult.Failure(BackupError.Unknown)
        }
    }

    private fun errorOf(failure: EncryptedBackup.Failure): BackupError = when (failure) {
        is EncryptedBackup.Failure.WrongPassphrase, is EncryptedBackup.Failure.EmptyPassphrase -> BackupError.WrongPassword
        is EncryptedBackup.Failure.InvalidFormat, is EncryptedBackup.Failure.FileTooLarge -> BackupError.NotABackup
        is EncryptedBackup.Failure.UnsupportedSchemaVersion -> BackupError.UnsupportedVersion(failure.version)
        is EncryptedBackup.Failure.DamagedBackup, is EncryptedBackup.Failure.InvalidPayload -> BackupError.Damaged
    }

    private fun errorOf(failure: BackupImportFailure): BackupError = when (failure) {
        is BackupImportFailure.IncompatibleVault -> BackupError.DifferentVault
        is BackupImportFailure.VaultKeyMismatch -> BackupError.DifferentKeys
        is BackupImportFailure.LibraryRecoveryRequired -> BackupError.RecoveryRequired
        is BackupImportFailure.Conflicts ->
            BackupError.Conflicts(failure.conflicts.take(ImportConflict.MAXIMUM_REPORTED).map(::conflictOf))
    }

    private fun conflictOf(conflict: BackupMerge.Conflict): ImportConflict = when (conflict) {
        is BackupMerge.Conflict.OrdinaryIdIsSecure -> ImportConflict.IdIsSecure(conflict.incomingName)
        is BackupMerge.Conflict.OrdinaryKeywordIsSecure ->
            ImportConflict.KeywordBelongsToSecure(conflict.keyword, conflict.secureName)
        is BackupMerge.Conflict.OrdinaryIdMatchesButKeywordIsTaken ->
            ImportConflict.KeywordIsTaken(conflict.incomingName, conflict.idMatchName, conflict.keyword, conflict.keywordOwnerName)
        is BackupMerge.Conflict.SecureIdIsOrdinary -> ImportConflict.SecureIdIsOrdinary(conflict.incomingName, conflict.ordinaryName)
        is BackupMerge.Conflict.SecureKeywordIsOrdinary ->
            ImportConflict.KeywordBelongsToOrdinary(conflict.keyword, conflict.ordinaryName)
        is BackupMerge.Conflict.SecureKeywordIsTaken ->
            ImportConflict.SecureKeywordIsTaken(conflict.incomingName, conflict.keyword, conflict.ownerName)
    }
}
