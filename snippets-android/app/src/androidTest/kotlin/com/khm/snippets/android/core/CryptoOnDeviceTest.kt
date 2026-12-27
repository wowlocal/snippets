package com.khm.snippets.android.core

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.JcaPbkdf2HmacSha512
import com.khm.snippets.core.crypto.MacPbkdf2HmacSha512
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.crypto.Pbkdf2HmacSha512
import com.khm.snippets.core.crypto.SnippetCrypto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.system.measureTimeMillis

/**
 * What the fixtures of `:core` (which run on the device too, from its `deviceTests` jar) cannot
 * say: which providers answer, and how long the slow things take. Results go to logcat under
 * `CryptoOnDevice`.
 */
@RunWith(AndroidJUnit4::class)
class CryptoOnDeviceTest {
    @Test
    fun conscryptAnswersForEveryPrimitive() {
        val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12))) }
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(ByteArray(8), "HmacSHA512")) }
        val providers = mapOf(
            "AES/GCM" to cipher.provider.name,
            "HmacSHA512" to mac.provider.name,
            "HmacSHA256" to Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(ByteArray(8), "HmacSHA256")) }.provider.name,
            "SHA-512" to MessageDigest.getInstance("SHA-512").provider.name,
            "SHA-256" to MessageDigest.getInstance("SHA-256").provider.name,
        )
        log("API ${Build.VERSION.SDK_INT} ${Build.SUPPORTED_ABIS.first()} providers $providers")
        assertEquals(setOf("AndroidOpenSSL"), providers.values.toSet())
    }

    /** `KeyWrap` and the backup tell a wrong key from a broken provider by this exception. */
    @Test
    fun aBadTagIsAnAeadBadTagException() {
        val key = SecretKeySpec(ByteArray(32) { 1 }, "AES")
        val spec = GCMParameterSpec(128, ByteArray(12))
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, key, spec); doFinal(ByteArray(40)) }
        sealed[3] = (sealed[3].toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) {
            Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, key, spec); doFinal(sealed) }
        }
        assertNull(AesGcm.open(ByteArray(32) { 1 }, ByteArray(12), sealed, ByteArray(0)))
    }

    @Test
    fun sha512ClonesSoPbkdf2TakesTheFastPath() {
        val digest = MessageDigest.getInstance("SHA-512").apply { update(1) }
        assertArrayEquals((digest.clone() as MessageDigest).digest(), digest.digest())
    }

    @Test
    fun pbkdf2AtSixHundredThousandRounds() {
        val password = "correct horse battery staple".toByteArray()
        val salt = ByteArray(16) { it.toByte() }
        var fast = ByteArray(0)
        var platform = ByteArray(0)
        val fastMillis = measureTimeMillis { fast = MacPbkdf2HmacSha512.derive(password, salt, PassphraseKdf.ITERATIONS.toInt(), 32) }
        val platformMillis = measureTimeMillis { platform = JcaPbkdf2HmacSha512.derive(password, salt, PassphraseKdf.ITERATIONS.toInt(), 32) }
        log("PBKDF2-HMAC-SHA512 600000 rounds: ours $fastMillis ms, platform SecretKeyFactory $platformMillis ms")
        assertArrayEquals(platform, fast)
    }

    @Test
    fun aCancelledDerivationStopsSoon() = runBlocking {
        val derivation = async(Dispatchers.Default) {
            PassphraseKdf.deriveSuspending("password".toCharArray(), ByteArray(16), PassphraseKdf.MAXIMUM_ITERATIONS)
        }
        delay(200)
        val latency = measureTimeMillis {
            derivation.cancel()
            try {
                derivation.await()
            } catch (_: CancellationException) {
            }
            derivation.join()
        }
        log("PBKDF2 cancellation latency $latency ms (interval ${Pbkdf2HmacSha512.CANCELLATION_INTERVAL} rounds)")
        assertTrue("took $latency ms", latency < 1_000)
    }

    /** Near the 674,815-byte ceiling of a canonical record. */
    @Test
    fun aLargeBodySealsAndOpens() {
        val body = ByteArray(670_000) { (it % 251).toByte() }
        SnippetCrypto.Keyring.generate().use { ring ->
            val context = SnippetCrypto.RecordContext("scope", UUID.randomUUID())
            var sealed = ""
            var opened = ByteArray(0)
            val sealMillis = measureTimeMillis { sealed = SnippetCrypto.seal(body, context, ring) }
            val openMillis = measureTimeMillis { opened = SnippetCrypto.open(sealed, context, ring) }
            log("670000-byte body: seal $sealMillis ms, open $openMillis ms, envelope ${sealed.length} characters")
            assertArrayEquals(body, opened)
        }
    }

    private fun log(line: String) {
        Log.i("CryptoOnDevice", line)
    }
}
