package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.P256
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.wire.PortableKeyBundle

/**
 * The library's key on its way to another device, and in the envelope the recovery kit opens
 * (`LibraryKeyBootstrap.swift`). The server keeps both and can open neither.
 *
 * ```
 * pairing:  ECDH(P-256, a new sender key, the recipient's key)
 *           key = HKDF-SHA256(secret, salt = pairing nonce, info = aad)
 *           {"nonce","schemaVersion":1,"sealed": ciphertext ‖ tag,"senderPublicKey"}
 * recovery: key = HKDF-SHA256(kit secret, salt = "snippets-recovery-salt-v1", info = aad)
 *           nonce ‖ ciphertext ‖ tag
 * ```
 */
internal object CloudKeyEnvelopes {
    const val PAIRING_ALGORITHM = "snippets-pairing-p256-hkdf-sha256-aes256gcm-v1"
    const val RECOVERY_ALGORITHM = "snippets-recovery-hkdf-sha256-aes256gcm-v1"
    private const val MAXIMUM_BYTES = 4_096
    private const val PAIRING_SCHEMA = 1
    private val PAIRING_KEYS = setOf("schemaVersion", "senderPublicKey", "nonce", "sealed")

    /** Only the holder of the private key behind [invitation] can open the result. */
    fun sealForPairing(
        bundle: PortableKeyBundle,
        invitation: CloudPairingInvitation,
        sender: P256.KeyPair = P256.generate(),
        nonces: NonceSource = NonceSource.System,
    ): ByteArray {
        val nonce = nonces.nextNonce()
        val aad = pairingAad(invitation)
        val sealed = withPairingKey(sender.privateKey, invitation.recipient.publicKey, invitation, aad) { key ->
            withPlaintext(bundle) { AesGcm.seal(key, nonce, it, aad) }
        }
        return CloudJson.encode(
            "schemaVersion" to PAIRING_SCHEMA.json, "senderPublicKey" to sender.publicKey.base64UrlJson(),
            "nonce" to nonce.base64UrlJson(), "sealed" to sealed.base64UrlJson(),
        )
    }

    @Throws(CloudKeyFailure::class)
    fun openPairing(envelope: ByteArray, pending: CloudPendingPairing): PortableKeyBundle {
        if (envelope.size > MAXIMUM_BYTES) invalidFormat()
        val fields = CloudJson.exact(envelope, PAIRING_KEYS, ::invalidFormat)
        val senderKey = fields.urlBytes("senderPublicKey")
        val nonce = fields.urlBytes("nonce")
        val sealed = fields.urlBytes("sealed")
        if (fields.int("schemaVersion") != PAIRING_SCHEMA || nonce.size != AesGcm.NONCE_BYTES ||
            sealed.size < AesGcm.TAG_BYTES || !P256.isPublicKey(senderKey)
        ) {
            invalidFormat()
        }
        val aad = pairingAad(pending.invitation)
        return withPairingKey(pending.draft.privateKey, senderKey, pending.invitation, aad) { key ->
            bundle(AesGcm.open(key, nonce, sealed, aad))
        }
    }

    /** Whoever has [kit] can open the result. */
    fun sealForRecovery(bundle: PortableKeyBundle, kit: CloudRecoveryKit, nonces: NonceSource = NonceSource.System): ByteArray {
        val nonce = nonces.nextNonce()
        val aad = recoveryAad(kit)
        return withRecoveryKey(kit, aad) { key ->
            withPlaintext(bundle) { Bytes.concat(nonce, AesGcm.seal(key, nonce, it, aad)) }
        }
    }

    @Throws(CloudKeyFailure::class)
    fun openRecovery(envelope: ByteArray, kit: CloudRecoveryKit): PortableKeyBundle {
        if (envelope.size !in AesGcm.COMBINED_OVERHEAD_BYTES..MAXIMUM_BYTES) invalidFormat()
        val aad = recoveryAad(kit)
        return withRecoveryKey(kit, aad) { key -> bundle(AesGcm.openCombined(key, envelope, aad)) }
    }

    private fun bundle(plaintext: ByteArray?): PortableKeyBundle {
        if (plaintext == null) throw CloudKeyFailure.Cryptographic()
        try {
            return PortableKeyBundle.fromJson(plaintext)
        } catch (_: PortableKeyBundle.Failure) {
            throw CloudKeyFailure.Cryptographic()
        } finally {
            plaintext.fill(0)
        }
    }

    private inline fun <T> withPlaintext(bundle: PortableKeyBundle, use: (ByteArray) -> T): T {
        val plaintext = bundle.jsonData()
        try {
            return use(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    private inline fun <T> withPairingKey(
        privateKey: ByteArray, publicKey: ByteArray, invitation: CloudPairingInvitation, aad: ByteArray, use: (ByteArray) -> T,
    ): T {
        val secret = P256.sharedSecret(privateKey, publicKey) ?: invalidFormat()
        val key = Hkdf.deriveKey(secret, salt = invitation.recipient.nonce, info = aad)
        try {
            return use(key)
        } finally {
            secret.fill(0)
            key.fill(0)
        }
    }

    private inline fun <T> withRecoveryKey(kit: CloudRecoveryKit, aad: ByteArray, use: (ByteArray) -> T): T {
        val key = Hkdf.deriveKey(kit.secret, salt = Utf8.encode("snippets-recovery-salt-v1"), info = aad)
        try {
            return use(key)
        } finally {
            key.fill(0)
        }
    }

    /** The time of expiry is not part of it: a server may shorten a pairing. */
    internal fun pairingAad(invitation: CloudPairingInvitation): ByteArray = joined(
        "snippets-pairing-v2", invitation.server.text, invitation.spaceId.toString(), invitation.pairingId.toString(),
        Base64Url.encode(invitation.recipient.nonce), Base64Url.encode(invitation.recipient.publicKey),
    )

    internal fun recoveryAad(kit: CloudRecoveryKit): ByteArray =
        joined("snippets-recovery-v1", kit.server.text, kit.spaceId.toString(), kit.keyEpoch.toString())

    private fun joined(vararg parts: String): ByteArray = Utf8.encode(parts.joinToString("\u0000"))
}
