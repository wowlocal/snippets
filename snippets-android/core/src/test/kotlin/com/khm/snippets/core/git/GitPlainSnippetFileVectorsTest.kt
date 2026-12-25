package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Markdown format against Apple's own answers: `git-plain-v1.json`, the fixture the
 * Linux tests read, and the Swift vectors G07, which wrap a later run of the same generator
 * and add slugs and envelopes that must or must not render.
 */
class GitPlainSnippetFileVectorsTest {
    private val linux: JsonObject by lazy {
        val stream = checkNotNull(javaClass.getResourceAsStream("/fixtures/linux/git-plain-v1.json"))
        stream.bufferedReader(Charsets.UTF_8).use { Json.parseToJsonElement(it.readText()) }.jsonObject
    }

    /** One group from both sources; they must agree with the code and so with each other. */
    private fun entries(group: String, minimum: Int): List<JsonObject> {
        val fixture = linux.getValue(group).jsonArray.map { it.jsonObject }
        val vectors = SwiftVectors.cases("G07-git-plain-text", group).map { it.element("entry").jsonObject }
        assertTrue(fixture.size >= minimum && vectors.size >= minimum, group)
        return fixture + vectors
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
    private fun JsonObject.isNull(key: String): Boolean = getValue(key) is JsonNull
    private fun JsonObject.bytes(key: String): ByteArray = assertNotNull(Base64Std.decodeCanonical(text(key)))
    private fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean
    private fun canonical(envelope: SyncEnvelope): String = envelope.canonicalBytes().decodeToString()

    private fun readOrNull(file: ByteArray, path: String, id: UUID? = null): GitPlainSnippetFile.Reading? = try {
        GitPlainSnippetFile.read(file, path, id)
    } catch (_: GitPlainSnippetFile.Failure) {
        null
    }

    @Test fun renderedFilesAreTheAppleBytes() {
        for (case in entries("render", 15)) {
            val label = case.text("label")
            val envelope = SyncEnvelope.parse(case.text("envelope").toByteArray())
            val name = assertNotNull(envelope.fields).name
            if (name !in transliteratedByApple) assertEquals(case.text("fileName"), GitPlainSnippetFile.fileName(name, envelope.id), label)
            if (case.isNull("markdown")) {
                assertFalse(GitPlainSnippetFile.canRender(envelope), label)
                continue
            }
            val rendered = GitPlainSnippetFile.render(envelope)
            assertContentEquals(case.bytes("markdown"), rendered, label)
            val reading = GitPlainSnippetFile.read(rendered, "snippets/x.md")
            assertFalse(reading.edited, label)
            assertEquals(case.text("envelope"), canonical(reading.envelope), label)
        }
    }

    @Test fun editedAndHandMadeFilesReadAsTheAppleEnvelopes() {
        var edited = 0
        var unreadable = 0
        for (case in entries("read", 122)) {
            val label = case.text("label")
            val path = case.text("path")
            val file = case.bytes("file")
            assertEquals(case.text("declaredID"), GitPlainSnippetFile.declaredId(file, path).toString(), label)
            assertEquals(case.flag("hasFrontMatter"), GitPlainSnippetFile.hasFrontMatter(file), label)
            val reading = readOrNull(file, path)
            if (case.isNull("envelope")) {
                assertNull(reading, label)
                unreadable += 1
                continue
            }
            assertNotNull(reading, label)
            assertEquals(case.text("envelope"), canonical(reading.envelope), label)
            assertEquals(case.flag("edited"), reading.edited, label)
            if (reading.edited) {
                edited += 1
                // The normalized rewrite every device commits is byte-identical.
                val rewritten = GitPlainSnippetFile.renderOrNull(reading.envelope)
                if (case.isNull("normalized")) assertNull(rewritten, label)
                else assertContentEquals(case.bytes("normalized"), rewritten, label)
            }
            val tombstone = reading.envelope.tombstoned(GitPlainSnippetFile.bumped(reading.envelope.hlc), "00000000")
            assertEquals(case.text("tombstone"), canonical(tombstone), label)
            val name = runCatching { GitPlainSnippetFile.parse(file) }.getOrNull()?.name
            assertEquals(if (case.isNull("renamedFrom")) null else case.text("renamedFrom"), name, label)
        }
        assertTrue(edited >= 100 && unreadable >= 16)
    }

    @Test fun aFileIsExactOnlyUnderTheIdItDeclares() {
        var exact = 0
        for (case in entries("readAssigned", 13)) {
            val label = "${case.text("label")} as ${case.text("assigned")}"
            val assigned = assertNotNull(Uuids.parseLowercase(case.text("assigned")))
            val reading = GitPlainSnippetFile.read(case.bytes("file"), case.text("path"), assigned)
            assertEquals(case.flag("edited"), reading.edited, label)
            assertEquals(assigned, reading.envelope.id, label)
            assertEquals(case.text("envelope"), canonical(reading.envelope), label)
            if (!reading.edited) exact += 1
        }
        assertEquals(4, exact, "only the `sync` id, with an `id` line saying the same, reads as exact")
    }

    /** `newer_formats_are_unreadable_never_hand_edits` in `git_plain_tests.rs`. */
    @Test fun newerFormatsAreUnreadableNeverHandEdits() {
        val reads = linux.getValue("read").jsonArray.map { it.jsonObject }.associateBy { it.text("label") }
        for (label in listOf(
            "sync-schema-2", "sync-extra-key", "sync-newer-schema-partial", "sync-newer-superset",
            "sync-newer-superset-bad-types", "sync-current-then-newer", "sync-newer-crlf",
        )) {
            val case = reads.getValue(label)
            val failure = runCatching { GitPlainSnippetFile.read(case.bytes("file"), case.text("path")) }.exceptionOrNull()
            assertEquals<Throwable?>(GitPlainSnippetFile.Failure.TooNew(), failure, label)
        }
        for (label in listOf(
            "sync-schema-float-2", "sync-schema-huge", "sync-schema-0", "sync-extra-key-missing-one", "sync-newer-array",
        )) {
            val case = reads.getValue(label)
            assertTrue(GitPlainSnippetFile.read(case.bytes("file"), case.text("path")).edited, label)
        }
    }

    @Test fun pathDerivedIdsMatch() {
        for (case in entries("derivedID", 5)) {
            assertEquals(case.text("id"), GitPlainSnippetFile.derivedId(case.text("path")).toString())
        }
    }

    /**
     * Apple transliterates other scripts with ICU, which `:core` does not have, so names in
     * these scripts give another slug here, as on Linux. Names are cosmetic. Everything
     * else must be Apple's slug, and this list must not grow unnoticed.
     */
    private val transliteratedByApple = mapOf(
        "Привет мир" to "snippet", "日本語のテキスト" to "snippet", "Ελληνικά" to "snippet", "Привет, мир" to "snippet",
        "日本語" to "snippet", "中文 名称" to "snippet", "한국어" to "snippet", "العربية" to "snippet",
        "עברית" to "snippet", "हिन्दी" to "snippet", "ไทย" to "snippet",
    )

    @Test fun fileNamesMatchExceptForOtherScripts() {
        val id = assertNotNull(Uuids.parseLowercase("617a0002-0000-4000-8000-000000000002"))
        val seen = HashSet<String>()
        fun check(name: String, apple: String, id8: String) {
            val slug = GitPlainSnippetFile.slug(name)
            val here = transliteratedByApple[name]
            if (here != null) {
                seen.add(name)
                assertEquals(here, slug, name)
                assertTrue(apple != slug, "$name is not an exception")
            } else {
                assertEquals(apple, "$slug-$id8.md", name)
            }
        }
        for (case in entries("fileName", 18)) check(case.text("name"), case.text("fileName"), "617a0002")
        for (case in SwiftVectors.cases("G07-git-plain-text", "slug")) check(case.text("snippetName"), case.string("fileName"), "a0b1c2d3")
        assertEquals(transliteratedByApple.keys, seen)
        assertEquals("hello-world-617a0002.md", GitPlainSnippetFile.fileName("Hello, World!", id))
    }

    @Test fun handTypedTagsNormalizeAsOnApple() {
        fun strings(array: JsonArray): List<String> = array.map { it.jsonPrimitive.content }
        for (case in entries("normalizedTags", 56)) {
            val input = strings(case.getValue("input").jsonArray)
            assertEquals(strings(case.getValue("normalized").jsonArray), SnippetTagging.normalizedTags(input), "$input")
        }
    }

    @Test fun plainLibrariesHaveTheAppleReadmeAndManifest() {
        val constants = SwiftVectors.cases("G07-git-plain-text", "constant").associate { it.name.removePrefix("constant-") to it.string("value") }
        for (source in listOf(constants, linux.filterValues { it is kotlinx.serialization.json.JsonPrimitive }.mapValues { it.value.jsonPrimitive.content })) {
            assertEquals(source["plainReadme"], GitSyncLayout.readme(GitLibraryMode.PLAIN_TEXT))
            assertEquals(source["encryptedReadme"], GitSyncLayout.readme(GitLibraryMode.ENCRYPTED))
            val dataset = assertNotNull(Uuids.parseLowercase(source.getValue("manifestDataset")))
            assertEquals(source["plainManifest"], GitSyncManifest(dataset, GitLibraryMode.PLAIN_TEXT).encoded().decodeToString())
        }
    }

    @Test fun whatRendersAndWhatStaysCiphertext() {
        val cases = SwiftVectors.cases("G07-git-plain-text", "render-extra")
        assertEquals(15, cases.size)
        for (case in cases) {
            val described = case.obj("envelope")
            if (described.has("canonicalError")) {
                // A body that is not UTF-8: only a caller that builds an envelope can hold one.
                val fields = SyncEnvelope.Fields("Bad", "", described.obj("fields").bytes("contentHex"), emptyList(), true, false, 0.0, 0.0)
                val hlc = assertNotNull(com.khm.snippets.core.clock.Hlc.parse("019face339f4-0003-aabbccdd"))
                assertFalse(GitPlainSnippetFile.canRender(SyncEnvelope(UUID(1, 2), hlc, "aabbccdd", false, false, fields)), case.label)
                continue
            }
            val envelope = SyncEnvelope.parse(described.string("canonicalText").toByteArray())
            assertEquals(case.boolean("canRender"), GitPlainSnippetFile.canRender(envelope), case.label)
            envelope.fields?.let { assertEquals(case.string("fileName"), GitPlainSnippetFile.fileName(it.name, envelope.id), case.label) }
            if (case.boolean("canRender")) {
                assertContentEquals(assertNotNull(Base64Std.decodeCanonical(case.string("markdownBase64"))), GitPlainSnippetFile.render(envelope), case.label)
            }
        }
    }
}
