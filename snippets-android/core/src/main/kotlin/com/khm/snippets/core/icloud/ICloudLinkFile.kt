package com.khm.snippets.core.icloud

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.vault.LinkedVault
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.vault.VaultScope
import com.khm.snippets.core.wire.PortableKeyBundle
import java.security.GeneralSecurityException

/**
 * Reader of the file an Apple device leaves in the user's own iCloud database for one phone,
 * sealed under a code the user types once (`docs/spec/05-icloud.md` §7.3).
 *
 * ```
 * aad       = "snippets-icloud-link-v1" 00 linkID
 * key       = HKDF-SHA256(ikm = code bytes, salt = "snippets-icloud-link-salt-v1", info = aad)
 * plaintext = {"accountIdentity","library","schemaVersion","vault"}
 * file      = {"algorithm","ciphertext","linkID","schemaVersion"}
 * ```
 *
 * The bytes are proven against Swift by vector `I01`. Android never writes such a file.
 */
object ICloudLinkFile {
    const val ALGORITHM = "snippets-icloud-link-hkdf-sha256-aes256gcm-v1"
    const val MAXIMUM_FILE_BYTES = 8_192
    private const val SCHEMA_VERSION = 1L
    private const val IDENTITY_BYTES = 32

    private val FILE_KEYS = setOf("algorithm", "ciphertext", "linkID", "schemaVersion")
    private val PAYLOAD_KEYS = setOf("accountIdentity", "library", "schemaVersion", "vault")
    private val VAULT_KEYS = setOf("kdf", "keyWrap", "kid", "vaultSalt", "wrapRecovery")
    private val KDF_KEYS = setOf("alg", "iterations", "saltP")

    sealed class Failure(message: String) : Exception(message) {
        /** What was typed is not a code: a typo, which its check symbol gives away. */
        class InvalidCode(val reason: RecoveryKey.Failure) : Failure("invalid code")

        /** A well-formed code that does not open this file. Also what a file that was tampered with looks like. */
        class IncorrectCode : Failure("incorrect code")
        class InvalidFile : Failure("invalid file")

        /** Written by a newer version of Snippets: update this one. */
        class UnsupportedVersion : Failure("unsupported version")

        /** The Apple device is signed in to another iCloud account than this phone. */
        class OtherAccount : Failure("other account")
    }

    /** What the phone receives. [close] wipes every key in it. */
    class Contents internal constructor(
        /** The library's wire key: the 64 bytes of `SyncKeyMaterial`. */
        val material: ByteArray,
        /** `null` when secure snippets are not set up on the Apple device. */
        val vault: LinkedVault?,
    ) : AutoCloseable {
        override fun close() {
            material.fill(0)
            vault?.close()
        }

        override fun toString(): String = "ICloudLinkFile.Contents(redacted)"
    }

    /**
     * Opens [file] with the [code] the user typed. Checked in this order: the code's own
     * check symbol, the size, the version before the shape (so that a newer file reads as
     * "update Snippets"), the shape, the seal, the account, then the keys.
     *
     * @param signedIn the account this phone signed in to. No key leaves this function for a
     *   file from another one.
     * @throws SnippetCrypto.Failure.CryptoUnavailable when the platform's cipher does not work.
     */
    @Throws(Failure::class, SnippetCrypto.Failure.CryptoUnavailable::class)
    fun open(file: ByteArray, code: CharSequence, signedIn: SyncAccountIdentity): Contents {
        val secret = try {
            RecoveryKey.decode(code)
        } catch (failure: RecoveryKey.Failure) {
            throw Failure.InvalidCode(failure)
        }
        var plaintext: ByteArray? = null
        try {
            if (file.size > MAXIMUM_FILE_BYTES) throw Failure.InvalidFile()
            val outer = objectIn(file)
            requireVersion(outer)
            if (outer.keys != FILE_KEYS || text(outer, "algorithm") != ALGORITHM) throw Failure.InvalidFile()
            val linkId = text(outer, "linkID")
            if (Uuids.parseLowercase(linkId) == null) throw Failure.InvalidFile()
            val combined = Base64Std.decodeCanonical(text(outer, "ciphertext")) ?: throw Failure.InvalidFile()

            val opened = unseal(secret, combined, Utf8.encode("snippets-icloud-link-v1\u0000$linkId"))
            plaintext = opened
            return contents(objectIn(opened), secret, signedIn)
        } finally {
            secret.fill(0)
            plaintext?.fill(0)
        }
    }

