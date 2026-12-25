package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.WireRecord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The request bodies. The library zone can be read, and records can be created and
 * conditionally updated in it; no function here can express anything else for it: no forced
 * write, no physical deletion, no zone operation (`docs/spec/05-icloud.md` §1.1, §4.3).
 */
internal object CloudKitRequests {

    fun changes(syncToken: String?, limit: Int): JsonObject = buildJsonObject {
        putJsonArray("zones") {
            addJsonObject {
                zone(CloudKitSchema.LIBRARY_ZONE)
                if (syncToken != null) put("syncToken", syncToken)
                put("resultsLimit", limit)
            }
        }
    }

    fun lookup(zone: String, names: List<String>): JsonObject = buildJsonObject {
        zone(zone)
        putJsonArray("records") { for (name in names) addJsonObject { put("recordName", name) } }
    }

    /** One `create`, or one `update` conditional on the generation, per record of the library. */
    fun save(records: List<WireRecord>): JsonObject = buildJsonObject {
        zone(CloudKitSchema.LIBRARY_ZONE)
        // The default for a custom zone is one transaction, in which one conflict fails every record.
        put("atomic", false)
        putJsonArray("desiredKeys") { add(CloudKitSchema.REV); add(CloudKitSchema.DELETED) }
        putJsonArray("operations") {
            for (record in records) addJsonObject {
                val tag = CloudKitGeneration.tag(record.recordVersion)
                put("operationType", if (tag == null) "create" else "update")
                putJsonObject("record") {
                    put("recordName", Uuids.lowercase(record.id))
                    put("recordType", CloudKitSchema.RECORD_TYPE)
                    if (tag != null) put("recordChangeTag", tag)
                    putJsonObject("fields") {
                        field(CloudKitSchema.REV, "STRING") { put("value", record.rev) }
                        field(CloudKitSchema.DELETED, "INT64") { put("value", if (record.deleted) 1 else 0) }
                        field(CloudKitSchema.BLOB, "BYTES") { put("value", Base64Std.encode(record.blobBytes)) }
                    }
                }
            }
        }
    }

    /** Removes the link file, if it is still the one with this [tag]. */
    fun removeLink(tag: String): JsonObject = buildJsonObject {
        zone(CloudKitSchema.LINK_ZONE)
        put("atomic", false)
        putJsonArray("operations") {
            addJsonObject {
                put("operationType", "delete")
                putJsonObject("record") {
                    put("recordName", CloudKitSchema.LINK_RECORD)
                    put("recordChangeTag", tag)
                }
            }
        }
    }

    private fun JsonObjectBuilder.zone(name: String) {
        putJsonObject("zoneID") { put("zoneName", name) }
    }

    private fun JsonObjectBuilder.field(name: String, type: String, value: JsonObjectBuilder.() -> Unit) {
        putJsonObject(name) { value(); put("type", type) }
    }
}

/** A record's generation is its `recordChangeTag`, as UTF-8. It means nothing to an Apple device and never leaves the phone. */
internal object CloudKitGeneration {
    fun of(tag: String) = SyncRecordVersion(Utf8.encode(tag))

    /**
     * `null` for a record that was never stored, and for a version that is no change tag. The
     * latter then goes out as a `create` and comes back as a conflict, as in `makeRecord`.
     */
    fun tag(version: SyncRecordVersion?): String? = version?.let { Utf8.decodeStrict(it.data) }?.takeIf { it.isNotEmpty() }
}

/** One record as the service describes it. Fields that are missing or of another type are `null`. */
internal class CloudKitRecord(
    val name: String,
    val type: String?,
    val changeTag: String?,
    val rev: String?,
    val isDeleted: Boolean,
    val blob: ByteArray?,
    /** By the server's clock, in milliseconds since 1970. */
    val modifiedAtMillis: Long?,
) {
    /**
     * `CloudKitRecordMapping.makeWireRecord`: `null` for exactly what makes an Apple device
     * refuse a record of the library.
     */
    fun toWireRecord(): WireRecord? {
        val id = Uuids.parseLowercase(name) ?: return null
        if (type != CloudKitSchema.RECORD_TYPE) return null
        if (blob == null || blob.size > CloudKitLimits.MAXIMUM_BLOB_BYTES) return null
        if (changeTag.isNullOrEmpty()) return null
        return WireRecord(id, rev ?: return null, isDeleted, blob, CloudKitGeneration.of(changeTag))
    }
}

