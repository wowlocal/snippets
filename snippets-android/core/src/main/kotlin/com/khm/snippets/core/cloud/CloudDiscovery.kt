package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Utf8
import java.util.UUID

/**
 * What the server says about itself (`GET /.well-known/snippets-sync`), after it was found to be a
 * server this app may send a credential to: it speaks this protocol, offers everything a sign-in
 * and a library's key need, and names only addresses of its own origin.
 *
 * The addresses are fixed by that, so nothing here has to be kept.
 */
internal class CloudDiscovery private constructor(val serverInstanceId: UUID, val supportsDeviceSignIn: Boolean) {
    companion object {
        const val PATH = ".well-known/snippets-sync"
        const val MAXIMUM_BYTES = 256 * 1_024
        const val DEVICE_SIGN_IN = "native-device-sign-in-v1"

        private val REQUIRED = setOf(
            "native-account-key-v1", LibraryActionAuthority.CAPABILITY, "pairing-v2", "offline-recovery-v1", "resource-session-revocation",
        )
        private val LIMITS = mapOf(
            "maxBlobBytes" to 900_000L, "maxRevisionBytes" to 256L, "maxBatchRecords" to 50L, "maxPageRecords" to 50L,
            "maxRequestBytes" to 16_777_216L, "maxResponseBytes" to 67_108_864L, "maxKeyEnvelopeBytes" to 4_096L, "maxPairingSeconds" to 600L,
        )
        private val ENDPOINTS = mapOf(
            "createAccountEndpoint" to "accounts", "signInEndpoint" to "sign-in", "refreshEndpoint" to "refresh", "revokeEndpoint" to "revoke",
        )

        /** @throws CloudFailure when there was no answer at all; a server that will not do is a [CloudAccountFailure]. */
        suspend fun ask(http: CloudHttp): CloudDiscovery {
            val answer = http.send("GET", PATH, maximumBytes = MAXIMUM_BYTES)
            if (!answer.isSuccess) throw answer.failure()
            return read(answer.body, http.origin)
        }

        fun read(document: ByteArray, origin: CloudOrigin): CloudDiscovery {
            val insecure = { fail(CloudProblem.SERVER_INSECURE) }
            val fields = CloudJson.open(document, insecure)
            val instance = fields.uuid("serverInstanceId")
            val capabilities = fields.texts("capabilities")
            val auth = fields.fields("nativeAuth")
            val limits = fields.fields("limits")
            val isAcceptable = fields.long("protocolMajor") == CloudLibraryAddress.PROTOCOL_MAJOR.toLong() &&
                instance != UUID(0, 0) && fields.text("recordProfile") == "snippets-wire-v1" &&
                fields.text("apiBase") == "${origin.text}/v2" && LIMITS.all { (name, value) -> limits.long(name) == value } &&
                capabilities.size in 1..16 && capabilities.toSet().size == capabilities.size &&
                capabilities.all { Utf8.encode(it).size in 1..64 } && capabilities.containsAll(REQUIRED) &&
                auth.text("flow") == "account_key" &&
                ENDPOINTS.all { (name, path) -> auth.text(name) == "${origin.text}/v2/auth/$path" }
            return if (isAcceptable) CloudDiscovery(instance, DEVICE_SIGN_IN in capabilities) else insecure()
        }
    }
}
