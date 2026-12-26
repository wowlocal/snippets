package com.khm.snippets.android.platform.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.core.git.OpenSshKeys
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.Signature

/** The SSH key of this device in the real Android Keystore. */
@RunWith(AndroidJUnit4::class)
class KeystoreSshSignerTest {
    private val alias = "snippets.test.ssh-${System.nanoTime()}"
    private val signer = KeystoreSshSigner(alias)

    @After
    fun delete() = signer.delete()

    @Test
    fun oneKeyIsMadeAndKeptAndItsPrivateHalfStaysInside() {
        val point = signer.publicPoint()
        assertEquals(65, point.size)
        assertArrayEquals(point, signer.publicPoint())
        assertArrayEquals("another process finds the same key", point, KeystoreSshSigner(alias).publicPoint())
        assertTrue(OpenSshKeys.publicKeyLine(point, "test").startsWith("ecdsa-sha2-nistp256 AAAA"))
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null)
        assertNull("a Keystore key has no encoding", key.encoded)
    }

    @Test
    fun itsSignaturesVerifyAndTakeTheSshForm() {
        signer.publicPoint()
        val certificate = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getCertificate(alias)
        repeat(20) { round ->
            val data = "data $round".toByteArray()
            val signature = signer.sign(data)
            assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(certificate.publicKey); update(data); verify(signature) })
            OpenSshKeys.signatureBlob(signature)
        }
    }

    @Test
    fun signingNeverMakesAKeyAndANewKeyIsAnotherOne() {
        assertThrows(GeneralSecurityException::class.java) { signer.sign(byteArrayOf(1)) }
        val first = signer.publicPoint()
        signer.delete()
        assertNotEquals(first.toList(), signer.publicPoint().toList())
    }
}
