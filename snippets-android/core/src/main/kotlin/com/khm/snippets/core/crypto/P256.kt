package com.khm.snippets.core.crypto

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * P-256 key agreement in the raw forms CryptoKit uses: a public key as the 65 bytes
 * `04 ‖ x ‖ y`, a private key as its 32-byte number, a shared secret as the 32 bytes of `x`.
 */
internal object P256 {
    const val PUBLIC_KEY_BYTES = 65
    const val PRIVATE_KEY_BYTES = 32
    private const val FIELD_BYTES = 32

    class KeyPair(val publicKey: ByteArray, val privateKey: ByteArray) {
        override fun toString(): String = "P256.KeyPair(redacted)"
    }

    /** From a generated key: not every Android version has `AlgorithmParameters` for the name. */
    private val curve: ECParameterSpec by lazy { (generator().generateKeyPair().public as ECPublicKey).params }

    private fun generator(): KeyPairGenerator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }

    @Throws(GeneralSecurityException::class)
    fun generate(): KeyPair {
        val pair = generator().generateKeyPair()
        val point = (pair.public as ECPublicKey).w
        return KeyPair(
            Bytes.concat(byteArrayOf(4), fixed(point.affineX), fixed(point.affineY)),
            fixed((pair.private as ECPrivateKey).s),
        )
    }

    /** Whether [x963] is an uncompressed point of the curve. */
    fun isPublicKey(x963: ByteArray): Boolean = point(x963) != null

    /** Whether [publicKey] is the public half of [privateKey]. The platform derives none, so one signature tells. */
    @Throws(GeneralSecurityException::class)
    fun isPair(privateKey: ByteArray, publicKey: ByteArray): Boolean {
        val private = number(privateKey) ?: return false
        val point = point(publicKey) ?: return false
        val factory = KeyFactory.getInstance("EC")
        val message = ByteArray(1)
        val signature = Signature.getInstance(SIGNATURE).run {
            initSign(factory.generatePrivate(ECPrivateKeySpec(private, curve)))
            update(message)
            sign()
        }
        return Signature.getInstance(SIGNATURE).run {
            initVerify(factory.generatePublic(ECPublicKeySpec(point, curve)))
            update(message)
            verify(signature)
        }
    }

    /** `null` when either key is not one. The caller wipes the result. */
    @Throws(GeneralSecurityException::class)
    fun sharedSecret(privateKey: ByteArray, publicKey: ByteArray): ByteArray? {
        val private = number(privateKey) ?: return null
        val point = point(publicKey) ?: return null
        val factory = KeyFactory.getInstance("EC")
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(factory.generatePrivate(ECPrivateKeySpec(private, curve)))
            doPhase(factory.generatePublic(ECPublicKeySpec(point, curve)), true)
            generateSecret()
        }
        check(secret.size == FIELD_BYTES) { "an ECDH secret on P-256 is $FIELD_BYTES bytes" }
        return secret
    }

    private fun number(privateKey: ByteArray): BigInteger? =
        if (privateKey.size != PRIVATE_KEY_BYTES) null
        else BigInteger(1, privateKey).takeIf { it.signum() > 0 && it < curve.order }

    /** Checked here and not left to a provider: a point off the curve gives the private key away. */
    private fun point(x963: ByteArray): ECPoint? {
        if (x963.size != PUBLIC_KEY_BYTES || x963[0] != 4.toByte()) return null
        val x = BigInteger(1, x963.copyOfRange(1, 1 + FIELD_BYTES))
        val y = BigInteger(1, x963.copyOfRange(1 + FIELD_BYTES, PUBLIC_KEY_BYTES))
        val p = (curve.curve.field as ECFieldFp).p
        if (x >= p || y >= p) return null
        val right = x.modPow(THREE, p).add(curve.curve.a.multiply(x)).add(curve.curve.b).mod(p)
        return if (y.multiply(y).mod(p) == right) ECPoint(x, y) else null
    }

    private fun fixed(number: BigInteger): ByteArray {
        val bytes = number.toByteArray()
        val out = ByteArray(FIELD_BYTES)
        val count = minOf(bytes.size, FIELD_BYTES)
        bytes.copyInto(out, FIELD_BYTES - count, bytes.size - count)
        bytes.fill(0)
        return out
    }

    private val THREE = BigInteger.valueOf(3)
    private const val SIGNATURE = "SHA256withECDSA"
}
