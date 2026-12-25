package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.git.testing.SoftwareSshSigner
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Host-key trust and the OpenSSH encodings: `GitSSHSupportTests.swift`, and the DER conversion Swift leaves to its library. */
class GitSshSupportTest {
    private val example = GitSshLocation("git", "example.com", null, "a", scpStyle = true)

    @Test fun fingerprintsMatchOpenSsh() {
        assertEquals(ED25519_FINGERPRINT, OpenSshKeys.fingerprint(ED25519))
        assertEquals(ECDSA_FINGERPRINT, OpenSshKeys.fingerprint("$ECDSA comment"))
        assertNull(OpenSshKeys.fingerprint("ssh-ed25519"))
        assertNull(OpenSshKeys.fingerprint("ssh-ed25519 not-base64!"))
        assertEquals(ED25519, OpenSshKeys.keyText(blob(ED25519)))
        assertEquals("unknown", OpenSshKeys.keyType(byteArrayOf(0, 0, 0, 1, 7)))
        assertEquals("unknown", OpenSshKeys.keyType(byteArrayOf(0x7f, 0, 0, 0)))
    }

    @Test fun hostIdsFollowKnownHosts() {
        assertEquals("github.com", GitSshHostKeyStore.hostId(GitSshLocation("git", "GitHub.com", null, "a", true)))
        assertEquals("h", GitSshHostKeyStore.hostId(GitSshLocation("git", "h", 22, "/a", false)))
        assertEquals("[h]:2222", GitSshHostKeyStore.hostId(GitSshLocation("git", "h", 2222, "/a", false)))
    }

    /** Trust needs the user's confirmation of exactly the presented key, and a different key later is never accepted silently. */
    @Test fun hostKeysAreTrustedOnlyAfterConfirmationAndChangesAreRefused() {
        val storage = GitSshTrustedKeys.InMemory()
        val store = GitSshHostKeyStore(storage)
        assertEquals(GitSshHostKeyStore.Verdict.UNKNOWN, store.check("example.com", "$ED25519 comment"))
        val presented = assertNotNull(store.presentedKey(example))
        assertEquals(ED25519_FINGERPRINT, presented.fingerprint)
        assertFalse(presented.replacesTrustedKey)
        assertFalse(store.trustPresentedKey(example, ECDSA_FINGERPRINT))
        assertEquals(GitSshHostKeyStore.Verdict.UNKNOWN, store.check("example.com", ED25519))
        assertTrue(store.trustPresentedKey(example, ED25519_FINGERPRINT))
        assertEquals(ED25519, store.trustedKey(example))
        assertEquals(GitSshHostKeyStore.Verdict.TRUSTED, store.check("example.com", ED25519))
        assertNull(store.presentedKey(example))

        assertEquals(GitSshHostKeyStore.Verdict.CHANGED, store.check("example.com", ECDSA))
        assertEquals(ED25519, store.trustedKey(example), "a changed key is not stored until confirmed")
        assertEquals(true, store.presentedKey(example)?.replacesTrustedKey)
        // Another store over the same preferences sees the trusted key, not the pending one.
        assertEquals(GitSshHostKeyStore.Verdict.TRUSTED, GitSshHostKeyStore(storage).check("example.com", ED25519))
        // Keys of other hosts stay when one is confirmed.
        store.check("[h]:2222", ECDSA)
        assertTrue(store.trustPresentedKey(GitSshLocation(null, "h", 2222, "/a", false), ECDSA_FINGERPRINT))
        assertEquals(setOf("example.com", "[h]:2222"), storage.load().keys)
    }

    /** What the four hosts presented to `ssh-keyscan` on 2026-12-25. Only port 22 of the exact host counts, and it is never trust. */
    @Test fun publishedFingerprintsAreRecognizedAndStillNeedConfirmation() {
        val scanned = mapOf(
            "github.com" to ("GitHub" to "SHA256:p2QAMXNIC1TJYWeIOttrVc98/R1BUFWu3/LiyKgUfQM"),
            "gitlab.com" to ("GitLab" to "SHA256:HbW3g8zUjNSksFbqTiUWPWg2Bq1x8xdGUrliXFzSnUw"),
            "codeberg.org" to ("Codeberg" to "SHA256:T9FYDEHELhVkulEKKwge5aVhVTbqCW0MIRwAfpARs/E"),
            "bitbucket.org" to ("Bitbucket" to "SHA256:FC73VB6C4OQLSCrjEayhMp9UMxS97caD/Yyi2bhW/J0"),
        )
        for ((host, expected) in scanned) {
            val (name, fingerprint) = expected
            fun at(host: String, port: Int?) = GitSshHostKeyStore.publisher(fingerprint, GitSshLocation("git", host, port, "/a", false))
            assertEquals(name, at(host, null))
            assertEquals(name, at(host.uppercase(), 22))
            assertNull(at(host, 2222))
            assertNull(at("$host.example.com", null))
            assertNull(GitSshHostKeyStore.publisher(ECDSA_FINGERPRINT, GitSshLocation("git", host, null, "/a", false)))
        }
    }

    @Test fun publicKeyEncodingMatchesOpenSsh() {
        val point = blob(ECDSA).let { it.copyOfRange(it.size - 65, it.size) }
        assertEquals("$ECDSA snippets-android", OpenSshKeys.publicKeyLine(point, "snippets-android"))
        assertFailsWith<IllegalArgumentException> { OpenSshKeys.publicKeyBlob(point.copyOf(64)) }
    }

