package com.khm.snippets.android.feature.icloud

import com.khm.snippets.core.crypto.RecoveryKey

/**
 * `snippets://icloud-link?code=XXXX-…`, what the QR code on an Apple device says. The one reader of it,
 * for the scanner and for links that other apps open.
 */
object ICloudLinkAddress {
    const val HOST = "icloud-link"

    /** Nothing before, between or after, and nothing encoded. Some browsers put a slash before the question mark. */
    private val form = Regex("snippets://$HOST/?\\?code=([0-9A-Z-]{${RecoveryKey.CHARACTER_COUNT},64})", RegexOption.IGNORE_CASE)

    /** The 27 symbols of the code, or null when [text] is anything else or the code has a typo. */
    fun codeIn(text: String): String? {
        val typed = form.matchEntire(text)?.groupValues?.get(1) ?: return null
        return try {
            val secret = RecoveryKey.decode(typed)
            RecoveryKey.encode(secret).also { secret.fill(0) }
        } catch (_: RecoveryKey.Failure) {
            null
        }
    }
}
