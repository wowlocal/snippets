package com.khm.snippets.core.icloud

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Everything assumed about Apple's web auth token (`docs/spec/05-icloud.md` §3.4 and §3.5).
 * **Experiments E1, E2, E3 and E7 may correct this file, and nothing else depends on the answers.**
 *
 * Two reports contradict each other: one says that a token is dead as soon as the next one
 * was issued, the other that older ones keep working for a while. [CloudKitWebClient] is
 * built for the strict reading (one request in flight, the next token durable before the
 * answer is used, never an older token again) and gains nothing from the lenient one.
 */
internal object CloudKitTokenRules {

    /** Where an answer carries the next token, in the order they are looked at. An error answer renews it too. */
    private val NEXT_TOKEN_HEADERS = listOf("x-apple-cloudkit-web-auth-token", "x-apple-cloudkit-session")

    private const val CALLBACK_SCHEME = "cloudkit-icloud.com.khm.snippets"
    private const val CALLBACK_PARAMETER = "ckWebAuthToken="
    private const val MAXIMUM_LENGTH = 4_096

    /** How long to wait before the one retry when a token that was just issued is refused (§3.6). */
    const val FRESH_TOKEN_RETRY_MILLIS = 2_000L

    /** The token that replaces the one sent, or `null` when the answer brought none. [headers] has lower-case names. */
    fun nextToken(headers: Map<String, String>): String? =
        NEXT_TOKEN_HEADERS.firstNotNullOfOrNull { headers[it]?.takeIf(::isToken) }

    fun isToken(text: String): Boolean = text.length in 1..MAXIMUM_LENGTH && text.all { it.code in 0x21..0x7E }

    /** `+`, `/` and `=` become `%2B`, `%2F` and `%3D`. An unencoded `+` is refused without a reason. */
    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /** The callback host: each build type has its own, because both would otherwise claim one address. */
    private fun callbackHost(environment: CloudKitEnvironment): String = when (environment) {
        CloudKitEnvironment.PRODUCTION -> "signed-in"
        CloudKitEnvironment.DEVELOPMENT -> "signed-in-dev"
    }

    /**
     * The token in the address Apple's page returned to, or `null`. A literal `+` is the
     * token's own (it is base64, which has no spaces), and Apple has been seen to use the
     * fragment instead of the query. Two different tokens are refused.
     */
    fun callbackToken(address: String, environment: CloudKitEnvironment): String? {
        val parts = address.removePrefix("$CALLBACK_SCHEME://").takeIf { it != address }?.split('?', '#') ?: return null
        if (parts.first().removeSuffix("/") != callbackHost(environment)) return null
        return parts.drop(1).flatMap { it.split('&') }
            .filter { it.startsWith(CALLBACK_PARAMETER) }
            .map { value ->
                try {
                    URLDecoder.decode(value.removePrefix(CALLBACK_PARAMETER).replace("+", "%2B"), "UTF-8")
                } catch (_: IllegalArgumentException) {
                    return null
                }
            }
            .distinct().singleOrNull()?.takeIf(::isToken)
    }
}
