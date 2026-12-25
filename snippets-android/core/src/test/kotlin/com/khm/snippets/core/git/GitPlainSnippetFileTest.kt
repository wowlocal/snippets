package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.git.testing.plainEnvelope
import com.khm.snippets.core.git.testing.secureEnvelope
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.system.measureTimeMillis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `GitPlainSnippetFileTests` in `Tests/Core/GitPlainTextTests.swift`. The vectors are in [GitPlainSnippetFileVectorsTest]. */
class GitPlainSnippetFileTest {
    private val snippetId = UUID.fromString("617a0002-0000-4000-8000-000000000002")

    private fun assertReads(expected: SyncEnvelope, file: ByteArray, message: String) {
        val (envelope, edited) = GitPlainSnippetFile.read(file, "snippets/x.md")
        assertFalse(edited, message)
        assertEquals(expected, envelope, message)
        assertEquals(expected.envelopeHash(), envelope.envelopeHash(), message)
    }

    private fun malformed(file: String) {
        assertEquals(
            GitPlainSnippetFile.Failure.Malformed(),
            assertFailsWith<GitPlainSnippetFile.Failure> { GitPlainSnippetFile.read(file.toByteArray(), "snippets/sig.md") },
        )
    }

    @Test fun aWrittenFileReadsBackAsTheSameEnvelope() {
        for (content in listOf("Hello there!", "two\nlines\n", "", "trailing blank\n\n", "тест 🙂", "---\nnot a header")) {
            val envelope = plainEnvelope(content = content)
            val data = GitPlainSnippetFile.render(envelope)
            val text = data.decodeToString()
            assertTrue(text.startsWith("---\nname: \"Greeting\"\nkeyword: \"hi\"\ntags: [\"work\"]\n"))
            assertTrue("\n---\n$content\n" in text, "the body is the text, verbatim")
            assertReads(envelope, data, content)
        }
    }

    @Test fun secureRecordsAndDeletionsAreNeverRendered() {
        val secure = secureEnvelope("PIN", "1234")
        assertFalse(GitPlainSnippetFile.canRender(secure))
        assertFailsWith<GitPlainSnippetFile.Failure.Malformed> { GitPlainSnippetFile.render(secure) }
        assertFalse(GitPlainSnippetFile.canRender(plainEnvelope().tombstoned(Hlc.of(2, 0, "a1b2c3d4"), "a1b2c3d4")))
    }

    /** Every device derives the same revision from the same edited file, after the one it was written with. */
    @Test fun anEditIsDetectedAndDeterministic() {
        val original = plainEnvelope()
        val text = GitPlainSnippetFile.render(original).decodeToString()
            .replace("Hello there!", "Hello, edited on GitHub")
            .replace("name: \"Greeting\"", "name: Greeting edited")
            .replace("tags: [\"work\"]", "tags: [work, Mail]")
            .replace("\n", "\r\n")
        val (first, edited) = GitPlainSnippetFile.read(text.toByteArray(), "snippets/a.md")
        val (second, _) = GitPlainSnippetFile.read(text.toByteArray(), "snippets/a.md")
        assertTrue(edited)
        assertEquals(first, second)
        assertEquals(original.id, first.id)
        assertTrue(first.hlc > original.hlc)
        assertEquals(Hlc.FOREIGN_DEVICE, first.origin)
        assertEquals("Hello, edited on GitHub", first.plainSnippet?.content)
        assertEquals("Greeting edited", first.plainSnippet?.name)
        assertEquals(SnippetTagging.normalizedTags(listOf("work", "Mail")), first.fields?.tags)
        assertEquals(original.fields?.createdAt, first.fields?.createdAt)

        // Rewritten with fresh metadata, the file reads as exactly that revision.
        assertReads(first, GitPlainSnippetFile.render(first), "normalized")
    }

    @Test fun aFileAddedByHandBecomesASnippet() {
        val (envelope, edited) = GitPlainSnippetFile.read("Just some text\n".toByteArray(), "snippets/Meeting notes.md")
        assertTrue(edited)
        assertEquals(GitPlainSnippetFile.derivedId("snippets/Meeting notes.md"), envelope.id)
        assertEquals("Meeting notes", envelope.plainSnippet?.name)
        assertEquals("Just some text", envelope.plainSnippet?.content)

        val front = "---\n# a comment\nname: 'Sig'\nkeyword: sig\ntags: a, b\nenabled: yes\npinned: no\n---\nBest,\nM\n".toByteArray()
        val (withFront, _) = GitPlainSnippetFile.read(front, "snippets/sig.md")
        assertEquals("Sig", withFront.plainSnippet?.name)
        assertEquals("sig", withFront.plainSnippet?.keyword)
        assertEquals("Best,\nM", withFront.plainSnippet?.content)
        assertEquals(listOf("a", "b"), withFront.fields?.tags)
        assertEquals(false, withFront.fields?.isPinned)
        assertEquals(withFront.id, GitPlainSnippetFile.declaredId(front, "snippets/sig.md"))
    }