    private fun unseal(secret: ByteArray, combined: ByteArray, aad: ByteArray): ByteArray {
        val key = Hkdf.deriveKey(secret, salt = Utf8.encode("snippets-icloud-link-salt-v1"), info = aad)
        try {
            return AesGcm.openCombined(key, combined, aad) ?: throw Failure.IncorrectCode()
        } catch (failure: GeneralSecurityException) {
            throw SnippetCrypto.Failure.CryptoUnavailable(failure)
        } finally {
            key.fill(0)
        }
    }

    private fun contents(payload: Map<String, JsonValue>, secret: ByteArray, signedIn: SyncAccountIdentity): Contents {
        try {
            requireVersion(payload)
            if (payload.keys != PAYLOAD_KEYS) throw Failure.InvalidFile()
            val identity = Base64Std.decodeCanonical(text(payload, "accountIdentity"))
            if (identity == null || identity.size != IDENTITY_BYTES) throw Failure.InvalidFile()
            if (SyncAccountIdentity(identity) != signedIn) throw Failure.OtherAccount()

            val material = material(payload.getValue("library"))
            try {
                return Contents(material, vault(payload.getValue("vault"), secret))
            } catch (failure: Exception) {
                material.fill(0)
                throw failure
            }
        } finally {
            // The parser's own copy of the wire key.
            payload["library"]?.objectOrNull?.values?.forEach { (it as? JsonValue.Utf8)?.wipe() }
        }
    }

    private fun material(library: JsonValue): ByteArray {
        val json = encoded(library)
        try {
            return PortableKeyBundle.fromJson(json).use { it.material() }
        } catch (_: PortableKeyBundle.Failure) {
            throw Failure.InvalidFile()
        } finally {
            json.fill(0)
        }
    }

    /**
     * `keyWrap` is the vault key under the one-time code. It is opened here and dropped;
     * `wrapRecovery` answers to the recovery key the user keeps, and is what stays.
     */
    private fun vault(value: JsonValue, secret: ByteArray): LinkedVault? {
        if (value.isNull) return null
        val fields = value.objectOrNull?.takeIf { it.keys == VAULT_KEYS } ?: throw Failure.InvalidFile()
        val kdf = fields.getValue("kdf").objectOrNull?.takeIf { it.keys == KDF_KEYS } ?: throw Failure.InvalidFile()
        val scope = VaultScope(
            kid = text(fields, "kid"),
            vaultSalt = text(fields, "vaultSalt"),
            kdf = VaultKdfParameters(
                alg = text(kdf, "alg"),
                iterations = kdf.getValue("iterations").longOrNull ?: throw Failure.InvalidFile(),
                saltP = text(kdf, "saltP"),
            ),
            wrapRecovery = fields.getValue("wrapRecovery").let { if (it.isNull) null else text(fields, "wrapRecovery") },
        )
        val salt = scope.vaultSaltBytes
        if (!scope.isWellFormed || salt == null) throw Failure.InvalidFile()
        val key = try {
            KeyWrap.unwrap(text(fields, "keyWrap"), secret, KeyWrap.Purpose.RECOVERY, scope.kid, salt)
        } catch (_: KeyWrap.Failure) {
            // The code has opened the file, so it is not the code that is wrong.
            throw Failure.InvalidFile()
        } catch (failure: SnippetCrypto.Failure) {
            throw if (failure is SnippetCrypto.Failure.CryptoUnavailable) failure else Failure.InvalidFile()
        }
        try {
            return LinkedVault(scope, key)
        } finally {
            key.fill(0)
        }
    }

    private fun requireVersion(json: Map<String, JsonValue>) {
        val version = json["schemaVersion"]?.longOrNull ?: throw Failure.InvalidFile()
        if (version > SCHEMA_VERSION) throw Failure.UnsupportedVersion()
        if (version != SCHEMA_VERSION) throw Failure.InvalidFile()
    }

    private fun objectIn(data: ByteArray): Map<String, JsonValue> = try {
        CanonicalJson.parse(data).objectOrNull
    } catch (_: CanonicalJson.Failure) {
        null
    } ?: throw Failure.InvalidFile()

    private fun encoded(value: JsonValue): ByteArray = try {
        CanonicalJson.encode(value)
    } catch (_: CanonicalJson.Failure) {
        throw Failure.InvalidFile()
    }

    private fun text(json: Map<String, JsonValue>, key: String): String =
        json[key]?.textOrNull ?: throw Failure.InvalidFile()
}
