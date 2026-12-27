package com.khm.snippets.core.cloud

/**
 * The address of one Snippets Cloud: `https://host`, with a port if it is not 443. No path, no
 * user, no trailing `/`. [text] is part of what keys, envelopes and signatures are bound to, so
 * it is kept exactly as it was given and compared exactly.
 *
 * Swift takes any `https` URL here and would also accept one with a path; only ever the pinned
 * origin of the build is used, and that has none.
 */
class CloudOrigin private constructor(val text: String) {
    override fun equals(other: Any?): Boolean = other is CloudOrigin && text == other.text
    override fun hashCode(): Int = text.hashCode()
    override fun toString(): String = "CloudOrigin(redacted)"

    companion object {
        private val FORM = Regex("https://(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|\\[[0-9A-Fa-f:.]{2,45}])(?::([0-9]{1,5}))?")

        /** `null` for anything that is not an origin of this form. */
        fun of(text: String): CloudOrigin? {
            val match = FORM.matchEntire(text) ?: return null
            val port = match.groupValues[1]
            return if (port.isEmpty() || port.toInt() in 1..65_535) CloudOrigin(text) else null
        }
    }
}

/**
 * Whether this build has Snippets Cloud at all. The service is not public yet: only a build that
 * sets the flag **and** pins the service's address has one, and only through this value can a
 * client for it be made. There is no address the user could type.
 */
class CloudFeature private constructor(val origin: CloudOrigin) {
    companion object {
        /** `null` with the defaults of a build: then nothing can select, start or contact the service. */
        fun of(isEnabled: Boolean, pinnedOrigin: String?): CloudFeature? =
            if (isEnabled && pinnedOrigin != null) CloudOrigin.of(pinnedOrigin)?.let(::CloudFeature) else null
    }
}
