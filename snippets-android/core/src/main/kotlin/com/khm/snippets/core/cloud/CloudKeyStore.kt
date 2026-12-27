package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.wire.SyncKeyMaterial
import java.io.IOException

/**
 * The key of the one library this device has open (`SnippetsCloudSyncKeyStore` in
 * `SyncKeyStore.swift`): 64 bytes, key then salt. The record names its library, so that a key is
 * never used for another one. Sync only ever reads it; it comes from another device, from the
 * recovery kit, or from setting up an empty library.
 *
 * Blocks; see [CloudSecretStore].
 */
internal class CloudKeyStore(private val secrets: CloudSecretStore) {

    /** The key, which the caller wipes; `null` when there is none for [address]. */
    @Throws(IOException::class)
    fun material(address: CloudLibraryAddress): ByteArray? {
        val record = secrets.load(NAME) ?: return null
        try {
            val end = record.indexOf(SEPARATOR)
            if (end < 0 || record.size - end - 1 != SyncKeyMaterial.MATERIAL_BYTE_COUNT) return null
            if (!record.copyOf(end).contentEquals(header(address))) return null
            return record.copyOfRange(end + 1, record.size)
        } finally {
            record.fill(0)
        }
    }

    /** Replaces the key of any other library. */
    @Throws(IOException::class)
    fun install(material: ByteArray, address: CloudLibraryAddress) {
        require(material.size == SyncKeyMaterial.MATERIAL_BYTE_COUNT) { "a library key is ${SyncKeyMaterial.MATERIAL_BYTE_COUNT} bytes" }
        val record = Bytes.concat(header(address), byteArrayOf(SEPARATOR), material)
        try {
            secrets.store(NAME, record)
        } finally {
            record.fill(0)
        }
    }

    @Throws(IOException::class)
    fun erase() = secrets.delete(NAME)

    /** One line of JSON, then the raw key: the key never becomes a `String`, which could not be wiped. */
    private fun header(address: CloudLibraryAddress): ByteArray = CloudJson.encode(
        "schemaVersion" to 1.json, "server" to address.origin.text.json, "serverInstanceId" to address.serverInstanceId.json,
        "spaceId" to address.spaceId.json, "protocolMajor" to CloudLibraryAddress.PROTOCOL_MAJOR.json,
    )

    companion object {
        const val NAME = "cloud-library-key-v1"
        private const val SEPARATOR = '\n'.code.toByte()

        /** A new library's key. The caller wipes it. */
        fun mint(): ByteArray = Bytes.random(SnippetCrypto.KEY_BYTE_COUNT + SnippetCrypto.SALT_BYTE_COUNT)
    }
}
