package com.khm.snippets.android.data

/** How many entries a backup holds, or an import brought. */
data class BackupCounts(val ordinary: Int, val secure: Int)

/** A finished encrypted backup, ready to be written to a document. */
class BackupFile(val data: ByteArray, val counts: BackupCounts) {
    override fun toString(): String = "BackupFile($counts)"
}

/**
 * A backup whose password was right and whose every record authenticated. It holds key material:
 * [close] it when the import is done or abandoned.
 */
interface OpenedBackup : AutoCloseable {
    val counts: BackupCounts
}

/** Why a backup could not be made, opened or restored. Nothing was changed. */
sealed interface BackupError {
    data object WrongPassword : BackupError

    /** Not a Snippets encrypted backup. */
    data object NotABackup : BackupError
    data class UnsupportedVersion(val version: Long) : BackupError

    /** Damaged or modified. */
    data object Damaged : BackupError

    /** The backup belongs to a different vault than the one on this device. */
    data object DifferentVault : BackupError

    /** Same vault, different keys. */
    data object DifferentKeys : BackupError
    data class Conflicts(val conflicts: List<ImportConflict>) : BackupError

    /** The library is quarantined: no backup can be made, and a restore has to be the explicit recovery. */
    data object RecoveryRequired : BackupError

    /** A recovery was asked for a library that can be read again. */
    data object RecoveryNotRequired : BackupError

    /** The owner check failed, or the vault cannot be used. */
    data class Vault(val error: VaultError) : BackupError
    data object Unknown : BackupError
}

/** The result of a backup step. A cancelled prompt is not an error. */
sealed interface BackupResult<out T> {
    data class Success<out T>(val value: T) : BackupResult<T>
    data object Cancelled : BackupResult<Nothing>
    data class Failure(val error: BackupError) : BackupResult<Nothing>
}

/**
 * Encrypted backups of the whole library (screens-settings-data.md §10), behind
 * `core.backup.EncryptedBackupService`. Every function is main-safe; the password derivation
 * takes a second or more and stops when the caller is cancelled.
 *
 * Passwords are neither kept nor modified: the caller wipes them.
 */
interface LibraryBackup {
    /**
     * A backup of every ordinary snippet and, as ciphertext, every secure one. With secure
     * snippets it authenticates first (`Export an encrypted backup`), every time.
     */
    suspend fun create(password: CharArray): BackupResult<BackupFile>

    /** Checks the password and everything inside. Changes nothing. */
    suspend fun open(data: ByteArray, password: CharArray): BackupResult<OpenedBackup>

    /**
     * Merges [backup] into the library in one transaction. With secure snippets in it, it
     * authenticates first (`Import an encrypted backup`), before anything is written.
     *
     * @param replaceQuarantined The explicit recovery of an unreadable library: the ordinary half
     *   replaces it. Legal only while the library is quarantined, and then the only legal way.
     */
    suspend fun restore(backup: OpenedBackup, replaceQuarantined: Boolean = false): BackupResult<BackupCounts>
}
