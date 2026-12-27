package com.khm.snippets.core.crypto

import java.security.MessageDigest

/**
 * Ed25519 signing (RFC 8032), because Android offers it only from API 33 on. A port of the
 * public-domain TweetNaCl: small, and without a branch or an index that depends on a secret.
 *
 * Verification is the server's; the tests do it with the JDK's own provider. A signature is
 * deterministic here, while CryptoKit mixes in randomness: the same key and message give
 * other bytes there, and both verify.
 */
internal object Ed25519 {
    const val SEED_BYTES = 32
    const val PUBLIC_KEY_BYTES = 32
    const val SIGNATURE_BYTES = 64

    fun publicKey(seed: ByteArray): ByteArray {
        val expanded = expand(seed)
        try {
            return pack(multiplyBase(expanded))
        } finally {
            expanded.fill(0)
        }
    }

    fun sign(seed: ByteArray, message: ByteArray): ByteArray {
        val expanded = expand(seed)
        val prefix = expanded.copyOfRange(32, 64)
        val nonce = reduce(sha512(prefix, message))
        try {
            val commitment = pack(multiplyBase(nonce))
            val challenge = reduce(sha512(commitment, pack(multiplyBase(expanded)), message))
            val sum = LongArray(64)
            for (i in 0 until 32) sum[i] = unsigned(nonce[i])
            for (i in 0 until 32) for (j in 0 until 32) sum[i + j] += unsigned(challenge[i]) * unsigned(expanded[j])
            return Bytes.concat(commitment, modOrder(sum))
        } finally {
            expanded.fill(0)
            prefix.fill(0)
            nonce.fill(0)
        }
    }

    private fun expand(seed: ByteArray): ByteArray {
        require(seed.size == SEED_BYTES) { "an Ed25519 seed is $SEED_BYTES bytes" }
        val hash = sha512(seed)
        hash[0] = (hash[0].toInt() and 248).toByte()
        hash[31] = (hash[31].toInt() and 127 or 64).toByte()
        return hash
    }

    private fun sha512(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-512").apply { parts.forEach(::update) }.digest()

    private fun unsigned(byte: Byte): Long = byte.toLong() and 0xFF

    // Field elements modulo 2^255 - 19: 16 limbs of 16 bits.

    private fun element(vararg limbs: Long): LongArray = LongArray(16).also { limbs.copyInto(it) }

    private val TWICE_D = element(
        0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0, 0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406,
    )
    private val BASE_X = element(
        0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c, 0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169,
    )
    private val BASE_Y = element(
        0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666,
    )

    private fun carry(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += 1L shl 16
            val c = o[i] shr 16
            if (i < 15) o[i + 1] += c - 1 else o[0] += 38 * (c - 1)
            o[i] -= c shl 16
        }
    }

    private fun swapIf(bit: Long, p: LongArray, q: LongArray) {
        val mask = (bit - 1).inv()
        for (i in 0 until 16) {
            val t = mask and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun packElement(n: LongArray): ByteArray {
        val t = n.copyOf()
        repeat(3) { carry(t) }
        repeat(2) {
            val m = LongArray(16)
            m[0] = t[0] - 0xffed
            for (i in 1 until 15) {
                m[i] = t[i] - 0xffff - ((m[i - 1] shr 16) and 1)
                m[i - 1] = m[i - 1] and 0xffff
            }
            m[15] = t[15] - 0x7fff - ((m[14] shr 16) and 1)
            val borrow = (m[15] shr 16) and 1
            m[14] = m[14] and 0xffff
            swapIf(1 - borrow, t, m)
        }
        return ByteArray(32) { (t[it / 2] shr (8 * (it and 1))).toByte() }
    }

    private fun plus(a: LongArray, b: LongArray) = LongArray(16) { a[it] + b[it] }
    private fun minus(a: LongArray, b: LongArray) = LongArray(16) { a[it] - b[it] }

    private fun times(a: LongArray, b: LongArray): LongArray {
        val t = LongArray(31)
        for (i in 0 until 16) for (j in 0 until 16) t[i + j] += a[i] * b[j]
        for (i in 0 until 15) t[i] += 38 * t[i + 16]
        return t.copyOf(16).also { carry(it); carry(it) }
    }

    /** `a^(p-2)`; the exponent is public. */
    private fun inverse(a: LongArray): LongArray {
        var c = a
        for (bit in 253 downTo 0) {
            c = times(c, c)
            if (bit != 2 && bit != 4) c = times(c, a)
        }
        return c
    }

    // Points in extended coordinates (X, Y, Z, T).

    private fun add(p: Array<LongArray>, q: Array<LongArray>): Array<LongArray> {
        val a = times(minus(p[1], p[0]), minus(q[1], q[0]))
        val b = times(plus(p[0], p[1]), plus(q[0], q[1]))
        val c = times(times(p[3], q[3]), TWICE_D)
        val d = times(p[2], q[2]).let { plus(it, it) }
        val e = minus(b, a)
        val f = minus(d, c)
        val g = plus(d, c)
        val h = plus(b, a)
        return arrayOf(times(e, f), times(h, g), times(g, f), times(e, h))
    }

    /** The base point times the 256-bit little-endian number in the first 32 bytes of [scalar]. */
    private fun multiplyBase(scalar: ByteArray): Array<LongArray> {
        var p = arrayOf(element(), element(1), element(1), element())
        var q = arrayOf(BASE_X.copyOf(), BASE_Y.copyOf(), element(1), times(BASE_X, BASE_Y))
        for (i in 255 downTo 0) {
            val bit = (unsigned(scalar[i / 8]) shr (i and 7)) and 1
            for (k in 0 until 4) swapIf(bit, p[k], q[k])
            q = add(q, p)
            p = add(p, p)
            for (k in 0 until 4) swapIf(bit, p[k], q[k])
        }
        return p
    }

    private fun pack(p: Array<LongArray>): ByteArray {
        val inverseZ = inverse(p[2])
        val parity = packElement(times(p[0], inverseZ))[0].toInt() and 1
        val packed = packElement(times(p[1], inverseZ))
        packed[31] = (packed[31].toInt() xor (parity shl 7)).toByte()
        return packed
    }

    // Numbers modulo the order of the base point.

    private val ORDER = longArrayOf(
        0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10,
    )

    private fun modOrder(x: LongArray): ByteArray {
        for (i in 63 downTo 32) {
            var carry = 0L
            for (j in i - 32 until i - 12) {
                x[j] += carry - 16 * x[i] * ORDER[j - (i - 32)]
                carry = (x[j] + 128) shr 8
                x[j] -= carry shl 8
            }
            x[i - 12] += carry
            x[i] = 0
        }
        var carry = 0L
        val top = x[31] shr 4
        for (j in 0 until 32) {
            x[j] += carry - top * ORDER[j]
            carry = x[j] shr 8
            x[j] = x[j] and 255
        }
        for (j in 0 until 32) x[j] -= carry * ORDER[j]
        val out = ByteArray(32)
        for (i in 0 until 32) {
            x[i + 1] += x[i] shr 8
            out[i] = x[i].toByte()
        }
        return out
    }

    private fun reduce(hash: ByteArray): ByteArray = modOrder(LongArray(64) { unsigned(hash[it]) })
}
