package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * The account key (`SnippetsCloudAccountKey.swift`, server ADR 0006): what signs in to a Snippets
 * Cloud account, made by the server and kept by the user.
 *
 * ```
 * body:      26 Crockford Base32 symbols
 * check:     2 symbols, the first ten bits of SHA-256("snippets-account-key-check-v1\n" ‖ body)
 * canonical: body ‖ check, the form that is sent and stored
 * display:   XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX
 * ```
 *
 * A value exists only when its check symbols match, so a mistyped key never leaves the device.
 */
class CloudAccountKey private constructor(val canonical: String) {

    val displayForm: String get() = canonical.chunked(4).joinToString("-")

    override fun equals(other: Any?): Boolean = other is CloudAccountKey && canonical == other.canonical
    override fun hashCode(): Int = canonical.hashCode()
    override fun toString(): String = "CloudAccountKey(redacted)"

    companion object {
        internal const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private const val BODY_LENGTH = 26
        private const val CANONICAL_LENGTH = 28

        /** Longer input is refused before anything looks at it. */
        const val MAXIMUM_INPUT_BYTES = 64
        private const val CHECK_DOMAIN = "snippets-account-key-check-v1\n"

        /**
         * What the user typed or pasted: ASCII white space and `-` do not count, letters may be
         * small, `O` reads as `0` and `I` and `L` as `1`. `null` for anything else.
         */
        fun typed(input: String): CloudAccountKey? {
            if (Utf8.encode(input).size > MAXIMUM_INPUT_BYTES) return null
            val symbols = StringBuilder(CANONICAL_LENGTH)
            for (character in input) {
                if (character in '\u0009'..'\u000D' || character == ' ' || character == '-') continue
                val symbol = when (val upper = if (character in 'a'..'z') character - 32 else character) {
                    'O' -> '0'
                    'I', 'L' -> '1'
                    else -> upper
                }
                if (symbols.length == CANONICAL_LENGTH) return null
                symbols.append(symbol)
            }
            return canonical(symbols.toString())
        }

        /** Exactly the canonical form, as the server has to send it. */
        fun canonical(value: String): CloudAccountKey? {
            if (value.length != CANONICAL_LENGTH || !value.all { it in ALPHABET }) return null
            return if (value.substring(BODY_LENGTH) == check(value.substring(0, BODY_LENGTH))) CloudAccountKey(value) else null
        }

        private fun check(body: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(Utf8.encode(CHECK_DOMAIN + body))
            val value = ((digest[0].toInt() and 0xFF) shl 2) or ((digest[1].toInt() and 0xFF) ushr 6)
            return "${ALPHABET[value ushr 5]}${ALPHABET[value and 31]}"
        }
    }
}

/** Short names for a person to compare two devices by. Shown, never logged. */
object CloudDisplayIds {
    /** `XXXX-XXXX`: the first eight hex digits of the account's id. */
    fun account(accountId: UUID): String = grouped(Uuids.uppercase(accountId).take(8))

    /** Eight hex digits that are the same on every device of a library (`SnippetsCloudLibraryIdentifier`). */
    fun library(serverInstanceId: UUID, spaceId: UUID): String {
        val text = "${Uuids.lowercase(serverInstanceId)}:${Uuids.lowercase(spaceId)}"
        return MessageDigest.getInstance("SHA-256").digest(Utf8.encode(text)).take(4)
            .joinToString("") { String.format(Locale.ROOT, "%02X", it.toInt() and 0xFF) }
    }

    private fun grouped(digits: String) = "${digits.take(4)}-${digits.drop(4)}"
}