/** One page of the library's feed. */
internal class CloudKitPage(
    val records: List<CloudKitRecord>,
    /** Records that were removed physically, which is not what the field `deleted` says. */
    val removedNames: List<String>,
    val syncToken: String,
    val moreComing: Boolean,
    val ownerRecordName: String?,
)

/** What became of one record of a request: the record, or an error. */
internal class CloudKitRecordResult(val name: String?, val record: CloudKitRecord?, val error: CloudKitError?)

/** Readers of successful answers. Anything without the documented form is [CloudKitFailure.InvalidAnswer], never an empty result. */
internal object CloudKitAnswers {

    fun page(answer: JsonObject): CloudKitPage {
        val zone = (answer["zones"] as? JsonArray)?.singleOrNull() as? JsonObject ?: throw CloudKitFailure.InvalidAnswer()
        // The error for the one zone asked about sits inside an answer with status 200.
        CloudKitErrorWords.inside(zone)?.let { throw CloudKitFailure.Refused(it) }
        val records = ArrayList<CloudKitRecord>()
        val removed = ArrayList<String>()
        for (element in zone["records"] as? JsonArray ?: throw CloudKitFailure.InvalidAnswer()) {
            val json = element as? JsonObject ?: throw CloudKitFailure.InvalidAnswer()
            val name = json.text("recordName") ?: throw CloudKitFailure.InvalidAnswer()
            if ((json["deleted"] as? JsonPrimitive)?.booleanOrNull == true) removed.add(name) else records.add(record(name, json))
        }
        return CloudKitPage(
            records, removed,
            syncToken = zone.text("syncToken")?.takeIf { it.isNotEmpty() } ?: throw CloudKitFailure.InvalidAnswer(),
            moreComing = (zone["moreComing"] as? JsonPrimitive)?.booleanOrNull ?: false,
            ownerRecordName = (zone["zoneID"] as? JsonObject)?.text("ownerRecordName"),
        )
    }

    fun recordResults(answer: JsonObject): List<CloudKitRecordResult> =
        (answer["records"] as? JsonArray ?: throw CloudKitFailure.InvalidAnswer()).map { element ->
            val json = element as? JsonObject ?: throw CloudKitFailure.InvalidAnswer()
            val name = json.text("recordName")
            val error = CloudKitErrorWords.inside(json)
            CloudKitRecordResult(name, if (error == null && name != null) record(name, json) else null, error)
        }

    fun zoneNames(answer: JsonObject): List<String> =
        (answer["zones"] as? JsonArray ?: throw CloudKitFailure.InvalidAnswer())
            .mapNotNull { ((it as? JsonObject)?.get("zoneID") as? JsonObject)?.text("zoneName") }

    private fun record(name: String, json: JsonObject): CloudKitRecord {
        val fields = json["fields"] as? JsonObject
        fun value(key: String): JsonPrimitive? = (fields?.get(key) as? JsonObject)?.get("value") as? JsonPrimitive
        val deleted = value(CloudKitSchema.DELETED)
        return CloudKitRecord(
            name = name,
            type = json.text("recordType"),
            changeTag = json.text("recordChangeTag"),
            rev = value(CloudKitSchema.REV)?.takeIf { it.isString }?.content,
            // Absent reads as "not deleted", as in Swift: a missing flag must not become a deletion.
            isDeleted = (deleted?.longOrNull ?: 0L) != 0L || deleted?.booleanOrNull == true,
            blob = value(CloudKitSchema.BLOB)?.takeIf { it.isString }?.let { Base64Std.decodeCanonical(it.content) },
            modifiedAtMillis = ((json["modified"] as? JsonObject)?.get("timestamp") as? JsonPrimitive)?.doubleOrNull?.toLong(),
        )
    }

    private fun JsonObject.text(key: String): String? = (get(key) as JsonElement?).let { it as? JsonPrimitive }?.contentOrNull
}
