package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Ed25519
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.wire.SyncKeyMaterial
import java.security.MessageDigest
import java.util.UUID

/**
 * Proves to the server that this device holds the library's key, for the actions a stolen
 * sign-in must not be enough for: letting in another device and replacing the recovery kit
 * (`LibraryActionAuthorization` in `LibraryKeyBootstrap.swift`).
 *
 * The signing key follows from the library's key, the server and the library, so every device
 * has it and nobody stores it. The server knows the public half.
 */
internal object LibraryActionAuthority {
    const val CAPABILITY = "library-action-proof-v1"
    const val NONCE_BYTES = 32

    /** What a request carries as proof: the server's challenge, signed. */
    class Proof(val challengeId: UUID, val signature: ByteArray) {
        override fun toString(): String = "LibraryActionAuthority.Proof(redacted)"
    }

    fun publicKey(material: ByteArray, server: CloudOrigin, serverInstanceId: UUID, spaceId: UUID): ByteArray =
        withSeed(material, server, serverInstanceId, spaceId, Ed25519::publicKey)

    fun sign(nonce: ByteArray, challengeId: UUID, material: ByteArray, server: CloudOrigin, serverInstanceId: UUID, spaceId: UUID): Proof {
        if (nonce.size != NONCE_BYTES) invalidFormat()
        val message = Bytes.concat(Utf8.encode("snippets-library-action-proof-v1\n"), nonce)
        return Proof(challengeId, withSeed(material, server, serverInstanceId, spaceId) { Ed25519.sign(it, message) })
    }

    private inline fun <T> withSeed(material: ByteArray, server: CloudOrigin, serverInstanceId: UUID, spaceId: UUID, use: (ByteArray) -> T): T {
        if (material.size != SyncKeyMaterial.MATERIAL_BYTE_COUNT) invalidFormat()
        val key = material.copyOfRange(0, 32)
        val context = "snippets-library-action-signing-v1\n${server.text}\n$serverInstanceId\n$spaceId"
        val seed = Hkdf.deriveKey(key, salt = material.copyOfRange(32, 64), info = Utf8.encode(context))
        try {
            return use(seed)
        } finally {
            key.fill(0)
            seed.fill(0)
        }
    }

    /** What a proof for storing [ciphertext] as the recovery envelope is about. */
    fun recoveryHash(keyEpoch: Int, expectedVersion: Int?, ciphertext: ByteArray): ByteArray = sha256(
        "snippets-recovery-action-v1", keyEpoch.toString(), expectedVersion?.toString() ?: "null",
        CloudKeyEnvelopes.RECOVERY_ALGORITHM, Base64Std.encode(ciphertext),
    )

    /** What a proof for answering a pairing with [ciphertext] is about. */
    fun pairingHash(pairingId: UUID, recipientKeyHash: ByteArray, ciphertext: ByteArray): ByteArray = sha256(
        "snippets-pairing-action-v1", pairingId.toString(), Base64Std.encode(recipientKeyHash),
        CloudKeyEnvelopes.PAIRING_ALGORITHM, Base64Std.encode(ciphertext),
    )

    private fun sha256(vararg lines: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(Utf8.encode(lines.joinToString("\n")))
}
