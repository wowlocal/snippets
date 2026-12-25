package com.khm.snippets.android.platform.security

import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.DomainSeparated
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticStorageArea
import com.khm.snippets.core.diagnostics.DiagnosticStorageOperation
import com.khm.snippets.core.diagnostics.DiagnosticStorageState
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.io.AtomicFileWriter
import com.khm.snippets.core.vault.KeyPresence
import com.khm.snippets.core.vault.KeyStorageAvailability
import com.khm.snippets.core.vault.VaultKeyStore
import com.khm.snippets.core.vault.VaultKeyStoreException
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/**
 * [VaultKeyStore] on the Android Keystore. The 32 bytes of a vault key are HKDF input and must
 * reach app memory, so they cannot be a Keystore key themselves: they are wrapped by one, and
 * the wrapped form is a file in [folder] (under `noBackupFilesDir`, which no backup or device
 * transfer includes).
 *
 * ```
 * file = version(1) ‖ generation(16) ‖ nonce(12) ‖ ciphertext(32) ‖ tag(16)
 * AAD  = domainSeparated("snip.android.klib.v1", version ‖ generation, kid)
 * ```
 *
 * `version` is 1 for a key bound to an authentication by the Keystore and 2 for the app-level
 * gate of API 28-29 ([AuthenticationBinding]). A file of the second kind is rewritten as the
 * first when it is opened after an upgrade to API 30.
 *
 * Every vault key has a wrapping pair of its own, and the file names its `generation`. A pair is
 * never replaced under a file that needs it: when a new one is due (the platform invalidated the
 * old one) the new pair is created, the file replaced in one rename, and only then the old pair
 * deleted. A crash at any point leaves either the old state or the new one.
 *
 * What the contract asks for that is easy to get wrong: a failure is never absence. [presence]
 * answers [KeyPresence.ABSENT] only when there is no file, or when the Keystore answered that the
 * key is gone or permanently invalidated (the screen lock was removed). An altered file is
 * present and unreadable.
 */
