package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.vault.LibraryVaultIdentity
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.wire.SyncKeyMaterial
import java.util.UUID

/**
 * What a Git library says about its secure-snippet vault, so the library's one recovery
 * code also opens secure snippets on a new device (`GitSyncVault.swift`).
 *
 * A device that joins with the recovery code needs two more things: which vault the
 * library uses (`kid` and salt, the crypto scope of every sealed body) and the vault key
 * itself. `keys/vault.json` carries both as a [LibraryVaultIdentity]: the identity, and
 * the vault key wrapped under the library's recovery code
 * ([com.khm.snippets.core.crypto.KeyWrap], purpose `recovery`).
 *
 * The file is sealed under a key derived from the library key, with the dataset id in the
 * associated data: only a device that already opened the library can read or replace it,
 * and it cannot be moved to another library. The library key alone never yields the vault
 * key; that takes the recovery code, which no device stores.
 *
 * A passphrase wrap is never published, because a repository is exactly where an offline
 * guessing target must not go. Its parameters travel (`kdf`), without their `x` bag.
 *
 * Replacing the file does not revoke an older code: git history keeps every earlier wrap.
 */
object GitSyncVault {
    const val PATH = "keys/vault.json"
    const val ALGORITHM = "snippets-git-vault-hkdf-sha256-aes256gcm-v1"
    private val PAYLOAD_KEYS = setOf("kdf", "kid", "schemaVersion", "vaultSalt", "wrapRecovery")
    private val KDF_KEYS = setOf("alg", "iterations", "saltP")

    sealed class Failure(message: String) : Exception(message) {
        /** Missing fields, another library's file, or values outside the format. */
        class InvalidEnvelope : Failure("the vault envelope is not usable")

        /** Written by a newer build. Never replace it from this one. */
        class UnsupportedVersion : Failure("the vault envelope is from a newer version of Snippets")

        /** The library key does not open the file: another key, or tampering. */
        class IncorrectKey : Failure("the library key does not open the vault envelope")

        override fun equals(other: Any?): Boolean = other is Failure && javaClass == other.javaClass
        override fun hashCode(): Int = javaClass.hashCode()
    }

    /**
     * The `keys/vault.json` bytes for `identity`, readable with the library key `material`
     * (64 bytes: key, then salt).
     */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun seal(
        identity: LibraryVaultIdentity,
        material: ByteArray,
        datasetId: UUID,
        nonces: NonceSource = NonceSource.System,
    ): ByteArray {
        if (!isWellFormed(identity)) throw Failure.InvalidEnvelope()
        // Every text is a token without quotes or backslashes, so it needs no escaping.
        val payload = Utf8.encode(
            "{\"kdf\":{\"alg\":\"${identity.kdf.alg}\",\"iterations\":${identity.kdf.iterations}," +
                "\"saltP\":\"${identity.kdf.saltP}\"},\"kid\":\"${identity.kid}\"," +
                "\"schemaVersion\":${GitSealedKeyFile.SCHEMA_VERSION},\"vaultSalt\":\"${identity.vaultSalt}\"," +
                "\"wrapRecovery\":\"${identity.wrapRecovery}\"}",
        )
        val aad = additionalData(datasetId)
        val combined = wiping(key(material, aad)) { GitSealedKeyFile.seal(it, payload, aad, nonces) }
        return GitSealedKeyFile.encode(ALGORITHM, combined, datasetId)
    }

    /** The identity inside `file`, authenticated by the library key and bound to `datasetId`. */
    @Throws(Failure::class, SnippetCrypto.Failure::class)
    fun open(file: ByteArray, material: ByteArray, datasetId: UUID): LibraryVaultIdentity {
        val parsed = (if (file.size <= GitSealedKeyFile.MAXIMUM_BYTES) GitJsonObject.parse(file) else null)
            ?: throw Failure.InvalidEnvelope()
        // Probe the version before the shape: a newer format may carry other keys, and it
        // must read as "update Snippets", never as a damaged file to overwrite.
        val version = parsed.serializedInteger("schemaVersion")
        if (version != null && version > GitSealedKeyFile.SCHEMA_VERSION) throw Failure.UnsupportedVersion()
        val combined = GitSealedKeyFile.decode(parsed, ALGORITHM, datasetId) ?: throw Failure.InvalidEnvelope()
        val aad = additionalData(datasetId)
        val plaintext = wiping(key(material, aad)) { GitSealedKeyFile.open(it, combined, aad) }
            ?: throw Failure.IncorrectKey()
        val identity = GitJsonObject.parse(plaintext)?.let(::identity)
        if (identity == null || !isWellFormed(identity)) throw Failure.InvalidEnvelope()
        return identity
    }

    private fun identity(payload: GitJsonObject): LibraryVaultIdentity? {
        val kdf = payload.serializedObject("kdf") ?: return null
        if (payload.keys != PAYLOAD_KEYS || kdf.keys != KDF_KEYS) return null
        if (payload.integer("schemaVersion") != GitSealedKeyFile.SCHEMA_VERSION.toLong()) return null
        return LibraryVaultIdentity(
            kid = payload.text("kid") ?: return null,
            vaultSalt = payload.text("vaultSalt") ?: return null,
            kdf = VaultKdfParameters(
                alg = kdf.text("alg") ?: return null,
                iterations = kdf.integer("iterations") ?: return null,
                saltP = kdf.text("saltP") ?: return null,
            ),
            wrapRecovery = payload.text("wrapRecovery") ?: return null,
        )
    }

    /**
     * The shape every writer produces. A reader refuses anything else, so a file can never
     * smuggle an oversized or unprintable value into `vault.json`.
     */
    private fun isWellFormed(identity: LibraryVaultIdentity): Boolean =
        isToken(identity.kid, 128) &&
            identity.vaultSaltBytes?.size == SnippetCrypto.SALT_BYTE_COUNT &&
            isToken(identity.kdf.alg, 64) &&
            identity.kdf.iterations in 1L..100_000_000L &&
            isToken(identity.kdf.saltP, 128) &&
            Base64Url.decode(identity.kdf.saltP) != null &&
            isToken(identity.wrapRecovery, 1_024)

    /** Printable ASCII without quotes or backslashes, which has one JSON spelling in every encoder. */
    private fun isToken(text: String, limit: Int): Boolean =
        text.length in 1..limit && text.all { it in '\u0021'..'\u007e' && it != '"' && it != '\\' }

    private fun additionalData(datasetId: UUID): ByteArray =
        Utf8.encode("snippets-git-vault-v1\u0000${Uuids.lowercase(datasetId)}")

    /** A key of its own, so the file's key is never the one that seals records. */
    private fun key(material: ByteArray, aad: ByteArray): ByteArray {
        if (material.size != SyncKeyMaterial.MATERIAL_BYTE_COUNT) throw Failure.InvalidEnvelope()
        return wiping(material.copyOfRange(0, SnippetCrypto.KEY_BYTE_COUNT)) { root ->
            Hkdf.deriveKey(root, material.copyOfRange(SnippetCrypto.KEY_BYTE_COUNT, material.size), info = aad)
        }
    }
}
