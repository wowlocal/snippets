package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.wire.PortableKeyBundle
import java.util.UUID

/**
 * The offline way to give another device a Git library's key (`GitSyncRecovery.swift`).
 *
 * The library key (32-byte key plus 32-byte HKDF salt) never goes to the host in the
 * clear. The repository holds `keys/recovery.json`, the portable key bundle sealed under
 * a key derived from a 128-bit recovery code that only the user has.
 *
 * The code has [RecoveryKey]'s format: 27 Crockford symbols with a check symbol, so a
 * typo is reported as a typo instead of as a wrong code. It is bound to the library's
 * random dataset id, not to the host, so moving the repository keeps the code valid while
 * a code can never open a different library.
 *
 * Replacing the envelope does not revoke an older code: git history keeps every envelope.
 * Revoking a leaked code means replacing the library's keys.
 */
object GitSyncRecovery {
    const val PATH = "keys/recovery.json"
    const val ALGORITHM = "snippets-git-recovery-hkdf-sha256-aes256gcm-v1"

    sealed class Failure(message: String) : Exception(message) {
        /** Not a well-formed recovery code (length, alphabet or check symbol). */
        class InvalidCode : Failure("not a recovery code")

        /** A well-formed code that does not open this library's envelope. */
        class IncorrectCode : Failure("the recovery code does not open this library")

        /** The repository's envelope is missing, malformed, or for another library. */
        class InvalidEnvelope : Failure("the recovery envelope is not usable")

        override fun equals(other: Any?): Boolean = other is Failure && javaClass == other.javaClass
        override fun hashCode(): Int = javaClass.hashCode()
    }

    /**
     * A recovery secret for one library. Holds its own copy of the secret; [close] zeroes
     * it. [code] is a `String` that cannot be wiped, so it is built only when asked for.
     */
    class Kit(val datasetId: UUID, secret: ByteArray) : AutoCloseable {
        private val bytes = secret.copyOf()

        init {
            require(secret.size == RecoveryKey.BYTE_COUNT) { "a recovery secret is ${RecoveryKey.BYTE_COUNT} bytes" }
        }

        /** The 16 bytes. A copy the caller wipes; also the material that wraps the vault key. */
        fun secret(): ByteArray = bytes.copyOf()

        /** `XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXX`. Shown once, never stored or logged. */
        val code: String get() = RecoveryKey.formatted(bytes)

        override fun close() = bytes.fill(0)

        override fun equals(other: Any?): Boolean =
            other is Kit && datasetId == other.datasetId && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = datasetId.hashCode()
        override fun toString(): String = "GitSyncRecovery.Kit(redacted)"

        companion object {
            /** A new random code for `datasetId`. */
            fun generate(datasetId: UUID): Kit = wiping(RecoveryKey.generate()) { Kit(datasetId, it) }

            /**
             * Accepts what a person types: case, spaces, dashes and the classic
             * misreadings are normalized by [RecoveryKey.decode].
             */
            @Throws(Failure.InvalidCode::class)
            fun fromCode(code: CharSequence, datasetId: UUID): Kit {
                val secret = try {
                    RecoveryKey.decode(code)
                } catch (_: RecoveryKey.Failure) {
                    throw Failure.InvalidCode()
                }
                return wiping(secret) { Kit(datasetId, it) }
            }
        }
    }

    /** The `keys/recovery.json` bytes for `material` (64 bytes: key, then salt) under `kit`. */
    @Throws(PortableKeyBundle.Failure::class, SnippetCrypto.Failure::class)
    fun seal(material: ByteArray, kit: Kit, nonces: NonceSource = NonceSource.System): ByteArray {
        val aad = additionalData(kit.datasetId)
        val combined = PortableKeyBundle(material).use { bundle ->
            wiping(bundle.jsonData()) { plaintext ->
                wiping(key(kit, aad)) { key -> GitSealedKeyFile.seal(key, plaintext, aad, nonces) }
            }
        }
        return GitSealedKeyFile.encode(ALGORITHM, combined, kit.datasetId)
    }

    /**
     * The 64-byte material inside `file`; the caller wipes it. [Failure.IncorrectCode]
     * only when `kit` does not open a well-formed envelope of its own library.
     */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun open(file: ByteArray, kit: Kit): ByteArray {
        val combined = (if (file.size <= GitSealedKeyFile.MAXIMUM_BYTES) GitJsonObject.parse(file) else null)
            ?.let { GitSealedKeyFile.decode(it, ALGORITHM, kit.datasetId) }
            ?: throw Failure.InvalidEnvelope()
        val aad = additionalData(kit.datasetId)
        val plaintext = wiping(key(kit, aad)) { key -> GitSealedKeyFile.open(key, combined, aad) }
            ?: throw Failure.IncorrectCode()
        return wiping(plaintext) {
            try {
                PortableKeyBundle.fromJson(it).use { bundle -> bundle.material() }
            } catch (_: PortableKeyBundle.Failure) {
                throw Failure.InvalidEnvelope()
            }
        }
    }

    private fun additionalData(datasetId: UUID): ByteArray =
        Utf8.encode("snippets-git-recovery-v1\u0000${Uuids.lowercase(datasetId)}")

    private fun key(kit: Kit, aad: ByteArray): ByteArray =
        wiping(kit.secret()) { Hkdf.deriveKey(it, Utf8.encode("snippets-git-recovery-salt-v1"), info = aad) }
}

/** Runs `use` on secret bytes and zeroes them afterwards. */
internal inline fun <T> wiping(secret: ByteArray, use: (ByteArray) -> T): T = try {
    use(secret)
} finally {
    secret.fill(0)
}
