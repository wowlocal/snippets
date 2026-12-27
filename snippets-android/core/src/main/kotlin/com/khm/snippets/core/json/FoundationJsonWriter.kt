package com.khm.snippets.core.json

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.canonical.SwiftDouble
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.text.FoundationText

/**
 * Writes a [JsonValue] the way Foundation's `JSONEncoder` does, byte for byte, in two
 * layouts:
 *
 * - [prettyPrinted] is `[.prettyPrinted, .sortedKeys]`: two-space indent, `"key" : value`,
 *   a blank line inside an empty array or object, no trailing newline.
 * - [compact] is `[.sortedKeys]`: one line without spaces.
 *
 * Both write keys in UTF-8 byte order, `/` escaped as `\/`, and a whole double without `.0`.
 *
 * Local files do not have to match Foundation's bytes, but one fixed spelling keeps the
 * output deterministic, and this is the one a Swift build of the same file would write.
 */
object FoundationJsonWriter {

    private const val COMPACT = -1

    /** A number that JSON cannot spell (NaN or infinite). Foundation's encoder throws here too. */
    class NonFiniteNumber : IllegalArgumentException("JSON cannot represent a number that is not finite")

    @Throws(NonFiniteNumber::class)
    fun prettyPrinted(value: JsonValue): ByteArray = written(value, pretty = true)

    @Throws(NonFiniteNumber::class)
    fun compact(value: JsonValue): ByteArray = written(value, pretty = false)

    private fun written(value: JsonValue, pretty: Boolean): ByteArray {
        val out = ByteSink()
        write(value, if (pretty) 0 else COMPACT, out)
        return out.toByteArray()
    }

    /** [indent] is the depth of [value] in the indented layout, or [COMPACT]. */
    private fun write(value: JsonValue, indent: Int, out: ByteSink) {
        when (value) {
            is JsonValue.Null -> writeAscii("null", out)
            is JsonValue.Bool -> writeAscii(if (value.value) "true" else "false", out)
            is JsonValue.Integer -> writeAscii(value.value.toString(), out)
            is JsonValue.Real -> writeAscii(number(value.value), out)
            is JsonValue.Text -> writeString(Utf8.encode(value.value), out)
            is JsonValue.Utf8 -> writeString(value.bytes, out)
            is JsonValue.Array -> writeContainer('[', ']', value.elements, indent, out) { element, inner ->
                write(element, inner, out)
            }
            is JsonValue.Object -> {
                val keys = sorted(value.members.keys)
                writeContainer('{', '}', keys, indent, out) { key, inner ->
                    writeString(Utf8.encode(key), out)
                    writeAscii(if (indent == COMPACT) ":" else " : ", out)
                    write(value.members.getValue(key), inner, out)
                }
            }
        }
    }

    /** A library is thousands of objects whose keys are in order already: nothing to sort, and nothing to allocate. */
    private fun sorted(keys: Set<String>): Collection<String> {
        var previous: String? = null
        for (key in keys) {
            if (previous != null && FoundationText.compareScalars(previous, key) > 0) return keys.sortedWith(FoundationText::compareScalars)
            previous = key
        }
        return keys
    }

    private inline fun <T> writeContainer(
        open: Char,
        close: Char,
        items: Collection<T>,
        indent: Int,
        out: ByteSink,
        writeItem: (item: T, indent: Int) -> Unit,
    ) {
        val inner = if (indent == COMPACT) COMPACT else indent + 1
        out.write(open.code)
        // The indented layout breaks the line even when there is nothing inside.
        if (indent != COMPACT) out.write('\n'.code)
        var first = true
        for (item in items) {
            if (!first) {
                out.write(','.code)
                if (indent != COMPACT) out.write('\n'.code)
            }
            first = false
            writeIndent(inner, out)
            writeItem(item, inner)
        }
        if (indent != COMPACT) out.write('\n'.code)
        writeIndent(indent, out)
        out.write(close.code)
    }

    /** Swift's `description` of the double, minus a trailing `.0`: `700000000`, `0.25`, `1e+16`, `-0`. */
    private fun number(value: Double): String {
        if (!value.isFinite()) throw NonFiniteNumber()
        val description = SwiftDouble.description(value)
        return if (description.endsWith(".0")) description.substring(0, description.length - 2) else description
    }

    private fun writeIndent(indent: Int, out: ByteSink) {
        repeat(indent) {
            out.write(' '.code)
            out.write(' '.code)
        }
    }

    private fun writeAscii(text: String, out: ByteSink) {
        for (character in text) out.write(character.code)
    }

    private fun writeString(utf8: ByteArray, out: ByteSink) {
        out.write('"'.code)
        // Nearly every byte is written as it is: those go in runs.
        var start = 0
        for (index in utf8.indices) {
            val byte = utf8[index].toInt()
            // Negative is 0x80 and above.
            if (byte < 0 || (byte >= 0x20 && byte != '"'.code && byte != '\\'.code && byte != '/'.code)) continue
            out.write(utf8, start, index)
            start = index + 1
            when (byte) {
                '"'.code -> writeAscii("\\\"", out)
                '\\'.code -> writeAscii("\\\\", out)
                '/'.code -> writeAscii("\\/", out)
                0x08 -> writeAscii("\\b", out)
                0x0C -> writeAscii("\\f", out)
                0x0A -> writeAscii("\\n", out)
                0x0D -> writeAscii("\\r", out)
                0x09 -> writeAscii("\\t", out)
                else -> {
                    writeAscii("\\u00", out)
                    out.write("0123456789abcdef"[byte ushr 4].code)
                    out.write("0123456789abcdef"[byte and 0x0F].code)
                }
            }
        }
        out.write(utf8, start, utf8.size)
        out.write('"'.code)
    }
}

/** `ByteArrayOutputStream` without its lock, which is taken for every byte: that is most of the time a phone needs to write a library. */
private class ByteSink {
    private var bytes = ByteArray(INITIAL)
    private var size = 0

    fun write(byte: Int) {
        if (size == bytes.size) bytes = bytes.copyOf(size * 2)
        bytes[size++] = byte.toByte()
    }

    /** The bytes of [source] from [start] to [end], exclusive. */
    fun write(source: ByteArray, start: Int, end: Int) {
        val count = end - start
        if (size + count > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + count))
        System.arraycopy(source, start, bytes, size, count)
        size += count
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    private companion object {
        const val INITIAL = 8 * 1024
    }
}
