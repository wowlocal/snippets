package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import java.security.MessageDigest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Who is signed in (`docs/spec/05-icloud.md` §5.1). **Experiment E5 may correct this file.**
 *
 * Assumed: the web service names a user as `CKContainer.userRecordID()` does on an Apple
 * device, so both derive the same [SyncAccountIdentity]. If E5 finds otherwise, the check in
 * [ICloudLinkFile.open] has to go; the comparison with this phone's earlier sign-in stays.
 *
 * The name itself is never kept, logged or shown.
 */
internal object CloudKitAccount {

    private const val DOMAIN = "snippets-cloudkit-account-v1"

    /** `CKCurrentUserDefaultName`: the caller, without saying who that is. */
    private const val UNNAMED_OWNER = "__defaultOwner__"

    /** `CloudKitAccountIdentity.derive` for the private database: the same bytes as on an Apple device. */
    fun identity(environment: CloudKitEnvironment, userRecordName: String): SyncAccountIdentity {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in listOf(DOMAIN, CloudKitSchema.CONTAINER, "private", environment.rawValue, userRecordName)) {
            val bytes = Utf8.encode(field)
            digest.update(Bytes.u64be(bytes.size.toLong()))
            digest.update(bytes)
        }
        return SyncAccountIdentity(digest.digest())
    }

    /** The caller in an answer of `users/caller`: at the top level, or in `users[0]`. */
    fun callerName(answer: JsonObject): String? =
        nameIn(answer) ?: ((answer["users"] as? JsonArray)?.firstOrNull() as? JsonObject)?.let(::nameIn)

    private fun nameIn(json: JsonObject): String? =
        (json["userRecordName"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    /** Whether a zone that names [ownerRecordName] may belong to [identity]. A zone that does not say passes. */
    fun mayOwn(identity: SyncAccountIdentity, environment: CloudKitEnvironment, ownerRecordName: String?): Boolean =
        ownerRecordName.isNullOrEmpty() || ownerRecordName == UNNAMED_OWNER ||
            identity(environment, ownerRecordName) == identity
}
