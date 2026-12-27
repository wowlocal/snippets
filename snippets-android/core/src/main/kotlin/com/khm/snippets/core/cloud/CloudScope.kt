package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.wire.SyncEnvelope
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.util.UUID

/** One library on one installation of the service. What a key is stored for and a transport is made for. */
data class CloudLibraryAddress(val origin: CloudOrigin, val serverInstanceId: UUID, val spaceId: UUID) {
    /**
     * The folder of the engine's base and journal: another library, or another installation of the
     * server, starts with none. Another account at the same library does not: the engine sees that
     * for itself, and asks.
     */
    val syncStateFolderKey: String
        get() = SyncEnvelope.sha256Hex(
            Utf8.encode(
                listOf(
                    "snippets.sync.provider.v1", "http", FoundationText.swiftLowercased(origin.text), serverInstanceId.toString(),
                    spaceId.toString(), PROTOCOL_MAJOR.toString(),
                ).joinToString("\u0000"),
            ),
        ).take(32)

    override fun toString(): String = "CloudLibraryAddress(redacted)"

    companion object {
        /** The version of the protocol this app speaks. */
        const val PROTOCOL_MAJOR = 2
    }
}

/**
 * What the server says a request was answered for (`Scope` in `api/snippets-sync-v2.yaml`).
 * Only [feedEpoch] may change without the user being asked.
 */
internal data class CloudScope(
    val serverInstanceId: UUID,
    val spaceId: UUID,
    /** Opaque: this account's membership of the library. */
    val scopeBinding: String,
    val datasetGeneration: UUID,
    val feedEpoch: UUID,
) {
    override fun toString(): String = "CloudScope(redacted)"

    fun isOf(address: CloudLibraryAddress): Boolean =
        serverInstanceId == address.serverInstanceId && spaceId == address.spaceId

    fun toJson(): JsonValue = JsonValue.obj(
        "serverInstanceId" to serverInstanceId.json,
        "spaceId" to spaceId.json,
        "scopeBinding" to scopeBinding.json,
        "datasetGeneration" to datasetGeneration.json,
        "feedEpoch" to feedEpoch.json,
    )

    /** The membership on [origin]: another account, library or installation has another one. */
    fun accountIdentity(origin: CloudOrigin): SyncAccountIdentity =
        SyncAccountIdentity(digest(listOf("snippets-cloud-membership-v2") + membership(origin)))

    /** The data behind that membership: another one after the server's data was replaced. */
    fun datasetIdentity(origin: CloudOrigin): SyncDatasetIdentity =
        SyncDatasetIdentity(digest(listOf("snippets-cloud-dataset-v2") + membership(origin) + datasetGeneration.toString()))

    private fun membership(origin: CloudOrigin) = listOf(
        origin.text, CloudLibraryAddress.PROTOCOL_MAJOR.toString(), serverInstanceId.toString(), spaceId.toString(), scopeBinding,
    )

    companion object {
        val BINDING_BYTES = 32..256
        private val NO_UUID = UUID(0, 0)

        /** Refuses what the contract does not allow, so that no identity is ever made of it. */
        fun read(fields: CloudFields, refuse: () -> Nothing): CloudScope {
            val scope = CloudScope(
                fields.uuid("serverInstanceId"), fields.uuid("spaceId"), fields.text("scopeBinding"),
                fields.uuid("datasetGeneration"), fields.uuid("feedEpoch"),
            )
            if (Utf8.encode(scope.scopeBinding).size !in BINDING_BYTES) refuse()
            if (NO_UUID in listOf(scope.serverInstanceId, scope.datasetGeneration, scope.feedEpoch)) refuse()
            return scope
        }

        /** Every field with its length before it, so that no two lists of fields give the same bytes. */
        private fun digest(fields: List<String>): ByteArray {
            val material = ByteArrayOutputStream()
            val out = DataOutputStream(material)
            for (field in fields) {
                val bytes = Utf8.encode(field)
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            return MessageDigest.getInstance("SHA-256").digest(material.toByteArray())
        }
    }
}
