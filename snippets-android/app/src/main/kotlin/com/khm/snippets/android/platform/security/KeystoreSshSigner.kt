package com.khm.snippets.android.platform.security

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.khm.snippets.core.git.GitSshSigner
import com.khm.snippets.core.git.OpenSshKeys
import java.security.InvalidKeyException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * This device's SSH key: an ECDSA P-256 key made inside the Android Keystore, which never lets
 * the private half out. In a StrongBox where the device has one that takes the key (API 31+),
 * else in the TEE. It asks for no authentication, because sync signs in the background, and like
 * app storage it can be used from the first unlock after a restart on. It is in no backup: a
 * restored or new device makes a key of its own.
 *
 * Both functions block. A key that is there and cannot be read is an exception, never a reason
 * to make another one: a repository may already trust it.
 */
class KeystoreSshSigner internal constructor(private val alias: String) : GitSshSigner {
    constructor() : this(ALIAS)

    private val lock = Any()

    override fun publicPoint(): ByteArray = synchronized(lock) {
        val store = keyStore()
        if (!store.containsAlias(alias)) generate()
        val certificate = (if (store.containsAlias(alias)) store else keyStore()).getCertificate(alias)
        OpenSshKeys.point(certificate?.publicKey as? ECPublicKey ?: throw InvalidKeyException("the key cannot be read"))
    }

    override fun sign(data: ByteArray): ByteArray {
        val key = keyStore().getKey(alias, null) as? PrivateKey ?: throw InvalidKeyException("the key is not in the Keystore")
        return Signature.getInstance(ALGORITHM).run {
            initSign(key)
            update(data)
            sign()
        }
    }

    internal fun delete() = keyStore().deleteEntry(alias)

    private fun generate() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                return generate(strongBox = true)
            } catch (_: ProviderException) {
                // No StrongBox, or one that refuses this key: the TEE. A real problem fails again below.
            }
        }
        generate(strongBox = false)
    }

    private fun generate(strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
        if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) spec.setIsStrongBoxBacked(true)
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply { initialize(spec.build()) }.generateKeyPair()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private companion object {
        const val ALIAS = "git-ssh-device-key-v1"
        const val PROVIDER = "AndroidKeyStore"
        const val ALGORITHM = "SHA256withECDSA"
    }
}
