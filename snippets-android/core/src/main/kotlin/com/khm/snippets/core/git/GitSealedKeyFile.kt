package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import java.security.GeneralSecurityException
import java.util.UUID

/** The outer framing `keys/recovery.json` and `keys/vault.json` share. */
internal object GitSealedKeyFile {
    const val MAXIMUM_BYTES = 8_192
    const val SCHEMA_VERSION = 1
    private val KEYS = setOf("algorithm", "ciphertext", "datasetID", "schemaVersion")

    /** The bytes of Foundation's sorted, pretty-printed encoder plus one line feed. */
    fun encode(algorithm: String, combined: ByteArray, datasetId: UUID): ByteArray = Utf8.encode(
        "{\n" +
            "  \"algorithm\" : \"$algorithm\",\n" +
            "  \"ciphertext\" : \"${Base64Std.encode(combined)}\",\n" +
            "  \"datasetID\" : \"${Uuids.lowercase(datasetId)}\",\n" +
            "  \"schemaVersion\" : $SCHEMA_VERSION\n" +
            "}\n",
    )

    /** `nonce ‖ ciphertext ‖ tag`, or null when `file` is not exactly such a file for this library. */
    fun decode(file: GitJsonObject, algorithm: String, datasetId: UUID): ByteArray? {
        if (file.keys != KEYS || file.integer("schemaVersion") != SCHEMA_VERSION.toLong() ||
            file.text("algorithm") != algorithm || file.text("datasetID") != Uuids.lowercase(datasetId)
        ) {
            return null
        }
        return file.text("ciphertext")?.let(Base64Std::decodeCanonical)?.takeIf { it.size >= AesGcm.COMBINED_OVERHEAD_BYTES }
    }

    fun seal(key: ByteArray, plaintext: ByteArray, additionalData: ByteArray, nonces: NonceSource): ByteArray =
        reportingUnavailableCrypto { AesGcm.sealCombined(key, nonces.nextNonce(), plaintext, additionalData) }

    /** Null when the box does not authenticate. */
    fun open(key: ByteArray, combined: ByteArray, additionalData: ByteArray): ByteArray? =
        reportingUnavailableCrypto { AesGcm.openCombined(key, combined, additionalData) }

    // A platform cipher that fails says nothing about the key or the code, so it is never
    // reported as a wrong one. CryptoKit has no such failure.
    private inline fun <T> reportingUnavailableCrypto(work: () -> T): T = try {
        work()
    } catch (failure: GeneralSecurityException) {
        throw SnippetCrypto.Failure.CryptoUnavailable(failure)
    }
}
