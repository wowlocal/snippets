package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Utf8
import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.util.Base64

/**
 * This device's SSH key: one ECDSA P-256 key per device, created on first use and never
 * copied to another device, so each device is added to the repository, and revoked there,
 * on its own (`GitSSHDeviceIdentity`).
 *
 * The app implements this on the Android Keystore, where the private key cannot be
 * exported; nothing here ever asks for it. Both functions may block and are called off the
 * main thread. An existing key that cannot be read is an error, never silently replaced:
 * the repository may already trust it.
 */
interface GitSshSigner {
    /** The public point in uncompressed X9.63 form, `04 ‖ X ‖ Y` (65 bytes); see [OpenSshKeys.point]. */
    fun publicPoint(): ByteArray

    /** `SHA256withECDSA` over `data`, DER encoded as JCA returns it. */
    fun sign(data: ByteArray): ByteArray
}

/** The OpenSSH encodings of public keys, fingerprints and ECDSA signatures (RFC 4253, RFC 5656). */
object OpenSshKeys {
    const val ECDSA_P256 = "ecdsa-sha2-nistp256"
    private const val CURVE = "nistp256"
    private const val COORDINATE_BYTES = 32
    private const val POINT_BYTES = 1 + 2 * COORDINATE_BYTES

    /** The uncompressed point of a P-256 key, each coordinate padded to 32 bytes. */
    fun point(key: ECPublicKey): ByteArray =
        Bytes.concat(byteArrayOf(4), coordinate(key.w.affineX), coordinate(key.w.affineY))

    private fun coordinate(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        // `toByteArray` adds a sign byte to a large value and drops the zeros of a small one.
        val start = maxOf(0, bytes.size - COORDINATE_BYTES)
        require((0 until start).all { bytes[it] == 0.toByte() }) { "not a P-256 key" }
        val out = ByteArray(COORDINATE_BYTES)
        bytes.copyInto(out, COORDINATE_BYTES - (bytes.size - start), start)
        return out
    }

    /** The wire form of the public key, which signatures, `authorized_keys` and fingerprints use. */
    fun publicKeyBlob(point: ByteArray): ByteArray {
        require(point.size == POINT_BYTES && point[0] == 4.toByte()) { "not an uncompressed P-256 point" }
        return Bytes.concat(string(Utf8.encode(ECDSA_P256)), string(Utf8.encode(CURVE)), string(point))
    }

    /** `ecdsa-sha2-nistp256 AAAA… comment`: one line for a repository's deploy keys or an account's SSH keys. */
    fun publicKeyLine(point: ByteArray, comment: String): String =
        "${keyText(publicKeyBlob(point))} $comment"

    /** `<type> <base64>` of a key blob, as `known_hosts` writes it. */
    fun keyText(blob: ByteArray): String = "${keyType(blob)} ${Base64.getEncoder().encodeToString(blob)}"

    /** The type a key blob names (`ssh-ed25519`, `ssh-rsa`, …); `unknown` when it is not a key blob. */
    fun keyType(blob: ByteArray): String {
        if (blob.size < 4) return "unknown"
        val length = (blob[0].toInt() and 0xff shl 24) or (blob[1].toInt() and 0xff shl 16) or
            (blob[2].toInt() and 0xff shl 8) or (blob[3].toInt() and 0xff)
        if (length !in 1..64 || blob.size < 4 + length) return "unknown"
        val name = String(blob, 4, length, Charsets.US_ASCII)
        // It ends up in preferences and next to a fingerprint: printable, and one word.
        return if (name.all { it in '!'..'~' }) name else "unknown"
    }

    /** `SHA256:…`, as `ssh-keygen -lf` and the hosts' documentation print it. */
    fun fingerprint(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

    /** The fingerprint of `<type> <base64> [comment]`; null when that is not what the text is. */
    fun fingerprint(openSshKey: String): String? {
        val fields = openSshKey.split(' ').filter { it.isNotEmpty() }
        if (fields.size < 2) return null
        return try {
            fingerprint(Base64.getDecoder().decode(fields[1]))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * The SSH signature blob for a DER `ECDSA-Sig-Value`: the algorithm name, then `r` and
     * `s` as two minimal `mpint`s. A DER integer is a minimal two's complement number and
     * so is an `mpint`, but the lengths are encoded differently, and a signer that pads its
     * integers must not produce a signature a server refuses once in a while.
     */
    fun signatureBlob(der: ByteArray): ByteArray {
        val reader = DerReader(der)
        val sequence = reader.element(0x30)
        require(reader.isAtEnd) { "trailing bytes after the signature" }
        val numbers = DerReader(sequence)
        val r = numbers.element(0x02)
        val s = numbers.element(0x02)
        require(numbers.isAtEnd) { "trailing bytes in the signature" }
        return Bytes.concat(string(Utf8.encode(ECDSA_P256)), string(Bytes.concat(string(mpint(r)), string(mpint(s)))))
    }

    private fun mpint(integer: ByteArray): ByteArray {
        require(integer.isNotEmpty()) { "an empty integer" }
        val value = BigInteger(integer)
        require(value.signum() > 0) { "a signature value must be positive" }
        return value.toByteArray()
    }

    private fun string(bytes: ByteArray): ByteArray = Bytes.concat(Bytes.u32be(bytes.size), bytes)

    private class DerReader(private val bytes: ByteArray) {
        private var offset = 0
        val isAtEnd: Boolean get() = offset == bytes.size

        fun element(tag: Int): ByteArray {
            require(next() == tag) { "not a DER signature" }
            var length = next()
            if (length >= 0x80) {
                // P-256 needs the short form; P-521 sizes would need one length byte.
                require(length == 0x81) { "not a DER signature" }
                length = next()
            }
            require(length <= bytes.size - offset) { "a truncated DER signature" }
            offset += length
            return bytes.copyOfRange(offset - length, offset)
        }

        private fun next(): Int {
            require(offset < bytes.size) { "a truncated DER signature" }
            return bytes[offset++].toInt() and 0xff
        }
    }
}