class KeystoreVaultKeyStore internal constructor(
    private val folder: File,
    private val isDeviceSecure: () -> Boolean,
    private val diagnostics: Diagnostics,
    private val binding: AuthenticationBinding,
    private val keys: KeystoreKeys,
) : VaultKeyStore {

    constructor(context: Context, diagnostics: Diagnostics = Diagnostics.None) : this(
        folder = File(context.noBackupFilesDir, FOLDER),
        isDeviceSecure = { context.getSystemService(KeyguardManager::class.java).isDeviceSecure },
        diagnostics = diagnostics,
        binding = AuthenticationBinding.forSdk(),
        keys = KeystoreKeys(),
    )

    private class Wrapped(val version: Int, val generation: ByteArray, val sealed: ByteArray)

    private val lock = Any()

    override fun store(key: ByteArray, keyId: String) {
        validate(key)
        synchronized(lock) { guarded(DiagnosticStorageOperation.WRITE) { write(key, keyId) } }
    }

    override fun load(keyId: String): ByteArray = synchronized(lock) {
        guarded(DiagnosticStorageOperation.READ) {
            val wrapped = read(keyId) ?: throw VaultKeyStoreException.NotFound()
            val alias = unwrapAlias(keyId, wrapped.generation)
            if (!keys.contains(alias)) throw invalidated()
            val key = keys.open(alias, wrapped.sealed, additionalData(wrapped.version, wrapped.generation, keyId))
            if (key.size != SnippetCrypto.KEY_BYTE_COUNT) {
                key.fill(0)
                throw VaultKeyStoreException.InvalidKeyLength(key.size)
            }
            if (wrapped.version == VERSION_APP_GATE && binding == AuthenticationBinding.Keystore) bindAfterUpgrade(key, keyId)
            key
        }
    }

    override fun presence(keyId: String): KeyPresence = synchronized(lock) {
        try {
            val wrapped = read(keyId) ?: return KeyPresence.ABSENT
            when (keys.status(unwrapAlias(keyId, wrapped.generation), wrapped.sealed.copyOf(KeystoreKeys.NONCE_BYTES))) {
                KeyStatus.Usable -> KeyPresence.PRESENT
                KeyStatus.Missing, KeyStatus.Invalidated -> KeyPresence.ABSENT
            }
        } catch (failure: Exception) {
            report(DiagnosticStorageOperation.PROBE, failure)
            KeyPresence.UNKNOWN
        }
    }

    override fun delete(keyId: String) = synchronized(lock) {
        guarded(DiagnosticStorageOperation.REMOVE) {
            // The file first: without it the pair opens nothing, and a pair left behind is harmless.
            // Without the folder nothing was ever stored, and there is no directory to make durable.
            if (folder.exists()) AtomicFileWriter.removeDurablyIfPresent(file(keyId))
            keys.aliases(aliasPrefix(keyId)).forEach(keys::delete)
        }
    }

    override fun addIfAbsent(key: ByteArray, keyId: String): ByteArray {
        validate(key)
        return synchronized(lock) {
            try {
                load(keyId)
            } catch (_: VaultKeyStoreException.NotFound) {
                store(key, keyId)
                key.copyOf()
            }
        }
    }

    override fun availability(): KeyStorageAvailability = when {
        !isDeviceSecure() -> KeyStorageAvailability.NO_DEVICE_CREDENTIAL
        else -> try {
            keys.contains(ALIAS_ROOT)
            KeyStorageAvailability.AVAILABLE
        } catch (failure: Exception) {
            report(DiagnosticStorageOperation.PROBE, failure)
            KeyStorageAvailability.UNAVAILABLE
        }
    }

    private fun write(key: ByteArray, keyId: String) {
        if (!isDeviceSecure()) throw VaultKeyStoreException.Unavailable("the device has no screen lock")
        val version = if (binding == AuthenticationBinding.Keystore) VERSION_BOUND else VERSION_APP_GATE
        val current = try {
            read(keyId)
        } catch (_: VaultKeyStoreException.Unavailable) {
            // An altered file. The caller has the key in hand, so replacing it loses nothing.
            null
        }
        val reusable = current != null && current.version == version && keys.contains(wrapAlias(keyId, current.generation)) &&
            keys.status(unwrapAlias(keyId, current.generation), current.sealed.copyOf(KeystoreKeys.NONCE_BYTES)) == KeyStatus.Usable
        val generation = if (reusable) current.generation else Bytes.random(GENERATION_BYTES)
        if (!reusable) {
            keys.importWrappingPair(wrapAlias(keyId, generation), unwrapAlias(keyId, generation), binding)
            if (current != null) diagnostics.record(DiagnosticEvent.StorageState(DiagnosticStorageArea.VAULT_KEY, DiagnosticStorageState.RECREATED))
        }
        val sealed = keys.seal(wrapAlias(keyId, generation), key, additionalData(version, generation, keyId))
        AtomicFileWriter.write(Bytes.concat(byteArrayOf(version.toByte()), generation, sealed), file(keyId), folder)
        // Pairs no file names any more: of an invalidated key, or of an attempt that crashed.
        val live = setOf(wrapAlias(keyId, generation), unwrapAlias(keyId, generation))
        try {
            keys.aliases(aliasPrefix(keyId)).filterNot(live::contains).forEach(keys::delete)
        } catch (failure: Exception) {
            report(DiagnosticStorageOperation.REMOVE, failure)
        }
    }

    /** Best effort: the key was opened, and the old file stays valid when this fails. */
    private fun bindAfterUpgrade(key: ByteArray, keyId: String) {
        try {
            write(key, keyId)
        } catch (failure: Exception) {
            report(DiagnosticStorageOperation.WRITE, failure)
        }
    }

    /** Null when there is no file. A file that cannot be one of ours is unavailable, not absent. */
    private fun read(keyId: String): Wrapped? {
        val file = file(keyId)
        if (!file.exists()) {
            // `exists` also answers false when the folder cannot be read.
            if (folder.exists() && folder.list() == null) throw IOException("the key folder cannot be read")
            return null
        }
        val data = file.readBytes()
        val version = data.firstOrNull()?.toInt()
        if (data.size != FILE_BYTES || (version != VERSION_BOUND && version != VERSION_APP_GATE)) {
            throw VaultKeyStoreException.Unavailable("the stored key is damaged")
        }
        return Wrapped(version, data.copyOfRange(1, HEADER_BYTES), data.copyOfRange(HEADER_BYTES, data.size))
    }

    /** Runs [block], turning what the platform throws into the closed failures of the contract. */
    private inline fun <T> guarded(operation: DiagnosticStorageOperation, block: () -> T): T = try {
        block()
    } catch (failure: VaultKeyStoreException) {
        if (failure is VaultKeyStoreException.Unavailable) report(operation, failure)
        throw failure
    } catch (failure: UserNotAuthenticatedException) {
        throw VaultKeyStoreException.AuthenticationRequired(failure)
    } catch (_: KeyPermanentlyInvalidatedException) {
        throw invalidated()
    } catch (failure: AEADBadTagException) {
        report(operation, failure)
        throw VaultKeyStoreException.Unavailable("the stored key is damaged", failure)
    } catch (failure: IOException) {
        report(operation, failure)
        throw VaultKeyStoreException.Unavailable("the key file could not be used", failure)
    } catch (failure: GeneralSecurityException) {
        report(operation, failure)
        throw VaultKeyStoreException.Unavailable("the Keystore refused the operation", failure)
    } catch (failure: ProviderException) {
        report(operation, failure)
        throw VaultKeyStoreException.Unavailable("the Keystore refused the operation", failure)
    } catch (failure: IllegalStateException) {
        // What the platform throws when the screen lock vanished between the check and the import.
        report(operation, failure)
        throw VaultKeyStoreException.Unavailable("the Keystore refused the operation", failure)
    }

    private fun invalidated(): VaultKeyStoreException.NotFound {
        diagnostics.record(DiagnosticEvent.StorageState(DiagnosticStorageArea.VAULT_KEY, DiagnosticStorageState.INVALIDATED))
        return VaultKeyStoreException.NotFound()
    }

    private fun report(operation: DiagnosticStorageOperation, failure: Throwable) =
        diagnostics.record(DiagnosticEvent.StorageFailure(DiagnosticStorageArea.VAULT_KEY, operation, diagnosticFailure(failure)))

    private fun validate(key: ByteArray) {
        if (key.size != SnippetCrypto.KEY_BYTE_COUNT) throw VaultKeyStoreException.InvalidKeyLength(key.size)
    }

    private fun additionalData(version: Int, generation: ByteArray, keyId: String): ByteArray =
        DomainSeparated.encode(AAD_DOMAIN, byteArrayOf(version.toByte()) + generation, Utf8.encode(keyId))

    // A key id is not secret, but neither file names nor aliases have to spell it out.
    private fun digest(keyId: String): String = hex(MessageDigest.getInstance("SHA-256").digest(Utf8.encode(keyId)).copyOf(DIGEST_BYTES))

    private fun file(keyId: String) = File(folder, "vault-${digest(keyId)}.bin")
    private fun aliasPrefix(keyId: String) = "$ALIAS_ROOT.${digest(keyId)}."
    private fun wrapAlias(keyId: String, generation: ByteArray) = aliasPrefix(keyId) + hex(generation) + ".wrap"
    private fun unwrapAlias(keyId: String, generation: ByteArray) = aliasPrefix(keyId) + hex(generation) + ".unwrap"

    internal companion object {
        const val FOLDER = "keys"
        const val ALIAS_ROOT = "snippets.vault.kek.v1"
        const val VERSION_BOUND = 1
        const val VERSION_APP_GATE = 2
        private const val AAD_DOMAIN = "snip.android.klib.v1"
        private const val GENERATION_BYTES = 16
        private const val DIGEST_BYTES = 16
        private const val HEADER_BYTES = 1 + GENERATION_BYTES
        private const val FILE_BYTES = HEADER_BYTES + KeystoreKeys.NONCE_BYTES + SnippetCrypto.KEY_BYTE_COUNT + KeystoreKeys.TAG_BYTES
    }
}

internal fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
    for (byte in bytes) {
        append(Character.forDigit((byte.toInt() shr 4) and 0xF, 16))
        append(Character.forDigit(byte.toInt() and 0xF, 16))
    }
}
