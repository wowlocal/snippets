package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.search.SwiftStrings
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID

/**
 * What a plain-text library needs beyond the wire: the library sealer, to open the
 * records the engine submits and to seal the ones read back from Markdown, so the engine
 * sees ordinary sealed records either way. It must be the sealer the engine uses.
 */
class GitPlainCodec(val sealer: BlobSealer)

/**
 * One ordinary snippet as a Markdown file with front matter (`GitPlainText.swift`):
 *
 * ```
 * ---
 * name: "Greeting"
 * keyword: "hi"
 * tags: ["work"]
 * enabled: true
 * pinned: false
 * id: 617a0002-0000-4000-8000-000000000002
 * sync: eyJjcmVhdGVkQXQiOjgwM…
 * ---
 * Hello there!
 * ```
 *
 * The body is everything after the closing `---` line, minus the single newline that ends
 * the file. `sync` carries what a person never edits (clock, origin, timestamps, extension
 * bag) and the envelope hash it was written with. Reading rebuilds the envelope from the
 * file; if its hash still matches, the file is exactly what a device wrote. If not,
 * someone edited it, and every device derives the same new revision from the file alone:
 * the foreign device's clock, one tick after the one in `sync`.
 *
 * Text is compared the way Swift compares it, by whole `Character`s: a `#` or `:` with a
 * combining mark on it is not a `#` or a `:`.
 */
object GitPlainSnippetFile {
    const val DIRECTORY_NAME = "snippets"
    const val FILE_EXTENSION = ".md"
    const val MAXIMUM_FILE_BYTES = 1_100_000

    private const val SLUG_LENGTH = 48
    private val SYNC_KEYS = setOf("createdAt", "hash", "hlc", "id", "origin", "schemaVersion", "updatedAt", "x")
    private val BYTE_ORDER_MARK = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
    private val SEPARATOR = "---".toByteArray(Charsets.US_ASCII)
    private const val LF = '\n'.code.toByte()
    private const val CR = '\r'.code.toByte()

    sealed class Failure(message: String) : Exception(message) {
        class Malformed : Failure("the Markdown file is not a readable snippet")

        /**
         * Written by a newer Snippets (a later `sync` schema, or `sync` keys this build
         * does not know). Delivered as unreadable and never rewritten, so an older build
         * cannot downgrade it.
         */
        class TooNew : Failure("the Markdown file was written by a newer version of Snippets")

        override fun equals(other: Any?): Boolean = other is Failure && javaClass == other.javaClass
        override fun hashCode(): Int = javaClass.hashCode()
    }

    /** What [read] returns: the envelope, and whether the file was edited since a device wrote it. */
    data class Reading(val envelope: SyncEnvelope, val edited: Boolean)

    // MARK: Writing

    /**
     * Whether an envelope can be written as a readable file. Secure records, deletions,
     * anything carrying extension data (which can hold a secure loser's conflict snapshot,
     * or a future field meant to stay encrypted) and anything that would not read back
     * exactly stay ciphertext.
     */
    fun canRender(envelope: SyncEnvelope): Boolean = renderOrNull(envelope) != null

    /** [render], or null when the envelope must stay ciphertext. */
    fun renderOrNull(envelope: SyncEnvelope): ByteArray? = try {
        render(envelope)
    } catch (_: Failure) {
        null
    }

    /** The file for `envelope`, verified to read back as exactly that envelope. */
    @Throws(Failure::class)
    fun render(envelope: SyncEnvelope): ByteArray {
        val fields = envelope.fields
        if (envelope.deleted || envelope.secure || envelope.x.isNotEmpty() ||
            envelope.schemaVersion != SyncEnvelope.CURRENT_SCHEMA_VERSION || fields == null ||
            fields.contentByteCount >= MAXIMUM_FILE_BYTES - 4_096 || !CanonicalJson.isValidUtf8(fields.contentBytes)
        ) {
            throw Failure.Malformed()
        }
        val data = try {
            unverifiedRender(envelope, fields)
        } catch (_: CanonicalJson.Failure) {
            throw Failure.Malformed()
        }
        // Without this a snippet the parser reads differently would look hand-edited for ever.
        val reading = read(data, "$DIRECTORY_NAME/${Uuids.uppercase(envelope.id)}$FILE_EXTENSION")
        if (reading.edited || reading.envelope != envelope) throw Failure.Malformed()
        return data
    }

