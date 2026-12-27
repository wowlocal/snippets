package com.khm.snippets.core.cloud

import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** The JDK's own Ed25519, for tests: Android has none before API 33. */
internal object JdkEd25519 {
    private val X509_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00)

    fun verifies(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean = try {
        Signature.getInstance("Ed25519").run {
            initVerify(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(X509_PREFIX + publicKey)))
            update(message)
            verify(signature)
        }
    } catch (_: java.security.SignatureException) {
        false
    }
}
