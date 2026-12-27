package com.khm.snippets.core.crypto

import org.junit.Test
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CurvesTest {
    private fun hex(text: String) = Bytes.fromHex(text)!!

    /** RFC 8032 §7.1, tests 1, 2 and 3. */
    @Test
    fun ed25519GivesTheSignaturesOfTheRfc() {
        val cases = listOf(
            listOf(
                "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
                "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", "",
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            listOf(
                "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
                "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", "72",
                "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            listOf(
                "c5aa8df43f9f837bedb7442f31dcb7b166d38535076f094b85ce3a2e0b4458f7",
                "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025", "af82",
                "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
        )
        for ((seed, publicKey, message, signature) in cases) {
            assertEquals(publicKey, Bytes.toHex(Ed25519.publicKey(hex(seed))))
            assertEquals(signature, Bytes.toHex(Ed25519.sign(hex(seed), hex(message))))
        }
    }

    /**
     * Ed25519 is deterministic, so the JDK's provider has to give the same bytes for any key and message. A device
     * offers its key store for these keys, which takes no key from outside: there the digest of the signatures that
     * agreed with the JDK stands in for it.
     */
    @Test
    fun ed25519AgreesWithTheJdk() {
        val jdk = Security.getProvider("SunEC")
        val random = Random(20260729)
        val prefix = hex("302e020100300506032b657004220420")
        val all = MessageDigest.getInstance("SHA-256")
        repeat(200) {
            val seed = ByteArray(32).also(random::nextBytes)
            val message = ByteArray(random.nextInt(200)).also(random::nextBytes)
            val signature = Ed25519.sign(seed, message)
            if (jdk != null) {
                val expected = Signature.getInstance("Ed25519", jdk).run {
                    initSign(KeyFactory.getInstance("Ed25519", jdk).generatePrivate(PKCS8EncodedKeySpec(prefix + seed)))
                    update(message)
                    sign()
                }
                assertContentEquals(expected, signature)
            }
            all.update(signature)
        }
        assertEquals("78fbd79a8979fa421e34fcabb2e6ce2a7e704070ef7bf45ad7472ceccde22d11", Bytes.toHex(all.digest()))
        assertTrue(jdk != null || System.getProperty("java.vm.name") == "Dalvik")
    }

    @Test
    fun p256SecretsAgreeAndKeysAreChecked() {
        repeat(40) {
            val first = P256.generate()
            val second = P256.generate()
            assertEquals(P256.PUBLIC_KEY_BYTES, first.publicKey.size)
            assertEquals(P256.PRIVATE_KEY_BYTES, first.privateKey.size)
            assertContentEquals(P256.sharedSecret(first.privateKey, second.publicKey), P256.sharedSecret(second.privateKey, first.publicKey))
            assertTrue(P256.isPair(first.privateKey, first.publicKey))
            assertFalse(P256.isPair(first.privateKey, second.publicKey))
        }
    }

    @Test
    fun p256RefusesWhatIsNoKey() {
        val pair = P256.generate()
        val offCurve = pair.publicKey.copyOf().also { it[64] = (it[64].toInt() xor 1).toByte() }
        val tooLarge = ByteArray(65) { 0xff.toByte() }.also { it[0] = 4 }
        val compressed = pair.publicKey.copyOf().also { it[0] = 2 }
        for (bad in listOf(offCurve, tooLarge, compressed, pair.publicKey.copyOf(64), ByteArray(65).also { it[0] = 4 }, ByteArray(0))) {
            assertFalse(P256.isPublicKey(bad))
            assertNull(P256.sharedSecret(pair.privateKey, bad))
            assertFalse(P256.isPair(pair.privateKey, bad))
        }
        val order = hex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
        for (bad in listOf(ByteArray(32), order, ByteArray(31) { 1 })) assertNull(P256.sharedSecret(bad, pair.publicKey))
        // The mirrored point has the same shared secrets, and is still not the public half.
        val p = java.math.BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
        val y = java.math.BigInteger(1, pair.publicKey.copyOfRange(33, 65))
        val mirrored = pair.publicKey.copyOf(33) + (p - y).toByteArray().let { ByteArray(maxOf(0, 32 - it.size)) + it.takeLast(32) }
        assertTrue(P256.isPublicKey(mirrored))
        assertFalse(P256.isPair(pair.privateKey, mirrored))
    }
}