    private fun unverifiedRender(envelope: SyncEnvelope, fields: SyncEnvelope.Fields): ByteArray {
        val id = Uuids.lowercase(envelope.id)
        val meta = JsonValue.obj(
            "createdAt" to JsonValue.of(fields.createdAt),
            "hash" to JsonValue.of(envelope.envelopeHash()),
            "hlc" to JsonValue.of(envelope.hlc.string),
            "id" to JsonValue.of(id),
            "origin" to JsonValue.of(envelope.origin),
            "schemaVersion" to JsonValue.of(envelope.schemaVersion),
            "updatedAt" to JsonValue.of(fields.updatedAt),
            "x" to JsonValue.Object(envelope.x),
        )
        fun json(value: JsonValue): String = CanonicalJson.encodeToString(value)
        val front = "---\n" +
            "name: ${json(JsonValue.of(fields.name))}\n" +
            "keyword: ${json(JsonValue.of(fields.keyword))}\n" +
            "tags: ${json(JsonValue.Array(fields.tags.map(JsonValue::Text)))}\n" +
            "enabled: ${fields.isEnabled}\n" +
            "pinned: ${fields.isPinned}\n" +
            "id: $id\n" +
            "sync: ${base64Url(CanonicalJson.encode(meta))}\n" +
            "---\n"
        return Bytes.concat(Utf8.encode(front), fields.contentBytes, byteArrayOf(LF))
    }

    /**
     * `greeting-617a0002.md`: readable, sorted by name, and unique enough that two snippets
     * with one name do not collide.
     */
    fun fileName(name: String, id: UUID): String = "${slug(name)}-${Uuids.lowercase(id).substring(0, 8)}$FILE_EXTENSION"

    /**
     * Lowercase ASCII letters and digits joined by single hyphens, at most 48 long; an
     * empty result is `snippet`.
     *
     * Latin names give the slug Apple gives. Apple also transliterates other scripts
     * (`Привет` becomes `privet`) with ICU, which the JVM and Android API 28 do not have;
     * here, as on Linux, only diacritics are removed and other letters are dropped. Paths
     * are cosmetic: identity never comes from them, and an existing file keeps its path
     * until the snippet is renamed.
     */
    fun slug(text: String): String {
        val source = StringBuilder()
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        var index = 0
        while (index < decomposed.length) {
            val scalar = decomposed.codePointAt(index)
            index += Character.charCount(scalar)
            when (Character.getType(scalar).toByte()) {
                Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK -> Unit
                else -> source.appendCodePoint(scalar)
            }
        }
        val slug = StringBuilder()
        var pendingHyphen = false
        for (character in FoundationText.swiftLowercased(source.toString())) {
            if (character in 'a'..'z' || character in '0'..'9') {
                if (pendingHyphen && slug.isNotEmpty()) slug.append('-')
                pendingHyphen = false
                slug.append(character)
                if (slug.length >= SLUG_LENGTH) break
            } else {
                pendingHyphen = true
            }
        }
        return if (slug.isEmpty()) "snippet" else slug.toString()
    }

    // MARK: Identity

    /** Whether a name directly under `snippets/` is a snippet file. */
    fun isSnippetFileName(name: String): Boolean = hasSuffix(FoundationText.swiftLowercased(name), FILE_EXTENSION)

    /** Whether the file name says it belongs to `id` (`…-<id8>.md`), which decides between copies. */
    fun isNamedFor(fileName: String, id: UUID): Boolean =
        hasSuffix(fileName, "-${Uuids.lowercase(id).substring(0, 8)}$FILE_EXTENSION")

    /**
     * The id a file declares in its front matter, or for a file someone added by hand
     * without one, an id derived from its path, the same on every device. A file whose
     * front matter does not parse still keeps an `id` line it can be matched by.
     */
    fun declaredId(data: ByteArray, path: String): UUID {
        val parsed = parseOrNull(data)
        return parsed?.meta?.id ?: parsed?.id ?: scanId(data) ?: derivedId(path)
    }

    /**
     * Whether the file starts with a front-matter line (`---`, after an optional BOM). Such
     * a file that fails to parse is a mistake to quarantine, never a new snippet.
     */
    fun hasFrontMatter(data: ByteArray): Boolean {
        val start = contentStart(data)
        if (!data.startsWithBytes(SEPARATOR, start)) return false
        for (index in start + SEPARATOR.size until data.size) {
            when (data[index]) {
                LF -> return true
                ' '.code.toByte(), '\t'.code.toByte(), CR -> Unit
                else -> return false
            }
        }
        return true
    }

