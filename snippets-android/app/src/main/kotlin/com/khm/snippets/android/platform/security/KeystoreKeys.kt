package com.khm.snippets.android.platform.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.KeyProtection
import android.security.keystore.UserNotAuthenticatedException
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.diagnostics.DiagnosticFailure
import com.khm.snippets.core.diagnostics.DiagnosticFailureFamily
import java.security.GeneralSecurityException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** How opening a wrapped vault key is tied to an authentication of the device owner. */
enum class AuthenticationBinding {
    /**
     * API 30+: the Keystore refuses to unwrap unless the owner used a class 3 biometric or the
     * screen lock within the last [KeystoreKeys.AUTHENTICATION_VALIDITY_SECONDS] seconds.
     */
    Keystore,

    /**
     * API 28-29: the prompt in front of the vault session is the only gate, as on Apple. There a
     * prompt with a screen-lock fallback may be answered with a class 2 biometric, which the
     * Keystore does not accept: a bound key would lock those owners out of their vault.
     */
    AppGate,
    ;

    companion object {
        fun forSdk(sdkInt: Int = Build.VERSION.SDK_INT): AuthenticationBinding =
            if (sdkInt >= Build.VERSION_CODES.R) Keystore else AppGate
    }
}

/** What the Keystore says about a key. A failure to answer is an exception, never [Missing]. */
internal enum class KeyStatus {
    /** Present. It may still ask for an authentication when it is used. */
    Usable,
    Missing,

    /** Present, and permanently unusable: the screen lock it was bound to is gone. */
    Invalidated,
}

/**
 * AES-256-GCM keys of the Android Keystore: non-exportable, in StrongBox where the device has one
 * and takes the key, else in the TEE. The Keystore draws every nonce.
 *
 * All functions block (binder, secure hardware). They throw [GeneralSecurityException] or
 * [ProviderException]; [UserNotAuthenticatedException] and [KeyPermanentlyInvalidatedException]
 * are the two a caller treats specially.
 */
internal class KeystoreKeys(private val sdkInt: Int = Build.VERSION.SDK_INT) {

    fun aliases(prefix: String): List<String> = keyStore().aliases().toList().filter { it.startsWith(prefix) }

    fun delete(alias: String) = keyStore().deleteEntry(alias)

