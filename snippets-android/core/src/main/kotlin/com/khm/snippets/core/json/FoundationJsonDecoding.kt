package com.khm.snippets.core.json

import com.khm.snippets.core.canonical.JsonValue

/** How a typed read failed, with Foundation's four `DecodingError` cases. */
internal class JsonDecodeException(val kind: Kind, detail: String) : Exception(detail) {
    enum class Kind { KEY_NOT_FOUND, VALUE_NOT_FOUND, TYPE_MISMATCH, DATA_CORRUPTED }
}

/**
 * Typed reads of a [FoundationJsonNode] with the outcomes of Swift's
 * `KeyedDecodingContainer`, for hand-written decoders that treat a missing key, an
 * explicit null, a wrong type and a malformed value differently (`vault.json`, a backup).
 */
internal object FoundationJsonDecoding {

    /** [FoundationJson.parse], with every failure reported as `DecodingError.dataCorrupted`. */
    @Throws(JsonDecodeException::class)
    fun parse(data: ByteArray): FoundationJsonNode = try {
        FoundationJson.parse(data)
    } catch (failure: FoundationJsonException) {
        throw corrupted(failure.message ?: "the data is not JSON")
    }

    fun corrupted(detail: String) = JsonDecodeException(JsonDecodeException.Kind.DATA_CORRUPTED, detail)

    private fun mismatch(expected: String) =
        JsonDecodeException(JsonDecodeException.Kind.TYPE_MISMATCH, "expected $expected")

    /** `decoder.container(keyedBy:)`. */
    @Throws(JsonDecodeException::class)
    fun members(node: FoundationJsonNode): FoundationJsonNode.Members {
        val container = node as? FoundationJsonNode.Object ?: throw mismatch("an object")
        return try {
            container.members()
        } catch (failure: FoundationJsonException) {
            throw corrupted(failure.message ?: "malformed object key")
        }
    }

    /** `container.decode(_:forKey:)`: the node, or the error for a missing key or an explicit null. */
    @Throws(JsonDecodeException::class)
    fun required(members: FoundationJsonNode.Members, key: String): FoundationJsonNode {
        val node = members[key]
            ?: throw JsonDecodeException(JsonDecodeException.Kind.KEY_NOT_FOUND, "no value for \"$key\"")
        if (node === FoundationJsonNode.Null) {
            throw JsonDecodeException(JsonDecodeException.Kind.VALUE_NOT_FOUND, "\"$key\" is null")
        }
        return node
    }

    /** `decodeIfPresent`: `null` for a missing key and for an explicit null. */
    fun present(members: FoundationJsonNode.Members, key: String): FoundationJsonNode? =
        members[key]?.takeUnless { it === FoundationJsonNode.Null }

    @Throws(JsonDecodeException::class)
    fun string(node: FoundationJsonNode): String {
        val text = node as? FoundationJsonNode.Text ?: throw mismatch("a string")
        return try {
            text.value()
        } catch (failure: FoundationJsonException) {
            throw corrupted(failure.message ?: "malformed string")
        }
    }

    @Throws(JsonDecodeException::class)
    fun boolean(node: FoundationJsonNode): Boolean = when (node) {
        FoundationJsonNode.True -> true
        FoundationJsonNode.False -> false
        else -> throw mismatch("a boolean")
    }

    @Throws(JsonDecodeException::class)
    fun long(node: FoundationJsonNode): Long {
        val number = node as? FoundationJsonNode.Number ?: throw mismatch("a number")
        return try {
            number.longValue()
        } catch (failure: FoundationJsonException) {
            throw corrupted(failure.message ?: "malformed number")
        }
    }

    @Throws(JsonDecodeException::class)
    fun double(node: FoundationJsonNode): Double {
        val number = node as? FoundationJsonNode.Number ?: throw mismatch("a number")
        return try {
            number.doubleValue()
        } catch (failure: FoundationJsonException) {
            throw corrupted(failure.message ?: "malformed number")
        }
    }

    @Throws(JsonDecodeException::class)
    fun array(node: FoundationJsonNode): List<FoundationJsonNode> = (node as? FoundationJsonNode.Array)?.elements ?: throw mismatch("an array")

    /**
     * Swift's `JSONValue.init(from:)`: null, then Bool, then Int64, then Double, then
     * String, array and object. A value that is none of them (a malformed number or
     * string anywhere inside) fails as a whole.
     */
    @Throws(JsonDecodeException::class)
    fun passthrough(node: FoundationJsonNode): JsonValue = when (node) {
        FoundationJsonNode.Null -> JsonValue.Null
        FoundationJsonNode.True -> JsonValue.Bool(true)
        FoundationJsonNode.False -> JsonValue.Bool(false)
        is FoundationJsonNode.Number -> try {
            JsonValue.Integer(node.longValue())
        } catch (_: FoundationJsonException) {
            JsonValue.Real(double(node))
        }
        is FoundationJsonNode.Text -> JsonValue.Text(string(node))
        is FoundationJsonNode.Array -> JsonValue.Array(node.elements.map(::passthrough))
        is FoundationJsonNode.Object -> {
            val out = LinkedHashMap<String, JsonValue>()
            for (member in members(node).all) out[member.key] = passthrough(member.value)
            JsonValue.Object(out)
        }
    }

    /**
     * `JSONPassthroughBag.decode`: every key that is not [known], with a value that
     * cannot be represented left out rather than failing the load.
     */
    fun bag(members: FoundationJsonNode.Members, known: Set<String>): Map<String, JsonValue> {
        val bag = LinkedHashMap<String, JsonValue>()
        for (member in members.all) {
            if (member.key in known) continue
            try {
                bag[member.key] = passthrough(member.value)
            } catch (_: JsonDecodeException) {
                // Swift: `try?`, so one unrepresentable value cannot quarantine a vault.
            }
        }
        return bag
    }
}