    /**
     * The id of a file whose front matter does not parse: its `sync` metadata's, else its
     * first valid `id` line's. Lines are split on bytes, so CRLF files scan too.
     */
    private fun scanId(data: ByteArray): UUID? {
        if (!hasFrontMatter(data)) return null
        val end = minOf(data.size, 16_384)
        var lineId: UUID? = null
        var isFirst = true
        var start = 0
        while (start < end) {
            val newline = data.indexOfByte(LF, start, end).let { if (it < 0) end else it }
            val from = start
            start = newline + 1
            if (newline == from) continue
            if (isFirst) {
                isFirst = false
                continue
            }
            val text = FoundationText.trimWhitespaceAndNewlines(data.decodeUtf8Lossy(from, newline))
            if (text == "---") break
            val lowered = FoundationText.swiftLowercased(text)
            if (hasPrefix(lowered, "sync:")) meta(FoundationText.trimWhitespace(text.substring(5)))?.let { return it.id }
            if (lineId == null && hasPrefix(lowered, "id:")) {
                lineId = idOnLine(FoundationText.trimWhitespace(text.substring(3)))
            }
        }
        return lineId
    }

    /** The first 16 bytes of a SHA-256 over the path, marked as a version 8 (custom) RFC 4122 UUID. */
    fun derivedId(path: String): UUID {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(Utf8.encode("snippets-git-plain-file-v1\n$path")).copyOf(Uuids.BYTE_COUNT)
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x80).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
        return Uuids.fromBytes(bytes)
    }

    // MARK: Reading

    /**
     * The envelope a file describes, and whether it was edited since a device wrote it.
     * `assignedId` gives the file a different id than it declares (a copy that kept the
     * original's id becomes its own snippet); that is always an edit.
     */
    @Throws(Failure::class)
    fun read(data: ByteArray, path: String, assignedId: UUID? = null): Reading {
        if (data.size > MAXIMUM_FILE_BYTES) throw Failure.Malformed()
        val parsed: Parsed
        if (hasFrontMatter(data)) {
            // A mistake in front matter quarantines this snippet; it never turns the file
            // into a different one.
            parsed = parse(data)
            if (parsed.newerSync) throw Failure.TooNew()
        } else {
            // A plain Markdown file added by hand: its name is the file name.
            val last = path.substringAfterLast('/')
            val stem = if (hasSuffix(last, FILE_EXTENSION)) last.dropLast(FILE_EXTENSION.length) else last
            parsed = Parsed(name = stem, body = bodyFrom(data, 0, isCrlf = false))
        }
        val meta = parsed.meta
        val id = assignedId ?: meta?.id ?: parsed.id ?: derivedId(path)

        // Exact only as a device wrote it: the current schema, and the id it declares. A
        // file read under another id (a copy, a changed `id` line) is always an edit, so
        // normalizing rewrites its `id` line.
        if (meta != null && meta.schemaVersion == SyncEnvelope.CURRENT_SCHEMA_VERSION &&
            meta.id == id && parsed.id == meta.id
        ) {
            val exact = envelopeOrNull(parsed, id, meta.hlc, meta.origin, parsed.tags.orEmpty())
            if (exact != null && exact.envelopeHash() == meta.hash) return Reading(exact, edited = false)
        }

        // Edited (or added) by hand. Deterministic from the file alone, so every device
        // derives the same revision and they never push the same edit back and forth.
        val hlc = meta?.let { Hlc.parse(it.hlc) }?.let(::bumped) ?: Hlc.of(0, 0, Hlc.FOREIGN_DEVICE)
        val tags = SnippetTagging.normalizedTags(parsed.tags.orEmpty())
        val edited = envelopeOrNull(parsed, id, hlc.string, Hlc.FOREIGN_DEVICE, tags) ?: throw Failure.Malformed()
        return Reading(edited, edited = true)
    }

    /** The next reading after `hlc`, on the foreign device. */
    fun bumped(hlc: Hlc): Hlc =
        if (hlc.counter < Hlc.MAX_COUNTER) Hlc.of(hlc.wallMs, hlc.counter + 1, Hlc.FOREIGN_DEVICE)
        else Hlc.of(hlc.wallMs + 1, 0, Hlc.FOREIGN_DEVICE)

    /** Whether the snippet in the file `previous` had another name than `name`: then its file is renamed. */
    internal fun isRenamed(previous: ByteArray, name: String): Boolean {
        val old = parseOrNull(previous)?.name ?: return false
        return !FoundationText.canonicalEquals(old, name)
    }

    /**
     * Builds the canonical envelope bytes and has [SyncEnvelope.parse] validate them, so a
     * file can never produce an envelope the wire layer would not accept.
     */
    private fun envelopeOrNull(parsed: Parsed, id: UUID, hlc: String, origin: String, tags: List<String>): SyncEnvelope? {
        val members = linkedMapOf(
            "schemaVersion" to JsonValue.of(SyncEnvelope.CURRENT_SCHEMA_VERSION),
            "id" to JsonValue.of(Uuids.lowercase(id)),
            "hlc" to JsonValue.of(hlc),
            "origin" to JsonValue.of(origin),
            "secure" to JsonValue.of(false),
            "deleted" to JsonValue.of(false),
            "contentHash" to JsonValue.of(SyncEnvelope.sha256Hex(parsed.body)),
            "fields" to JsonValue.obj(
                "name" to JsonValue.of(parsed.name.orEmpty()),
                "keyword" to JsonValue.of(parsed.keyword.orEmpty()),
                "content" to JsonValue.Utf8(parsed.body),
                "tags" to JsonValue.Array(tags.map(JsonValue::Text)),
                "isEnabled" to JsonValue.of(parsed.enabled ?: true),
                "isPinned" to JsonValue.of(parsed.pinned ?: false),
                "createdAt" to JsonValue.of(parsed.meta?.createdAt ?: 0.0),
                "updatedAt" to JsonValue.of(parsed.meta?.updatedAt ?: 0.0),
            ),
            "x" to JsonValue.Object(parsed.meta?.x.orEmpty()),
        )
        return try {
            members["hash"] = JsonValue.of(SyncEnvelope.sha256Hex(CanonicalJson.encode(JsonValue.Object(members))))
            SyncEnvelope.parse(CanonicalJson.encode(JsonValue.Object(members)))
        } catch (_: CanonicalJson.Failure) {
            null
        } catch (_: SyncEnvelope.Failure) {
            null
        }
    }

    // MARK: Parsing

    /** The `sync` line. */
    internal class Meta(
        /**
         * The snippet's id, covered by [hash]. It, not the editable `id` line, decides which
         * snippet a file is, so every device reads the same id from the same file.
         */
        val id: UUID,
        val hlc: String,
        val origin: String,
        val schemaVersion: Long,
        val createdAt: Double,
        val updatedAt: Double,
        val x: Map<String, JsonValue>,
        val hash: String,
    )

    internal class Parsed(
        val name: String? = null,
        val keyword: String? = null,
        val tags: List<String>? = null,
        val enabled: Boolean? = null,
        val pinned: Boolean? = null,
        val id: UUID? = null,
        val meta: Meta? = null,
        /** The `sync` line came from a newer format (see [Failure.TooNew]). */
        val newerSync: Boolean = false,
        val body: ByteArray,
    )

    private fun parseOrNull(data: ByteArray): Parsed? = try {
        parse(data)
    } catch (_: Failure) {
        null
    }

    /**
     * Front matter between `---` lines, then the body. Lenient about what people type: a
     * leading BOM, quoted or bare strings, JSON, bare or YAML block (`- item`) tag lists,
     * `yes`/`no`/`1`/`0`, CRLF line endings, blank lines, `#` comments and lines without a
     * key. Unknown keys are ignored.
     */
    @Throws(Failure::class)
    internal fun parse(data: ByteArray): Parsed {
        var cursor = contentStart(data)
        var lineIsCrlf = false

        /** The next line without its ending, moving [cursor] past it; null at the end. */
        fun nextLine(): String? {
            if (cursor >= data.size) return null
            val newline = data.indexOfByte(LF, cursor)
            var end = if (newline < 0) data.size else newline
            val start = cursor
            cursor = if (newline < 0) data.size else newline + 1
            val endsInCr = end > start && data[end - 1] == CR
            lineIsCrlf = endsInCr && newline >= 0
            if (endsInCr) end -= 1
            return FoundationText.trimWhitespace(data.decodeUtf8Lossy(start, end))
        }

        if (nextLine() != "---") throw Failure.Malformed()
        var name: String? = null
        var keyword: String? = null
        var tags: ArrayList<String>? = null
        var enabled: Boolean? = null
        var pinned: Boolean? = null
        var id: UUID? = null
        var meta: Meta? = null
        var newerSync = false
        var collectingTags = false
        while (true) {
            val text = nextLine() ?: throw Failure.Malformed()
            if (text == "---") break
            if (collectingTags && hasPrefix(text, "-")) {
                val item = string(FoundationText.trimWhitespace(text.substring(1)))
                if (item.isNotEmpty()) tags = (tags ?: ArrayList()).apply { add(item) }
                continue
            }
            collectingTags = false
            if (text.isEmpty() || hasPrefix(text, "#")) continue
            val colon = indexOfCharacter(text, ':')
            if (colon < 0) continue
            val value = FoundationText.trimWhitespace(text.substring(colon + 1))
            when (FoundationText.swiftLowercased(FoundationText.trimWhitespace(text.substring(0, colon)))) {
                "name" -> name = string(value)
                "keyword" -> keyword = string(value)
                "tags" -> {
                    tags = ArrayList(tags(value))
                    collectingTags = value.isEmpty()
                }
                "enabled" -> enabled = boolean(value)
                "pinned" -> pinned = boolean(value)
                // A mangled id is ignored (the file keeps the snippet it was at this path),
                // and the first valid `id` line wins over any later one.
                "id" -> if (id == null) id = idOnLine(value)
                "sync" -> {
                    meta = meta(value)
                    newerSync = isNewerSync(value)
                }
            }
        }
        // `lineIsCrlf` is now that of the closing line.
        return Parsed(name, keyword, tags, enabled, pinned, id, meta, newerSync, bodyFrom(data, cursor, lineIsCrlf))
    }

    private fun contentStart(data: ByteArray): Int = if (data.startsWithBytes(BYTE_ORDER_MARK)) BYTE_ORDER_MARK.size else 0

    /**
     * The file ends with one newline that is not part of the body; writers add `\n`, and an
     * editor that saved the file with CRLF line endings adds `\r\n`.
     */
    private fun bodyFrom(data: ByteArray, start: Int, isCrlf: Boolean): ByteArray {
        var end = data.size
        if (end > start && data[end - 1] == LF) {
            end -= 1
            if (isCrlf && end > start && data[end - 1] == CR) end -= 1
        }
        return data.copyOfRange(start, end)
    }

    private fun string(value: String): String {
        if (hasPrefix(value, "\"")) json(value)?.textOrNull?.let { return it }
        if (value.length < 2 || !hasPrefix(value, "'") || !hasSuffix(value, "'")) return value
        val inner = value.substring(1, value.length - 1)
        val out = StringBuilder(inner.length)
        var followsQuote = false
        forEachCharacter(inner) { start, end ->
            // The second of two quotes is dropped, and does not pair with a third.
            val isQuote = end == start + 1 && inner[start] == '\''
            if (!(isQuote && followsQuote)) out.append(inner, start, end)
            followsQuote = isQuote && !followsQuote
        }
        return out.toString()
    }

    /**
     * The id on an `id` line. `UUID(uuidString:)` reads a C string, so what follows a NUL
     * does not count; every device must see the same id, so it does not here either.
     */
    private fun idOnLine(value: String): UUID? = Uuids.parse(string(value).substringBefore('\u0000'))

    private fun tags(value: String): List<String> {
        if (hasPrefix(value, "[")) {
            val elements = json(value)?.arrayOrNull
            val texts = elements?.mapNotNull { it.textOrNull }
            if (texts != null && texts.size == elements.size) return texts
        }
        val inner = if (hasPrefix(value, "[") && hasSuffix(value, "]")) value.substring(1, value.length - 1) else value
        val tags = ArrayList<String>()
        fun add(from: Int, until: Int) {
            val item = string(FoundationText.trimWhitespace(inner.substring(from, until)))
            if (item.isNotEmpty()) tags.add(item)
        }
        var itemStart = 0
        forEachCharacter(inner) { start, end ->
            if (end == start + 1 && inner[start] == ',') {
                add(itemStart, start)
                itemStart = end
            }
        }
        add(itemStart, inner.length)
        return tags
    }

    private fun boolean(value: String): Boolean = when (FoundationText.swiftLowercased(value)) {
        "true", "yes", "on", "1" -> true
        "false", "no", "off", "0" -> false
        else -> throw Failure.Malformed()
    }

    private fun json(text: String): JsonValue? = json(Utf8.encode(text))

    private fun json(data: ByteArray): JsonValue? = try {
        CanonicalJson.parse(data)
    } catch (_: CanonicalJson.Failure) {
        null
    }

    /**
     * A well-formed `sync` object from a later schema, or with keys beyond the ones this
     * build writes. A malformed or partial one is a hand edit, not a newer format.
     */
    private fun isNewerSync(value: String): Boolean {
        val members = base64UrlDecoded(value)?.let(::json)?.objectOrNull ?: return false
        val schemaVersion = members["schemaVersion"]?.longOrNull
        if (schemaVersion != null && schemaVersion > SyncEnvelope.CURRENT_SCHEMA_VERSION) return true
        return members.size > SYNC_KEYS.size && members.keys.containsAll(SYNC_KEYS)
    }

    private fun meta(value: String): Meta? {
        val members = base64UrlDecoded(value)?.let(::json)?.objectOrNull ?: return null
        if (members.keys != SYNC_KEYS) return null
        return Meta(
            id = members.getValue("id").textOrNull?.let(Uuids::parseLowercase) ?: return null,
            hlc = members.getValue("hlc").textOrNull ?: return null,
            origin = members.getValue("origin").textOrNull ?: return null,
            schemaVersion = members.getValue("schemaVersion").longOrNull ?: return null,
            createdAt = members.getValue("createdAt").doubleOrNull ?: return null,
            updatedAt = members.getValue("updatedAt").doubleOrNull ?: return null,
            x = members.getValue("x").objectOrNull ?: return null,
            hash = members.getValue("hash").textOrNull ?: return null,
        )
    }

    // MARK: Text

    private fun isBoundary(text: String, index: Int): Boolean = SwiftStrings.isCharacterBoundary(text, index)

    /** Swift's `text.hasPrefix(prefix)` for an ASCII `prefix`, which nothing else is equivalent to. */
    private fun hasPrefix(text: String, prefix: String): Boolean = text.startsWith(prefix) && isBoundary(text, prefix.length)

    /** Swift's `text.hasSuffix(suffix)` for an ASCII `suffix`. */
    private fun hasSuffix(text: String, suffix: String): Boolean =
        text.endsWith(suffix) && isBoundary(text, text.length - suffix.length)

    /** Swift's `text.firstIndex(of: character)` for an ASCII `character`. */
    private fun indexOfCharacter(text: String, character: Char): Int {
        forEachCharacter(text) { start, end -> if (end == start + 1 && text[start] == character) return start }
        return -1
    }

    /** Visits the `Character`s of [text] in one pass, as the range of UTF-16 units each covers. */
    private inline fun forEachCharacter(text: String, visit: (Int, Int) -> Unit) {
        var start = 0
        while (start < text.length) {
            val end = FoundationText.nextCharacterBoundary(text, start)
            visit(start, end)
            start = end
        }
    }

    private fun base64Url(data: ByteArray): String =
        Base64Std.encode(data).replace('+', '-').replace('/', '_').replace("=", "")

    /**
     * Swift maps `-` and `_` to the standard alphabet, pads the text to a multiple of four
     * and calls `Data(base64Encoded:)`. That reader ignores unused bits and surplus padding
     * at the end, and takes a single `=` in the third place of the last group as "no second
     * byte": `ab=c` is the first and the third byte. (Measured on macOS 27.2.)
     */
    private fun base64UrlDecoded(text: String): ByteArray? {
        val standard = text.replace('-', '+').replace('_', '/')
        val symbols = standard.trimEnd('=')
        val gap = symbols.indexOf('=')
        if (gap < 0) return lenientBase64(symbols)
        if (gap != symbols.length - 2 || symbols.length % 4 != 0) return null
        val whole = lenientBase64(symbols.replace('=', 'A')) ?: return null
        val out = whole.copyOf(whole.size - 1)
        out[out.size - 1] = whole[whole.size - 1]
        return out
    }

    private fun lenientBase64(symbols: String): ByteArray? {
        if (symbols.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '+' && it != '/' }) return null
        // The JDK's decoder also ignores the unused bits of an unpadded last group.
        return try {
            java.util.Base64.getDecoder().decode(symbols)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
