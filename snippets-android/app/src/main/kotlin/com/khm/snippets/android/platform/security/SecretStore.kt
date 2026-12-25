package com.khm.snippets.android.platform.security

import android.content.Context
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.DomainSeparated
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticStorageArea
import com.khm.snippets.core.diagnostics.DiagnosticStorageOperation
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.io.AtomicFileWriter
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.ProviderException
import javax.crypto.AEADBadTagException

/** What reading a secret found. Only [Absent] means that nothing is stored. */
sealed interface SecretRead {
    /** The caller wipes [value]. */
    class Found(val value: ByteArray) : SecretRead {
        override fun toString(): String = "Found(<hidden>)"
    }

    data object Absent : SecretRead

    /**
     * Something is stored and can never be opened again: the file was altered, or the device
     * lost its Keystore key. The secret has to come from the user once more; [SecretStore.write]
     * replaces it.
     */
    data object Damaged : SecretRead

    /** The store could not answer now. Nothing may be concluded, minted or overwritten from this. */
    data object Unavailable : SecretRead
}

/** A secret could not be written or removed. What was stored before is still there. */
class SecretStoreException(message: String, cause: Throwable) : Exception(message, cause)

/**
 * Small secrets that background work needs without the owner: Git library keys, access tokens,
 * the cloud library key. Encrypted by a Keystore key that asks for no authentication, in files
 * outside every backup; readable from the first unlock after a restart on, like Apple's
 * `AfterFirstUnlock`, because app storage itself is locked until then.
 *
 * A name is a stable identifier of the caller's choosing (`git-library-v1-<hash>`). It is bound
 * into the encryption, so a file moved under another name does not open, and it appears in no
 * file name, log or error.
 *
 * Functions block: call them off the main thread. They are safe from any thread. Values are
 * neither kept nor modified; a value returned belongs to the caller, who wipes it.
 */
interface SecretStore {
    fun read(name: String): SecretRead

    /** Stores [value], replacing what is there in one step. */
    @Throws(SecretStoreException::class)
    fun write(name: String, value: ByteArray)

    /** Removing a secret that is not there succeeds. */
    @Throws(SecretStoreException::class)
    fun remove(name: String)
}

/**
 * [SecretStore] on the Android Keystore.
 *
 * ```
 * file = version(1) ‖ nonce(12) ‖ ciphertext ‖ tag(16)
 * AAD  = domainSeparated("snip.android.secret.v1", version, name)
 * ```
 */
class KeystoreSecretStore internal constructor(
    private val folder: File,
    private val diagnostics: Diagnostics,
    private val keys: KeystoreKeys,
    private val alias: String = ALIAS,
) : SecretStore {

    constructor(context: Context, diagnostics: Diagnostics = Diagnostics.None) :
        this(File(context.noBackupFilesDir, FOLDER), diagnostics, KeystoreKeys())

    private val lock = Any()

    override fun read(name: String): SecretRead = synchronized(lock) {
        try {
            val file = file(name)
            if (!file.exists()) {
                // `exists` also answers false when the folder cannot be read.
                if (folder.exists() && folder.list() == null) throw IOException("the secret folder cannot be read")
                return SecretRead.Absent
            }
            val data = file.readBytes()
            if (data.firstOrNull() != VERSION || !keys.contains(alias)) return SecretRead.Damaged
            SecretRead.Found(keys.open(alias, data.copyOfRange(1, data.size), additionalData(name)))
        } catch (failure: AEADBadTagException) {
            report(DiagnosticStorageOperation.READ, failure)
            SecretRead.Damaged
        } catch (failure: IOException) {
            unavailable(failure)
        } catch (failure: GeneralSecurityException) {
            unavailable(failure)
        } catch (failure: ProviderException) {
            unavailable(failure)
        }
    }

    override fun write(name: String, value: ByteArray) = changing(DiagnosticStorageOperation.WRITE) {
        if (!keys.contains(alias)) keys.generateUnbound(alias)
        val sealed = keys.seal(alias, value, additionalData(name))
        AtomicFileWriter.write(Bytes.concat(byteArrayOf(VERSION), sealed), file(name), folder)
    }

    override fun remove(name: String) = changing(DiagnosticStorageOperation.REMOVE) {
        AtomicFileWriter.removeDurablyIfPresent(file(name).also { folder.mkdirs() })
    }

    private inline fun changing(operation: DiagnosticStorageOperation, block: () -> Unit) = synchronized(lock) {
        try {
            block()
        } catch (failure: IOException) {
            report(operation, failure)
            throw SecretStoreException("the secret could not be saved", failure)
        } catch (failure: GeneralSecurityException) {
            report(operation, failure)
            throw SecretStoreException("the secret could not be saved", failure)
        } catch (failure: ProviderException) {
            report(operation, failure)
            throw SecretStoreException("the secret could not be saved", failure)
        }
    }

    private fun unavailable(failure: Exception): SecretRead {
        report(DiagnosticStorageOperation.READ, failure)
        return SecretRead.Unavailable
    }

    private fun report(operation: DiagnosticStorageOperation, failure: Throwable) =
        diagnostics.record(DiagnosticEvent.StorageFailure(DiagnosticStorageArea.SECRET_STORE, operation, diagnosticFailure(failure)))

    private fun additionalData(name: String): ByteArray = DomainSeparated.encode(AAD_DOMAIN, byteArrayOf(VERSION), Utf8.encode(name))

    private fun file(name: String) =
        File(folder, "secret-${hex(MessageDigest.getInstance("SHA-256").digest(Utf8.encode(name)).copyOf(DIGEST_BYTES))}.bin")

    internal companion object {
        const val FOLDER = "secrets"
        const val ALIAS = "snippets.secrets.kek.v1"
        private const val AAD_DOMAIN = "snip.android.secret.v1"
        private const val VERSION: Byte = 1
        private const val DIGEST_BYTES = 16
    }
}
