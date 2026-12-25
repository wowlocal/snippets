package com.khm.snippets.core.git

import com.khm.snippets.core.json.FoundationJson
import com.khm.snippets.core.json.FoundationJsonException
import com.khm.snippets.core.json.FoundationJsonNode
import com.khm.snippets.core.text.FoundationText

/**
 * One of the library's small JSON files as the Swift readers see it.
 *
 * They read a file twice: with `JSONSerialization`, to compare its exact key set, and
 * then with `JSONDecoder`, for the values. The two disagree in details that decide
 * whether a file counts as readable, so both views are kept:
 *
 * - `JSONSerialization` checks every string and number in the file, also under keys
 *   nobody reads, and drops one leading U+FEFF from keys and strings;
 * - `JSONDecoder` keeps that U+FEFF, and reads `1.0` as the integer 1.
 *
 * In both, the first of two members with the same key wins.
 */
internal class GitJsonObject private constructor(
    private val serialized: Map<String, FoundationJsonNode>,
    private val decoded: FoundationJsonNode.Members,
) {
    /** `Set(object.keys)`. */
    val keys: Set<String> get() = serialized.keys

    /** `object[key] as? String`. */
    fun serializedText(key: String): String? = textOf(serialized[key])?.removePrefix(BYTE_ORDER_MARK)

    /** `object[key] as? Int`, for a whole number. */
    fun serializedInteger(key: String): Long? = integerOf(serialized[key])

    /** `object[key] as? [String: Any]`. */
    fun serializedObject(key: String): GitJsonObject? = (serialized[key] as? FoundationJsonNode.Object)?.let(::of)

    /** `JSONDecoder` reading a `String`. */
    fun text(key: String): String? = textOf(decoded[key])

    /** `JSONDecoder` reading an `Int`. */
    fun integer(key: String): Long? = integerOf(decoded[key])

    /** `JSONDecoder` reading a `Bool`. */
    fun boolean(key: String): Boolean? = when (decoded[key]) {
        FoundationJsonNode.True -> true
        FoundationJsonNode.False -> false
        else -> null
    }

    // Every value was decoded once by `check`, so reading it again cannot fail.
    private fun textOf(node: FoundationJsonNode?): String? = (node as? FoundationJsonNode.Text)?.value()

    private fun integerOf(node: FoundationJsonNode?): Long? {
        val number = (node as? FoundationJsonNode.Number)?.doubleValue() ?: return null
        val whole = number.toLong()
        return if (whole.toDouble() == number) whole else null
    }

    companion object {
        private const val BYTE_ORDER_MARK = "\uFEFF"

        /** The object in [data], or null when it is not JSON or not an object. */
        fun parse(data: ByteArray): GitJsonObject? = try {
            val root = FoundationJson.parse(data) as? FoundationJsonNode.Object
            root?.let {
                check(it)
                of(it)
            }
        } catch (_: FoundationJsonException) {
            null
        }

        private fun of(node: FoundationJsonNode.Object): GitJsonObject {
            val serialized = LinkedHashMap<String, FoundationJsonNode>()
            for ((key, value) in node.entries()) {
                val name = FoundationText.nfc(key.removePrefix(BYTE_ORDER_MARK))
                if (name !in serialized) serialized[name] = value
            }
            return GitJsonObject(serialized, node.members())
        }

        // Nesting is limited by the scanner, so recursion is bounded.
        private fun check(node: FoundationJsonNode) {
            when (node) {
                is FoundationJsonNode.Text -> node.value()
                is FoundationJsonNode.Number -> node.doubleValue()
                is FoundationJsonNode.Array -> node.elements.forEach(::check)
                is FoundationJsonNode.Object -> node.entries().forEach { check(it.second) }
                FoundationJsonNode.Null, FoundationJsonNode.True, FoundationJsonNode.False -> Unit
            }
        }
    }
}
