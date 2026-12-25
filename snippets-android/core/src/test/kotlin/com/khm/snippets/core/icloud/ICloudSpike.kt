package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.wire.PortableKeyBundle
import com.khm.snippets.core.wire.WireRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

// A test-only spike that settles format questions of `docs/spec/05-icloud.md`. It is not
// the transport: no network, no retries, no state. The real code goes to `core.icloud` in
// the main source set and may replace this file.

/** CloudKit Web Services: addresses, request bodies, response bodies, error classes. */
internal object CloudKitWebSpike {
    const val CONTAINER = "iCloud.com.khm.snippets"
    const val ZONE = "SnippetLibrary"
    const val RECORD_TYPE = "SnippetRecord"
    const val CALLBACK_SCHEME = "cloudkit-icloud.com.khm.snippets"

    fun url(environment: String, database: String, path: String, apiToken: String, webToken: String?): String =
        "https://api.apple-cloudkit.com/database/1/$CONTAINER/$environment/$database/$path" +
            "?ckAPIToken=${encode(apiToken)}" + (webToken?.let { "&ckWebAuthToken=${encode(it)}" } ?: "")

    /** `+`, `/` and `=` become `%2B`, `%2F` and `%3D`, as Apple's reference asks. */
    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    /**
     * The token in the address Apple's page returned to, or `null`. A literal `+` is the
     * token's own (it is base64, which has no spaces), and Apple has been seen to use the
     * fragment instead of the query. More than one different token is refused.
     */
    fun callbackToken(address: String): String? {
        if (!address.startsWith("$CALLBACK_SCHEME://")) return null
        val tokens = address.substringAfter("://").split('?', '#').drop(1).flatMap { it.split('&') }
            .filter { it.startsWith("ckWebAuthToken=") }
            .map { URLDecoder.decode(it.substringAfter('=').replace("+", "%2B"), "UTF-8") }
            .toSet()
        return tokens.singleOrNull()?.takeIf { token ->
            token.length in 1..4_096 && token.all { it.code in 0x21..0x7E }
        }
    }

