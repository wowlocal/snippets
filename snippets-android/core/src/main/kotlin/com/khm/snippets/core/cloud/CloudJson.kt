package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Uuids
import java.util.UUID

/**
 * The members of a JSON object, for the three kinds of JSON of this provider: payloads of other
 * devices, answers of the server and this device's own records. Every reader says what it throws
 * when something is not as it has to be ([refuse]); nothing of the content is ever part of that.
 */
internal class CloudFields(private val members: Map<String, JsonValue>, private val refuse: () -> Nothing) {

    fun text(key: String): String = value(key).textOrNull ?: refuse()
    fun long(key: String): Long = value(key).longOrNull ?: refuse()
    fun bool(key: String): Boolean = value(key).boolOrNull ?: refuse()

    fun int(key: String): Int = long(key).let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else refuse() }

    /** In either case, as `UUID(uuidString:)` reads it. */
    fun uuid(key: String): UUID = Uuids.parse(text(key)) ?: refuse()

    /** Standard Base64: API bodies and this device's records. */
    fun bytes(key: String): ByteArray = Base64Std.decodeCanonical(text(key)) ?: refuse()

    /** Base64url without padding: payloads between devices. */
    fun urlBytes(key: String): ByteArray = Base64Url.decode(text(key))?.takeIf { Base64Url.encode(it) == text(key) } ?: refuse()

    fun fields(key: String): CloudFields = CloudFields(value(key).objectOrNull ?: refuse(), refuse)

    /** As [fields], with exactly these [keys]. */
    fun fields(key: String, keys: Set<String>): CloudFields {
        val found = value(key).objectOrNull ?: refuse()
        if (found.keys != keys) refuse()
        return CloudFields(found, refuse)
    }

    fun array(key: String): List<JsonValue> = value(key).arrayOrNull ?: refuse()
    fun objects(key: String): List<CloudFields> = array(key).map { CloudFields(it.objectOrNull ?: refuse(), refuse) }
    fun texts(key: String): List<String> = array(key).map { it.textOrNull ?: refuse() }

    /** For what an answer may leave out or get wrong without harm. */
    fun textOrNull(key: String): String? = members[key]?.textOrNull
    fun longOrNull(key: String): Long? = members[key]?.longOrNull

    val keys: Set<String> get() = members.keys

    /** Whether there is a value: a member that is missing and one that is `null` are the same. */
    fun has(key: String): Boolean = members[key].let { it != null && !it.isNull }

    fun <T> ifPresent(key: String, read: CloudFields.(String) -> T): T? = if (has(key)) read(key) else null

    private fun value(key: String): JsonValue = members[key] ?: refuse()
}

internal object CloudJson {

    /** Any object, whatever else it holds: an answer of a server that may be newer. */
    fun open(data: ByteArray, refuse: () -> Nothing): CloudFields = CloudFields(members(data, refuse), refuse)

    /** An object with exactly these [keys], each of which may be `null`. One of the [optional] ones may also be missing. */
    fun exact(data: ByteArray, keys: Set<String>, refuse: () -> Nothing, optional: Set<String> = emptySet()): CloudFields {
        val members = members(data, refuse)
        if (members.keys + optional != keys + optional) refuse()
        return CloudFields(members, refuse)
    }

    private fun members(data: ByteArray, refuse: () -> Nothing): Map<String, JsonValue> = try {
        CanonicalJson.parse(data).objectOrNull
    } catch (_: CanonicalJson.Failure) {
        null
    } ?: refuse()

    /** Sorted keys, `/` as it is, no white space: what Swift's encoder writes with `.sortedKeys, .withoutEscapingSlashes`. */
    fun encode(vararg members: Pair<String, JsonValue>): ByteArray = CanonicalJson.encode(JsonValue.obj(*members))
}

internal val String.json: JsonValue get() = JsonValue.of(this)
internal val Long.json: JsonValue get() = JsonValue.of(this)
internal val Int.json: JsonValue get() = JsonValue.of(this)
internal val Boolean.json: JsonValue get() = JsonValue.of(this)

/** Lower case, as every payload and address has it. */
internal val UUID.json: JsonValue get() = Uuids.lowercase(this).json

internal fun ByteArray.base64Json(): JsonValue = Base64Std.encode(this).json
internal fun ByteArray.base64UrlJson(): JsonValue = Base64Url.encode(this).json
internal fun <T : Any> T?.orJsonNull(json: (T) -> JsonValue): JsonValue = if (this == null) JsonValue.Null else json(this)