    /** A coordinate below 2^248 has a shorter `BigInteger`; it must still take 32 bytes. */
    @Test fun coordinatesArePaddedTo32Bytes() {
        val parameters = (SoftwareSshSigner().let { signer ->
            // Any P-256 key will do for its parameters.
            java.security.KeyPairGenerator.getInstance("EC").apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }
                .generateKeyPair().public as ECPublicKey
        }).params
        val point = ECPoint(BigInteger.ONE, BigInteger.valueOf(2).pow(255))
        val key = object : ECPublicKey {
            override fun getW() = point
            override fun getParams() = parameters
            override fun getAlgorithm() = "EC"
            override fun getFormat() = null
            override fun getEncoded() = null
        }
        val bytes = OpenSshKeys.point(key)
        assertEquals("04" + "0".repeat(63) + "1" + "80" + "0".repeat(62), Bytes.toHex(bytes))
    }

    /** `r` and `s` keep their value whatever their length: short, with a sign byte, or padded by a careless signer. */
    @Test fun derSignaturesBecomeSshSignatures() {
        val short = der("7f", "00ff")
        assertEquals("0000001365636473612d736861322d6e69737470323536" + "0000000b" + "000000017f" + "0000000200ff",
            Bytes.toHex(OpenSshKeys.signatureBlob(short)))
        // The same numbers with needless zeros in front give the same signature.
        assertContentEquals(OpenSshKeys.signatureBlob(short), OpenSshKeys.signatureBlob(der("00007f", "000000ff")))
        val long = "00" + "f".repeat(64)
        assertEquals(4 + 19 + 4 + 2 * (4 + 33), OpenSshKeys.signatureBlob(der(long, long)).size)

        for (broken in listOf("", "30", "3003", "300602017f0201", "300602017f020100", "3006020180020101", "300602017f02010100",
            "300802017f0201010101", "3180", "30050200020101", "308200060201010201 01".replace(" ", ""))) {
            assertFailsWith<IllegalArgumentException>(broken) { OpenSshKeys.signatureBlob(Bytes.fromHex(broken)!!) }
        }
    }

    /** Real signatures, read back out of the SSH encoding, still verify. A short `r` or `s` turns up in one of 128. */
    @Test fun convertedSignaturesStillVerify() {
        val signer = SoftwareSshSigner()
        val point = signer.publicPoint()
        val parameters = (java.security.KeyPairGenerator.getInstance("EC")
            .apply { initialize(java.security.spec.ECGenParameterSpec("secp256r1")) }.generateKeyPair().public as ECPublicKey).params
        val key = KeyFactory.getInstance("EC").generatePublic(
            ECPublicKeySpec(ECPoint(BigInteger(1, point.copyOfRange(1, 33)), BigInteger(1, point.copyOfRange(33, 65))), parameters),
        )
        var short = 0
        repeat(1_500) {
            val data = Random.nextBytes(64)
            val blob = OpenSshKeys.signatureBlob(signer.sign(data))
            val (name, inner) = strings(blob)
            assertEquals(OpenSshKeys.ECDSA_P256, name.decodeToString())
            val (r, s) = strings(inner)
            for (number in listOf(r, s)) {
                assertTrue(number[0] >= 0, "an mpint is not negative")
                assertTrue(number.size == 1 || number[0] != 0.toByte() || number[1] < 0, "an mpint is minimal")
            }
            if (r.size < 32 || s.size < 32) short += 1
            val verifier = Signature.getInstance("SHA256withECDSA").apply { initVerify(key); update(data) }
            assertTrue(verifier.verify(der(Bytes.toHex(r), Bytes.toHex(s))))
        }
        assertTrue(short > 0, "the sample must hold the case it is for")
    }

    private fun strings(bytes: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var offset = 0
        while (offset < bytes.size) {
            val size = BigInteger(1, bytes.copyOfRange(offset, offset + 4)).toInt()
            out.add(bytes.copyOfRange(offset + 4, offset + 4 + size))
            offset += 4 + size
        }
        return out
    }

    private fun der(r: String, s: String): ByteArray {
        fun integer(hex: String) = Bytes.fromHex(hex)!!.let { byteArrayOf(2, it.size.toByte()) + it }
        val body = integer(r) + integer(s)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun blob(key: String): ByteArray = Base64.getDecoder().decode(key.split(' ')[1])

    private companion object {
        // Vectors from `ssh-keygen -lf key.pub -E sha256`.
        const val ED25519 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAINcK+qrvyLvjvWGMLeQtH817NSz5Q/7hEoENFHn3R0CG"
        const val ED25519_FINGERPRINT = "SHA256:eXl2DPkOlBDmtcG0oIvM51+Fq/TKSOW4R688ql938oM"
        const val ECDSA = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBMOnD85tByW2CfzNyUYbMclZ93Rnf2S/ZGsFD4efxP2yPE08aNvy7jZJqQ7GJU69/jzDTB/v0hlGdBNa828Yrz4="
        const val ECDSA_FINGERPRINT = "SHA256:ypOXU3HwE/8+W+ye7jYQlGS+LCKaOBtrgwra9E1jVdg"
    }
}