    /**
     * Extension data can carry a secure loser's conflict snapshot; such a record and
     * anything that would not read back exactly stay ciphertext.
     */
    @Test fun onlyExactlyRoundTrippingSnippetsWithoutExtensionsAreRendered() {
        val withExtension = plainEnvelope().withExtension("contentConflict.v1.example", JsonValue.of("sealed secure loser"))
        assertFalse(GitPlainSnippetFile.canRender(withExtension))
        // `Fields` drops a leading U+FEFF from a new name, so only a changed copy can hold one.
        val plain = plainEnvelope()
        val marked = SyncEnvelope(
            plain.id, plain.hlc, plain.origin, secure = false, deleted = false, fields = plain.fields!!.copy(name = "\uFEFFName"),
        )
        assertFalse(GitPlainSnippetFile.canRender(marked))
        for (content in listOf("ends with CR\r", "\r", "crlf\r\nbody\r\n")) {
            val envelope = plainEnvelope(content = content)
            assertReads(envelope, GitPlainSnippetFile.render(envelope), content)
        }
        assertTrue(GitPlainSnippetFile.canRender(plainEnvelope(content = "x".repeat(1_095_903))))
        assertFalse(GitPlainSnippetFile.canRender(plainEnvelope(content = "x".repeat(1_095_904))))
        // The metadata counts too: the whole file must stay within what a reader takes.
        assertFalse(GitPlainSnippetFile.canRender(plainEnvelope(name = "n".repeat(8_000), content = "x".repeat(1_095_903))))
    }

    /**
     * A file a newer Snippets wrote (a later `sync` schema, or `sync` keys this build does
     * not know) is never read as a hand edit, so it is never rewritten downward.
     */
    @Test fun filesFromANewerFormatAreNeverReadAsHandEdits() {
        val text = GitPlainSnippetFile.render(plainEnvelope()).decodeToString()
        val line = text.lines().first { it.startsWith("sync: ") }
        val members = assertNotNull(CanonicalJson.parse(assertNotNull(Base64Url.decode(line.removePrefix("sync: ")))).objectOrNull)
        for (changed in listOf(
            members + ("schemaVersion" to JsonValue.of(SyncEnvelope.CURRENT_SCHEMA_VERSION + 1)),
            members + ("future" to JsonValue.of("value")),
        )) {
            val encoded = Base64Url.encode(CanonicalJson.encode(JsonValue.Object(changed)))
            val file = text.replace(line, "sync: $encoded").toByteArray()
            assertFailsWith<GitPlainSnippetFile.Failure.TooNew> { GitPlainSnippetFile.read(file, "snippets/greeting.md") }
        }
    }

    @Test fun frontMatterAsEditorsWriteItParses() {
        val obsidian = "\uFEFF---\nname: Sig\nkeyword: sig\ntags:\n  - work\n  - \"mail\"\nenabled: 1\npinned: 0\nstray line\n---\nBody\n"
        val (envelope, _) = GitPlainSnippetFile.read(obsidian.toByteArray(), "snippets/sig.md")
        assertEquals(listOf("work", "mail"), envelope.fields?.tags)
        assertEquals(true, envelope.fields?.isEnabled)
        assertEquals(false, envelope.fields?.isPinned)
        assertEquals("Body", envelope.plainSnippet?.content)

        // Broken front matter is a mistake, never a new snippet made of the whole file.
        val unclosed = "---\nname: Sig\nid: $snippetId\nBody\n"
        malformed(unclosed)
        assertEquals(snippetId, GitPlainSnippetFile.declaredId(unclosed.toByteArray(), "snippets/sig.md"))
        val crlf = unclosed.replace("\n", "\r\n")
        assertEquals(snippetId, GitPlainSnippetFile.declaredId(crlf.toByteArray(), "snippets/sig.md"), "CRLF files scan too")
        malformed("---\nenabled: maybe\n---\nx\n")
        malformed("---\n---\n" + "x".repeat(GitPlainSnippetFile.MAXIMUM_FILE_BYTES))

        // The first valid id wins; a later invalid or second id never replaces it.
        val twice = "---\nid: $snippetId\nid: nope\nid: 617a0003-0000-4000-8000-000000000003\n---\nx\n"
        assertEquals(snippetId, GitPlainSnippetFile.parse(twice.toByteArray()).id)
        for (closing in listOf("---\n", "")) {
            val nul = "---\nid: $snippetId\u0000x\n${closing}x\n".toByteArray()
            assertEquals(snippetId, GitPlainSnippetFile.declaredId(nul, "snippets/sig.md"), "Foundation stops reading at a NUL")
        }
    }