    /** `CloudKitAccountIdentity.derive` for the private database. */
    fun accountIdentity(environment: String, userRecordName: String): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in listOf("snippets-cloudkit-account-v1", CONTAINER, "private", environment, userRecordName)) {
            val bytes = Utf8.encode(field)
            digest.update(ByteBuffer.allocate(8).putLong(bytes.size.toLong()).array())
            digest.update(bytes)
        }
        return digest.digest()
    }

    fun changesBody(syncToken: String?, limit: Int = 200): JsonObject = buildJsonObject {
        putJsonArray("zones") {
            addJsonObject {
                putJsonObject("zoneID") { put("zoneName", ZONE) }
                if (syncToken != null) put("syncToken", syncToken)
                put("resultsLimit", limit)
            }
        }
    }

    /** One `create` or conditional `update` per record. Never `forceUpdate`, never `delete`. */
    fun modifyBody(records: List<WireRecord>): JsonObject = buildJsonObject {
        putJsonObject("zoneID") { put("zoneName", ZONE) }
        put("atomic", false)
        putJsonArray("desiredKeys") { add("rev"); add("deleted") }
        putJsonArray("operations") {
            for (record in records) addJsonObject {
                val tag = record.recordVersion?.let { Utf8.decodeStrict(it.data) }
                put("operationType", if (tag == null) "create" else "update")
                putJsonObject("record") {
                    put("recordName", record.id.toString())
                    put("recordType", RECORD_TYPE)
                    if (tag != null) put("recordChangeTag", tag)
                    putJsonObject("fields") {
                        putJsonObject("rev") { put("value", record.rev); put("type", "STRING") }
                        putJsonObject("deleted") { put("value", if (record.deleted) 1 else 0); put("type", "INT64") }
                        putJsonObject("blob") { put("value", Base64Std.encode(record.blob)); put("type", "BYTES") }
                    }
                }
            }
        }
    }

    class Page(val records: List<Pair<String, WireRecord>>, val removed: List<String>, val syncToken: String, val moreComing: Boolean)

    sealed class Failure(message: String) : Exception(message) {
        class SignInRequired(val redirectUrl: String?) : Failure("sign in")
        class ApiTokenRefused : Failure("api token refused")
        class PrivateDatabaseBlocked : Failure("private database blocked")
        class ZoneMissing : Failure("zone missing")
        class Busy(val retryAfter: Double?) : Failure("busy")
        class Quota : Failure("quota")
        class Unmappable : Failure("unmappable record")
        class Other(val code: String?, val status: Int) : Failure("other")
    }

    /** What a refused call means. The human-readable `reason` decides only where Apple gives no code for it. */
    fun classify(status: Int, body: String): Failure {
        val json = try { Json.parseToJsonElement(body) as? JsonObject } catch (_: Exception) { null }
        return classify(status, json)
    }

    fun classify(status: Int, json: JsonObject?): Failure {
        val code = json.text("serverErrorCode")
        val reason = json.text("reason").orEmpty()
        return when {
            code == "AUTHENTICATION_REQUIRED" || (code == null && status == 421) ->
                Failure.SignInRequired(json.text("redirectURL")?.takeIf { it.startsWith("https://") })
            code == "AUTHENTICATION_FAILED" ->
                if ("API Token" in reason || reason == "no auth method found") Failure.ApiTokenRefused() else Failure.SignInRequired(null)
            code == "ACCESS_DENIED" -> Failure.PrivateDatabaseBlocked()
            code == "ZONE_NOT_FOUND" -> Failure.ZoneMissing()
            code in setOf("THROTTLED", "TRY_AGAIN_LATER", "ZONE_BUSY") || status == 429 || status == 503 ->
                Failure.Busy((json?.get("retryAfter") as? JsonPrimitive)?.doubleOrNull)
            code == "QUOTA_EXCEEDED" -> Failure.Quota()
            else -> Failure.Other(code, status)
        }
    }

    fun parseChanges(body: String): Page {
        val zone = Json.parseToJsonElement(body).jsonObject.getValue("zones").jsonArray.single().jsonObject
        if ("serverErrorCode" in zone) throw classify(200, zone)
        val records = ArrayList<Pair<String, WireRecord>>()
        val removed = ArrayList<String>()
        for (element in zone.getValue("records").jsonArray) {
            val record = element.jsonObject
            val name = record.text("recordName") ?: throw Failure.Unmappable()
            if ((record["deleted"] as? JsonPrimitive)?.booleanOrNull == true) removed += name else records += name to wire(name, record)
        }
        return Page(
            records, removed,
            syncToken = zone.text("syncToken") ?: throw Failure.Other(null, 200),
            moreComing = (zone["moreComing"] as? JsonPrimitive)?.booleanOrNull ?: false,
        )
    }

    /** `CloudKitRecordMapping.makeWireRecord`: the same refusals. */
    private fun wire(name: String, record: JsonObject): WireRecord {
        val id = try { UUID.fromString(name) } catch (_: IllegalArgumentException) { throw Failure.Unmappable() }
        if (id.toString() != name || record.text("recordType") != RECORD_TYPE) throw Failure.Unmappable()
        val fields = record.getValue("fields").jsonObject
        fun value(key: String) = (fields[key] as? JsonObject)?.get("value") as? JsonPrimitive
        val blob = value("blob")?.contentOrNull?.let { Base64Std.decodeCanonical(it) } ?: throw Failure.Unmappable()
        return WireRecord(
            id = id,
            rev = value("rev")?.contentOrNull ?: throw Failure.Unmappable(),
            // Absent reads as "not deleted", as in Swift.
            deleted = (value("deleted")?.longOrNull ?: 0L) != 0L,
            blob = blob,
            recordVersion = com.khm.snippets.core.sync.transport.SyncRecordVersion(
                Utf8.encode(record.text("recordChangeTag")?.takeIf { it.isNotEmpty() } ?: throw Failure.Unmappable()),
            ),
        )
    }

    private fun JsonObject?.text(key: String): String? = (this?.get(key) as? JsonPrimitive)?.contentOrNull
}

