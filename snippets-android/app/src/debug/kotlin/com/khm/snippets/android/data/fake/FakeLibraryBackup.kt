package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.BackupCounts
import com.khm.snippets.android.data.BackupError
import com.khm.snippets.android.data.BackupFile
import com.khm.snippets.android.data.BackupResult
import com.khm.snippets.android.data.ImportConflict
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.OpenedBackup
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.core.backup.EncryptedBackup
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.vault.VaultRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [LibraryBackup] over the in-memory library, with the real file format and the real password
 * derivation (`core.backup.EncryptedBackup`): a file it writes opens on a Mac, and one from a
 * Mac opens here. Only the vault behind it is pretended: its key is random per process, and
 * restored bodies land in the clear in [FakeLibraryStore].
 *
 * @property iterations PBKDF2 rounds of new backups; a test lowers it.
 */
class FakeLibraryBackup(
    private val store: FakeLibraryStore,
    private val vault: FakeSecureVault,
    private val controls: FakeControls = FakeControls(),
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    @Volatile var iterations: Long = PassphraseKdf.ITERATIONS,
) : LibraryBackup {
    private class Opened(val backup: EncryptedBackup.Opened) : OpenedBackup {
        override val counts = BackupCounts(backup.ordinaryCount, backup.secureCount)
        override fun close() = backup.close()
    }

    private class Identity(val kid: String, val keyring: SnippetCrypto.Keyring)

    private var identity = Identity("vault-in-memory", SnippetCrypto.Keyring.generate())

    /** When set, every step fails with it. */
    @Volatile var error: BackupError? = null

    override suspend fun create(password: CharArray): BackupResult<BackupFile> {
        controls.pause()
        error?.let { return BackupResult.Failure(it) }
        if (store.snapshot.value.availability != LibraryAvailability.Ready) return BackupResult.Failure(BackupError.RecoveryRequired)
        val (ordinary, secure) = store.read { ordinary.toList() to secure.values.toList() }
        if (secure.isNotEmpty()) authenticate(AuthReason.ExportBackup)?.let { return it }
        return withContext(dispatcher) {
            val document = if (secure.isEmpty()) null else document(secure)
            val key = if (document == null) null else identity.keyring.libraryKey()
            val data = EncryptedBackup.seal(ordinary, document, key, password, iterations)
            BackupResult.Success(BackupFile(data, BackupCounts(ordinary.size, secure.size)))
        }
    }

    override suspend fun open(data: ByteArray, password: CharArray): BackupResult<OpenedBackup> {
        controls.pause()
        error?.let { return BackupResult.Failure(it) }
        return withContext(dispatcher) {
            try {
                BackupResult.Success(Opened(EncryptedBackup.open(data, password)))
            } catch (failure: EncryptedBackup.Failure) {
                BackupResult.Failure(
                    when (failure) {
                        is EncryptedBackup.Failure.WrongPassphrase, is EncryptedBackup.Failure.EmptyPassphrase -> BackupError.WrongPassword
                        is EncryptedBackup.Failure.InvalidFormat, is EncryptedBackup.Failure.FileTooLarge -> BackupError.NotABackup
                        is EncryptedBackup.Failure.UnsupportedSchemaVersion -> BackupError.UnsupportedVersion(failure.version)
                        is EncryptedBackup.Failure.DamagedBackup, is EncryptedBackup.Failure.InvalidPayload -> BackupError.Damaged
                    },
                )
            }
        }
    }

    override suspend fun restore(backup: OpenedBackup, replaceQuarantined: Boolean): BackupResult<BackupCounts> {
        controls.pause()
        error?.let { return BackupResult.Failure(it) }
        val opened = (backup as Opened).backup
        val quarantined = store.snapshot.value.availability == LibraryAvailability.Quarantined
        if (quarantined && !replaceQuarantined) return BackupResult.Failure(BackupError.RecoveryRequired)
        if (!quarantined && replaceQuarantined) return BackupResult.Failure(BackupError.RecoveryNotRequired)
        val incoming = opened.vault
        val hasSecureHere = store.hasSecureRecords
        if (incoming != null && hasSecureHere && incoming.kid != identity.kid) return BackupResult.Failure(BackupError.DifferentVault)
        val bodies = if (incoming == null) emptyMap() else withContext(dispatcher) { bodies(incoming, opened.vaultKey()!!) }
        if (incoming != null) authenticate(AuthReason.ImportBackup)?.let { return it }
        val conflicts = store.mutate {
            val existing = if (replaceQuarantined) emptyList() else ordinary.toList()
            val found = ImportRules.conflicts(opened.snippets, existing, secure.values.map { it.shell }) + secureConflicts(incoming, existing)
            if (found.isNotEmpty()) return@mutate found.take(ImportConflict.MAXIMUM_REPORTED)
            if (replaceQuarantined) {
                ordinary.clear()
                opened.snippets.mapTo(ordinary, ImportRules::normalized)
                availability = LibraryAvailability.Ready
            } else {
                for (snippet in opened.snippets) ImportRules.upsert(ImportRules.normalized(snippet), ordinary)
            }
            for (record in incoming?.records.orEmpty()) secure[record.id] = FakeSecureRecord(record.shell, bodies.getValue(record.id))
            emptyList()
        }
        if (conflicts.isNotEmpty()) return BackupResult.Failure(BackupError.Conflicts(conflicts))
        if (incoming != null && !hasSecureHere) {
            opened.vaultKey()?.let { key -> identity = Identity(incoming.kid, SnippetCrypto.Keyring(key, incoming.vaultSaltBytes!!)) }
            vault.setVault(exists = true)
        }
        return BackupResult.Success(backup.counts)
    }

    private suspend fun authenticate(reason: AuthReason): BackupResult<Nothing>? = when (val result = vault.authenticateOnce(reason)) {
        null -> null
        VaultResult.Cancelled -> BackupResult.Cancelled
        is VaultResult.Failure -> BackupResult.Failure(BackupError.Vault(result.error))
        is VaultResult.Success -> null
    }

    private fun secureConflicts(incoming: VaultDocument?, ordinary: List<com.khm.snippets.core.model.Snippet>): List<ImportConflict> =
        incoming?.records.orEmpty().mapNotNull { record ->
            val shell = record.shell
            val key = ImportRules.foldedKeyword(shell)
            ordinary.firstOrNull { it.id == shell.id }?.let { ImportConflict.SecureIdIsOrdinary(shell.displayName, it.displayName) }
                ?: ordinary.firstOrNull { key.isNotEmpty() && ImportRules.foldedKeyword(it) == key }
                    ?.let { ImportConflict.SecureKeywordIsTaken(shell.displayName, shell.normalizedKeyword, it.displayName) }
        }

    private fun document(records: List<FakeSecureRecord>): VaultDocument = VaultDocument(
        kid = identity.kid,
        vaultSalt = Base64Url.encode(identity.keyring.salt()),
        kdf = VaultKdfParameters(PassphraseKdf.ALGORITHM, PassphraseKdf.ITERATIONS, Base64Url.encode(PassphraseKdf.makeSalt())),
        records = records.map { record ->
            val body = Utf8.encode(record.body)
            VaultRecord(
                id = record.shell.id,
                name = record.shell.name,
                keyword = record.shell.normalizedKeyword,
                tags = record.shell.tags,
                isEnabled = record.shell.isEnabled,
                isPinned = record.shell.isPinned,
                createdAt = record.shell.createdAt,
                updatedAt = record.shell.updatedAt,
                hlc = Hlc.foreign(record.shell.updatedAt),
                contentHash = SnippetCrypto.contentHash(body, identity.keyring),
                sealed = SnippetCrypto.seal(body, SnippetCrypto.RecordContext(identity.kid, record.shell.id), identity.keyring),
            )
        },
    )

    private fun bodies(document: VaultDocument, key: ByteArray): Map<java.util.UUID, String> =
        SnippetCrypto.Keyring(key, document.vaultSaltBytes!!).use { ring ->
            document.records.associate { record ->
                val body = SnippetCrypto.open(record.sealed, SnippetCrypto.RecordContext(document.kid, record.id), ring)
                record.id to (Utf8.decodeStrict(body) ?: "")
            }
        }
}