    /** Ill-formed UTF-8 is replaced piece by piece as Swift does it (measured with Swift 6.4): the result is hashed. */
    @Test fun illFormedTextIsReplacedAsSwiftReplacesIt() {
        for ((hex, scalars) in listOf(
            "eda080" to "fffd fffd fffd", "f0808041" to "fffd fffd fffd 41", "e28241" to "fffd 41", "f4908080" to "fffd fffd fffd fffd",
            "c080" to "fffd fffd", "f09f98" to "fffd", "e08080" to "fffd fffd fffd", "f888808080" to "fffd fffd fffd fffd fffd",
            "c3a9e282acf09f9982" to "e9 20ac 1f642", "ff41c3" to "fffd 41 fffd", "f48fbfbfed9fbfee8080" to "10ffff d7ff e000",
        )) {
            val text = assertNotNull(Bytes.fromHex(hex)).decodeUtf8Lossy()
            assertEquals(scalars, text.codePoints().toArray().joinToString(" ") { Integer.toHexString(it) }, hex)
        }
    }

    @Test fun fileNamesAreReadableAndStable() {
        assertEquals("hello-world-617a0002.md", GitPlainSnippetFile.fileName("Hello, World!", snippetId))
        // Apple writes `privet-mir`: it has ICU's transliteration. Paths are cosmetic.
        assertEquals("snippet-617a0002.md", GitPlainSnippetFile.fileName("Привет мир", snippetId))
        assertEquals("snippet-617a0002.md", GitPlainSnippetFile.fileName("🙂", snippetId))
        assertEquals(48, GitPlainSnippetFile.slug("a".repeat(80)).length)
        // Lowercasing is Swift's, scalar by scalar, whatever the default locale is.
        val previous = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale("tr"))
            assertEquals("title", GitPlainSnippetFile.slug("TITLE"))
        } finally {
            java.util.Locale.setDefault(previous)
        }
    }

    @Test fun onlyMarkdownNamesAreSnippetFiles() {
        for (name in listOf("a.md", "A.MD", ".md", "a.b.Md")) assertTrue(GitPlainSnippetFile.isSnippetFileName(name), name)
        for (name in listOf("a.md.bak", "a.markdown", "md", "a.md\u0301")) assertFalse(GitPlainSnippetFile.isSnippetFileName(name), name)
        assertTrue(GitPlainSnippetFile.isNamedFor("x-617a0002.md", snippetId))
        assertFalse(GitPlainSnippetFile.isNamedFor("x-617a0002-2.md", snippetId))
        assertFalse(GitPlainSnippetFile.isNamedFor("x617a0002.md", snippetId))
    }

    /** A file at the size limit made to be slow to read: every step must stay linear. */
    @Test fun hostileFrontMatterIsReadInLinearTime() {
        val size = 1_000_000
        for ((label, front) in listOf(
            "commas" to "tags: " + "a,".repeat(size / 2),
            "commas between wide letters" to "tags: " + "\u4e2d,".repeat(size / 4),
            "quotes" to "name: '" + "'".repeat(size) + "'",
            "combining marks" to "name: a" + "\u0301".repeat(size / 2),
            "tag items" to "tags:\n" + "- a\n".repeat(size / 4),
            "nesting" to "tags: " + "[".repeat(size),
            "no colon" to "\u4e2d".repeat(size / 3),
        )) {
            val file = "---\n$front\n---\nbody\n".toByteArray()
            val elapsed = measureTimeMillis { runCatching { GitPlainSnippetFile.parse(file) } }
            assertTrue(elapsed < 5_000, "$label took $elapsed ms")
        }
    }

    @Test fun theManifestNamesTheMode() {
        val plain = GitSyncManifest(UUID.randomUUID(), GitLibraryMode.PLAIN_TEXT)
        assertEquals(plain, GitSyncManifest.decode(plain.encoded()))
        assertTrue("snippets-plain-v1" in plain.encoded().decodeToString())
        val future = plain.encoded().decodeToString().replace("snippets-plain-v1", "snippets-plain-v9")
        assertEquals(
            GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA,
            assertFailsWith<GitSyncLayoutException> { GitSyncManifest.decode(future.toByteArray()) }.kind,
        )
    }
}