/** Reader of the link file an Apple device leaves for one phone (`docs/spec/05-icloud.md` §7). */
internal object ICloudLinkSpike {
    const val ALGORITHM = "snippets-icloud-link-hkdf-sha256-aes256gcm-v1"
    const val MAXIMUM_FILE_BYTES = 8_192

    sealed class Failure(message: String) : Exception(message) {
        /** Not a well-formed code: a typo. */
        class InvalidCode : Failure("invalid code")

        /** A well-formed code that does not open this file. */
        class IncorrectCode : Failure("incorrect code")
        class InvalidFile : Failure("invalid file")
        class UnsupportedVersion : Failure("unsupported version")

        /** The Apple device is signed in to another iCloud account than this phone. */
        class OtherAccount : Failure("other account")
    }

    class Vault(val kid: String, val vaultSalt: ByteArray, val libraryKey: ByteArray, val wrapRecovery: String?)
    class Contents(val material: ByteArray, val vault: Vault?)

    fun open(file: ByteArray, code: String, signedInIdentity: ByteArray): Contents {
        val secret = try { RecoveryKey.decode(code) } catch (_: RecoveryKey.Failure) { throw Failure.InvalidCode() }
        if (file.size > MAXIMUM_FILE_BYTES) throw Failure.InvalidFile()
        val outer = objectOf(file)
        // The version before the shape, so a newer format reads as "update Snippets".
        if ((outer.int("schemaVersion") ?: throw Failure.InvalidFile()) > 1) throw Failure.UnsupportedVersion()
        if (outer.keys != setOf("algorithm", "ciphertext", "linkID", "schemaVersion")) throw Failure.InvalidFile()
        if (outer.string("algorithm") != ALGORITHM) throw Failure.InvalidFile()
        val linkId = outer.string("linkID")
        if (runCatching { UUID.fromString(linkId).toString() }.getOrNull() != linkId) throw Failure.InvalidFile()
        val combined = Base64Std.decodeCanonical(outer.string("ciphertext")) ?: throw Failure.InvalidFile()

        val aad = Utf8.encode("snippets-icloud-link-v1\u0000$linkId")
        val key = Hkdf.deriveKey(secret, salt = Utf8.encode("snippets-icloud-link-salt-v1"), info = aad)
        val plaintext = AesGcm.openCombined(key, combined, aad) ?: throw Failure.IncorrectCode()

        val payload = objectOf(plaintext)
        if (payload.keys != setOf("accountIdentity", "library", "schemaVersion", "vault")) throw Failure.InvalidFile()
        val identity = Base64Std.decodeCanonical(payload.string("accountIdentity")) ?: throw Failure.InvalidFile()
        // Before any key leaves this function.
        if (!MessageDigest.isEqual(identity, signedInIdentity)) throw Failure.OtherAccount()
        val material = PortableKeyBundle.fromJson(Utf8.encode(payload.getValue("library").toString())).use { it.material() }
        val vault = payload.getValue("vault").takeIf { it !is JsonNull }?.jsonObject?.let { fields ->
            if (fields.keys != setOf("kdf", "keyWrap", "kid", "vaultSalt", "wrapRecovery")) throw Failure.InvalidFile()
            val salt = com.khm.snippets.core.crypto.Base64Url.decode(fields.string("vaultSalt")) ?: throw Failure.InvalidFile()
            Vault(
                kid = fields.string("kid"),
                vaultSalt = salt,
                libraryKey = KeyWrap.unwrap(fields.string("keyWrap"), secret, KeyWrap.Purpose.RECOVERY, fields.string("kid"), salt),
                wrapRecovery = (fields.getValue("wrapRecovery") as JsonPrimitive).contentOrNull,
            )
        }
        return Contents(material, vault)
    }

    private fun objectOf(bytes: ByteArray): JsonObject = try {
        Json.parseToJsonElement(Utf8.decodeStrict(bytes) ?: throw Failure.InvalidFile()).jsonObject
    } catch (failure: Failure) {
        throw failure
    } catch (_: Exception) {
        throw Failure.InvalidFile()
    }

    private fun JsonObject.string(key: String): String =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw Failure.InvalidFile()

    private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull
}