    /** One key for both directions, usable without the owner: also in the background, after the first unlock. */
    fun generateUnbound(alias: String) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        // The TEE on purpose: a StrongBox answers in tenths of a second, and sync reads these often.
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply { init(spec) }.generateKey()
    }

    /**
     * One AES key under two aliases: [wrapAlias] only encrypts and never asks for the owner,
     * [unwrapAlias] only decrypts and, for [AuthenticationBinding.Keystore], demands a recent
     * authentication. Storing a vault key (setup, restore, backup import) therefore needs no
     * prompt, as on Apple; reading it does.
     *
     * A single generated key cannot do that: its authorisations cover both directions. So the
     * key is imported twice (`KeyProtection`). Its bytes exist in this process only inside this
     * function, right where the vault key it is about to wrap is in memory anyway.
     */
    fun importWrappingPair(wrapAlias: String, unwrapAlias: String, binding: AuthenticationBinding) {
        val material = Bytes.random(KEY_BITS / 8)
        try {
            val key = SecretKeySpec(material, KeyProperties.KEY_ALGORITHM_AES)
            // The guarded half first: a crash in between leaves no half that looks usable for storing.
            importPreferringStrongBox(unwrapAlias, key) { unwrapProtection(binding, it) }
            importPreferringStrongBox(wrapAlias, key) { strongBox ->
                KeyProtection.Builder(KeyProperties.PURPOSE_ENCRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setIsStrongBoxBacked(strongBox)
                    .build()
            }
        } finally {
            material.fill(0)
        }
    }

    private fun unwrapProtection(binding: AuthenticationBinding, strongBox: Boolean): KeyProtection {
        val builder = KeyProtection.Builder(KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setIsStrongBoxBacked(strongBox)
        if (binding == AuthenticationBinding.Keystore && sdkInt >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationRequired(true).setUserAuthenticationParameters(
                AUTHENTICATION_VALIDITY_SECONDS,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL,
            )
        }
        return builder.build()
    }

    private fun importPreferringStrongBox(alias: String, key: SecretKey, protection: (strongBox: Boolean) -> KeyProtection) {
        val store = keyStore()
        val entry = KeyStore.SecretKeyEntry(key)
        try {
            store.setEntry(alias, entry, protection(true))
        } catch (_: GeneralSecurityException) {
            // No StrongBox, or one that refuses this key: the TEE. A real problem fails again here.
            store.setEntry(alias, entry, protection(false))
        } catch (_: ProviderException) {
            store.setEntry(alias, entry, protection(false))
        }
    }

    /**
     * @param sample The nonce of something sealed under [alias]. Starting to open it is the only
     *   way to learn that the platform invalidated the key; nothing is opened and nothing prompts.
     */
    fun status(alias: String, sample: ByteArray): KeyStatus {
        if (!keyStore().containsAlias(alias)) return KeyStatus.Missing
        return try {
            decryptCipher(alias, sample)
            KeyStatus.Usable
        } catch (_: UserNotAuthenticatedException) {
            KeyStatus.Usable
        } catch (_: KeyPermanentlyInvalidatedException) {
            KeyStatus.Invalidated
        }
    }

    fun contains(alias: String): Boolean = keyStore().containsAlias(alias)

    /** `nonce ‖ ciphertext ‖ tag`. */
    fun seal(alias: String, plaintext: ByteArray, additionalData: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(alias))
        val nonce = cipher.iv
        check(nonce.size == NONCE_BYTES) { "unexpected nonce size" }
        cipher.updateAAD(additionalData)
        return Bytes.concat(nonce, cipher.doFinal(plaintext))
    }

    /** @throws javax.crypto.AEADBadTagException when [sealed] was changed or belongs to another key. */
    fun open(alias: String, sealed: ByteArray, additionalData: ByteArray): ByteArray {
        if (sealed.size < NONCE_BYTES + TAG_BYTES) throw javax.crypto.AEADBadTagException()
        val cipher = decryptCipher(alias, sealed.copyOf(NONCE_BYTES))
        cipher.updateAAD(additionalData)
        return cipher.doFinal(sealed, NONCE_BYTES, sealed.size - NONCE_BYTES)
    }

    /** Whether secure hardware holds the key; for diagnostics and tests. */
    fun isInSecureHardware(alias: String): Boolean {
        val key = key(alias)
        val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java) as KeyInfo
        @Suppress("DEPRECATION")
        return if (sdkInt >= Build.VERSION_CODES.S) {
            info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT || info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX
        } else {
            info.isInsideSecureHardware
        }
    }

    private fun decryptCipher(alias: String, nonce: ByteArray): Cipher =
        Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key(alias), GCMParameterSpec(TAG_BYTES * 8, nonce)) }

    private fun key(alias: String): SecretKey =
        keyStore().getKey(alias, null) as? SecretKey ?: throw InvalidKeyException("the key is not in the Keystore")

    // Loaded for every use: a cached instance does not see what another one changed on some releases.
    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    companion object {
        /** Long enough for prompt, callback and unwrap; short enough that one approval opens one thing. */
        const val AUTHENTICATION_VALIDITY_SECONDS = 10
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
        private const val KEY_BITS = 256
        private const val PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

/** The closed form of a Keystore or file failure for the log: a family and a number, nothing else. */
internal fun diagnosticFailure(failure: Throwable): DiagnosticFailure {
    var current: Throwable? = failure
    var depth = 0
    while (current != null && depth < MAXIMUM_CAUSES) {
        if (current is android.system.ErrnoException) return DiagnosticFailure(DiagnosticFailureFamily.POSIX, current.errno)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && current is android.security.KeyStoreException) {
            return DiagnosticFailure(DiagnosticFailureFamily.KEYSTORE, current.numericErrorCode)
        }
        current = current.cause
        depth += 1
    }
    return DiagnosticFailure(
        when (failure) {
            is java.io.IOException -> DiagnosticFailureFamily.IO
            is java.security.KeyStoreException, is InvalidKeyException, is ProviderException -> DiagnosticFailureFamily.KEYSTORE
            is GeneralSecurityException -> DiagnosticFailureFamily.CRYPTO
            is SecurityException -> DiagnosticFailureFamily.SECURITY
            else -> DiagnosticFailureFamily.OTHER
        },
    )
}

private const val MAXIMUM_CAUSES = 8
