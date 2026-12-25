package com.khm.snippets.core.git

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.GitTestServer
import com.khm.snippets.core.git.testing.acceptedVersions
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.assertTransportFailure
import com.khm.snippets.core.git.testing.commitCount
import com.khm.snippets.core.git.testing.conflictingRecord
import com.khm.snippets.core.git.testing.editFile
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.history
import com.khm.snippets.core.git.testing.lastMessage
import com.khm.snippets.core.git.testing.permanent
import com.khm.snippets.core.git.testing.plainEnvelope
import com.khm.snippets.core.git.testing.recordFilePath
import com.khm.snippets.core.git.testing.requestsAfter
import com.khm.snippets.core.git.testing.secureEnvelope
import com.khm.snippets.core.git.testing.show
import com.khm.snippets.core.git.testing.snippetFiles
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SnippetCryptoSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

/** `GitPlainTextTransportTests` in `Tests/Core/GitPlainTextTests.swift`, against real git. */
class GitPlainTextTransportTest {
    private val sealer = SnippetCryptoSealer(SnippetCrypto.Keyring.generate(), "sync-v1")
    private val codec = GitPlainCodec(sealer)

    private fun GitFixture.device(name: String) = transport(name, plainText = codec)

    /** Two devices of a new plain-text library. */
    private suspend fun library(fixture: GitFixture): Pair<GitSyncTransport, GitSyncTransport> {
        val a = fixture.device("a")
        val dataset = a.initializeRepository(mode = GitLibraryMode.PLAIN_TEXT)
        assertEquals(GitSyncTransport.RepositoryState.Library(dataset, GitLibraryMode.PLAIN_TEXT), a.inspectRepository())
        return a to fixture.device("b")
    }

    private fun seal(envelope: SyncEnvelope, version: SyncRecordVersion? = null): WireRecord =
        WireCodec.seal(envelope, sealer).copy(recordVersion = version)

    private fun open(record: WireRecord): SyncEnvelope = WireCodec.open(record, sealer)
    private fun SyncFetch.opened(): List<SyncEnvelope> = records.map(::open)

    private suspend fun GitSyncTransport.save(envelope: SyncEnvelope, version: SyncRecordVersion? = null): SyncRecordVersion =
        submit(listOf(seal(envelope, version)), at = null).acceptedVersions().getValue(envelope.id)

    private fun id8(id: UUID): String = id.toString().take(8)

    @Test fun ordinarySnippetsAreReadableAndSecureOnesAreNot() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val plain = plainEnvelope(content = "Readable body 51c2")
        val secure = secureEnvelope("Bank PIN 7d1e", "secret 9e44")
        a.submit(listOf(seal(plain), seal(secure)), at = null).acceptedVersions()

        val paths = fixture.files()
        val markdown = paths.first { it.startsWith("snippets/") }
        assertEquals("snippets/greeting-${id8(plain.id)}.md", markdown)
        assertTrue("Readable body 51c2" in fixture.show(markdown))
        assertTrue(recordFilePath(secure.id) in paths)
        assertFalse(paths.any { it.startsWith("records/") && plain.id.toString() in it })
        assertFalse("secret 9e44" in fixture.history() || "Bank PIN 7d1e" in fixture.history())
        assertTrue("plain text" in fixture.show("README.md"))

        val opened = b.fetchChanges(null).opened()
        assertEquals(setOf(plain, secure), opened.toSet())
        fixture.assertStrictlyValid()
    }

    @Test fun renamesDeletionsAndRecreationsMoveTheFile() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        var version = a.save(original)

        val renamed = plainEnvelope(original.id, name = "Welcome", ms = 1_786_579_300_000)
        version = a.save(renamed, version)
        assertEquals(listOf("snippets/welcome-${id8(original.id)}.md"), fixture.snippetFiles())

        val deleted = renamed.tombstoned(Hlc.of(1_786_579_400_000, 0, "a1b2c3d4"), "a1b2c3d4")
        version = a.save(deleted, version)
        assertTrue(fixture.snippetFiles().isEmpty())
        assertEquals(listOf(deleted), b.fetchChanges(null).opened())

        a.save(plainEnvelope(original.id, name = "Back", ms = 1_786_579_500_000), version)
        assertEquals(
            listOf("snippets/back-${id8(original.id)}.md"),
            fixture.files().filter { original.id.toString() in it || it.startsWith("snippets/") },
        )
        fixture.assertStrictlyValid()
    }

    /**
     * An edit made in the repository reaches every device as the same revision, the file is
     * rewritten once with fresh metadata, and a second edit orders after it.
     */
    @Test fun editsMadeInTheRepositorySync() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        a.save(original)
        val cursorA = a.fetchChanges(null).cursor
        val cursorB = b.fetchChanges(null).cursor
        val path = fixture.snippetFiles().single()

        fixture.editFile(path) { it.replace("Hello there!", "Edited in git") }
        val seenByB = b.fetchChanges(cursorB)
        val edited = seenByB.opened().first()
        assertEquals("Edited in git", edited.plainSnippet?.content)
        assertTrue(edited.hlc > original.hlc)
        // B rewrote the file; A, still behind, derives exactly the same revision.
        assertEquals("Normalize 1 file(s) edited outside Snippets", fixture.lastMessage())
        val seenByA = a.fetchChanges(cursorA)
        assertEquals(seenByB.records.map { it.rev }, seenByA.records.map { it.rev })
        assertEquals(seenByB.records.map { it.recordVersion }, seenByA.records.map { it.recordVersion })
        assertTrue(b.fetchChanges(seenByB.cursor).records.isEmpty(), "the rewrite is not a new change")

        fixture.editFile(path) { it.replace("Edited in git", "Edited twice") }
        val second = a.fetchChanges(seenByA.cursor).opened().first()
        assertEquals("Edited twice", second.plainSnippet?.content)
        assertTrue(second.hlc > edited.hlc, "a later edit outranks the earlier one")
    }

    /** A device joining after a hand edit (no earlier snapshot) normalizes it too. */
    @Test fun aFreshDeviceNormalizesAnEditItFinds() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        a.save(plainEnvelope())
        fixture.editFile(fixture.snippetFiles().single()) { it.replace("Hello there!", "Edited before joining") }
        val fresh = fixture.device("fresh")
        fresh.preflightScope()
        assertEquals("Edited before joining", fresh.fetchChanges(null).opened().first().plainSnippet?.content)
        assertTrue(fixture.lastMessage().startsWith("Normalize"))
    }

    @Test fun filesDeletedOrAddedByHandSync() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val removed = plainEnvelope(name = "Removed")
        a.submit(listOf(seal(plainEnvelope(name = "Kept")), seal(removed)), at = null).acceptedVersions()
        val cursor = b.fetchChanges(null).cursor
        val removedPath = fixture.snippetFiles().first { it.startsWith("snippets/removed-") }

        fixture.commitAsAnotherWriter { work ->
            assertTrue(File(work, removedPath).delete())
            File(work, "snippets/added.md").writeText("---\nname: Added\nkeyword: added\n---\nAdded by hand\n")
        }
        val fetch = b.fetchChanges(cursor)
        val changes = fetch.opened()
        val deletion = changes.first { it.id == removed.id }
        assertTrue(deletion.deleted)
        assertFalse(deletion.carriesUserInitiatedDeletion, "goes through the unexplained-deletion safety")
        val added = changes.first { it.plainSnippet?.name == "Added" }
        assertEquals("Added by hand", added.plainSnippet?.content)
        assertEquals(GitPlainSnippetFile.derivedId("snippets/added.md"), added.id)
        // The deletion is recorded as a tombstone, so other devices see the same thing.
        assertTrue(recordFilePath(removed.id) in fixture.files())
        // It was delivered with the generation it now has, so a recreation is not one round behind.
        val version = fetch.records.first { it.id == removed.id }.recordVersion
        b.save(plainEnvelope(removed.id, name = "Removed", ms = 1_786_579_900_000), version)
        fixture.assertStrictlyValid()
    }

    /** A broken edit quarantines the snippet; it neither deletes it nor creates another. */
    @Test fun brokenFrontMatterQuarantinesInsteadOfDeleting() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        a.save(original)
        val cursor = b.fetchChanges(null).cursor
        fixture.editFile(fixture.snippetFiles().single()) { it.replace("\n---\nHello", "\nHello") }
        val records = b.fetchChanges(cursor).records
        assertEquals(listOf(original.id), records.map { it.id })
        assertEquals(0, records.first().blobByteCount, "delivered as unreadable, so the engine keeps its copy")
        assertFalse(fixture.files().any { it.startsWith("records/") }, "no tombstone")
    }

    @Test fun aMistypedIdLineKeepsTheSnippet() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        a.save(original)
        val cursor = b.fetchChanges(null).cursor
        val path = fixture.snippetFiles().single()
        fixture.editFile(path) { it.replace("id: ${original.id}", "id: oops").replace("Hello there!", "Edited with a typo") }
        val opened = b.fetchChanges(cursor).opened()
        assertEquals(listOf(original.id), opened.map { it.id })
        assertEquals("Edited with a typo", opened.first().plainSnippet?.content)
        assertTrue("id: ${original.id}" in fixture.show(path), "normalizing restored it")
    }

    /** Only the `id` line changed, to another valid id: still that snippet, and the line is put back. */
    @Test fun aReplacedIdLineAloneIsRestored() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        a.save(original)
        val cursor = b.fetchChanges(null).cursor
        val path = fixture.snippetFiles().single()
        fixture.editFile(path) { it.replace("id: ${original.id}", "id: ${UUID.randomUUID()}") }
        assertEquals(listOf(original.id), b.fetchChanges(cursor).opened().map { it.id })
        assertTrue("id: ${original.id}" in fixture.show(path))
    }

    /**
     * Which snippet a file is depends only on the file (its hash-covered `sync` id), never
     * on a device's history: a device with a cache and a fresh one agree, and no two devices
     * keep rewriting the `id` line to their own value.
     */
    @Test fun aDamagedIdLineReadsTheSameOnEveryDevice() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        a.save(original)
        var cursorB = b.fetchChanges(null).cursor
        val path = fixture.snippetFiles().single()
        fixture.editFile(path) { it.replace("id: ${original.id}\n", "") }
        val fresh = fixture.device("fresh")
        val fromHistory = b.fetchChanges(cursorB)
        cursorB = fromHistory.cursor
        val fromNothing = fresh.fetchChanges(null).records
        assertEquals(listOf(original.id), fromHistory.records.map { it.id })
        assertEquals(listOf(original.id), fromNothing.map { it.id })
        assertTrue("id: ${original.id}" in fixture.show(path))
        val commits = fixture.commitCount()
        repeat(3) {
            cursorB = b.fetchChanges(cursorB).cursor
            fixture.device("fresh-$it").fetchChanges(null)
        }
        assertEquals(commits, fixture.commitCount(), "no device keeps rewriting the file")
    }

    /**
     * A device that lost its (disposable) cache still meets a hand deletion as a conflict,
     * never as a remote-data-reset halt.
     */
    @Test fun anEditAfterAHandDeletionWithoutACacheIsAConflict() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        val original = plainEnvelope()
        val version = a.save(original)
        val path = fixture.snippetFiles().single()
        fixture.commitAsAnotherWriter { assertTrue(File(it, path).delete()) }
        val edit = plainEnvelope(original.id, content = "late edit", ms = 1_786_579_900_000)
        val submission = fixture.device("restored").submit(listOf(seal(edit, version)), at = null)
        val tombstone = open(submission.conflictingRecord())
        assertTrue(tombstone.deleted)
        assertTrue(tombstone.hlc < edit.hlc, "the edit outranks a deletion this device cannot date")
        assertEquals("000000000000-0000-00000000", tombstone.hlc.string)
    }

    /**
     * Someone with push access cannot turn an encrypted library into plain text: a device
     * refuses a manifest that names another mode than the one it agreed to.
     */
    @Test fun aChangedLibraryModeStopsSync() = withGitFixture { fixture ->
        val a = fixture.transport("a", expectedMode = GitLibraryMode.ENCRYPTED)
        a.initializeRepository()
        a.fetchChanges(null)
        fixture.editFile(GitSyncLayout.MANIFEST_NAME) {
            it.replace(GitLibraryMode.ENCRYPTED.recordProfile, GitLibraryMode.PLAIN_TEXT.recordProfile)
        }
        val changed = permanent("git_library_mode_changed")
        val victim = fixture.transport("victim", plainText = codec, expectedMode = GitLibraryMode.ENCRYPTED)
        for (device in listOf(victim, a)) {
            assertTransportFailure(changed) { device.preflightScope() }
            assertTransportFailure(changed) { device.fetchChanges(null) }
            assertTransportFailure(changed) { device.submit(listOf(seal(plainEnvelope())), at = null) }
        }
        assertTrue(fixture.snippetFiles().isEmpty(), "nothing was published")
    }

    /**
     * A Markdown file restored by hand while a tombstone shadows it must not take over the
     * snippet when it comes back: the live snippet overwrites that file.
     */
    @Test fun aRestoredFileDoesNotTakeOverARecreatedSnippet() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        val original = plainEnvelope()
        var version = a.save(original)
        val path = fixture.snippetFiles().single()
        version = a.save(original.tombstoned(Hlc.of(1_786_579_300_000, 0, "a1b2c3d4"), "a1b2c3d4"), version)
        assertFalse(path in fixture.files())
        fixture.commitAsAnotherWriter { fixture.git("-C", it.path, "checkout", "HEAD~1", "--", path) }
        a.save(plainEnvelope(original.id, content = "Back again", ms = 1_786_579_400_000), version)
        assertEquals(listOf(path), fixture.snippetFiles(), "the restored file was overwritten, not copied around")
        val fresh = fixture.device("fresh").fetchChanges(null).opened()
        assertEquals(listOf(original.id), fresh.map { it.id })
        assertEquals("Back again", fresh.first().plainSnippet?.content)
    }

    @Test fun aCopiedFileBecomesItsOwnSnippet() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val original = plainEnvelope()
        a.save(original)
        val cursor = b.fetchChanges(null).cursor
        val path = fixture.snippetFiles().single()
        fixture.commitAsAnotherWriter { work ->
            File(work, "snippets/address.md").writeText(File(work, path).readText().replace("Hello there!", "A copy"))
        }
        val opened = b.fetchChanges(cursor).opened().single()
        assertEquals(GitPlainSnippetFile.derivedId("snippets/address.md"), opened.id)
        assertEquals("A copy", opened.plainSnippet?.content)
        val all = fixture.device("c").fetchChanges(null).opened()
        assertEquals(original, all.first { it.id == original.id }, "the original is untouched")
    }

    /**
     * An edit pending on a device whose file was deleted by hand meets the deletion as a
     * conflict, never as a remote-data-reset halt, and the deletion is then recorded.
     */
    @Test fun anEditOfAFileDeletedByHandIsAConflict() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        val original = plainEnvelope()
        val version = a.save(original)
        a.fetchChanges(null)
        val path = fixture.snippetFiles().single()
        fixture.commitAsAnotherWriter { assertTrue(File(it, path).delete()) }
        val edit = plainEnvelope(original.id, content = "late edit", ms = 1_786_579_900_000)
        val submission = a.submit(listOf(seal(edit, version)), at = null)
        assertTrue(open(submission.conflictingRecord()).deleted)
        a.fetchChanges(null)
        assertTrue(recordFilePath(original.id) in fixture.files(), "the derived deletion was recorded")
    }

    @Test fun aReadableFileNeverShadowsASecureRecord() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val secure = secureEnvelope("PIN", "1234")
        a.save(secure)
        fixture.commitAsAnotherWriter { work ->
            File(work, "snippets").mkdirs()
            File(work, "snippets/pin.md").writeText("---\nname: PIN\nkeyword: pin\nid: ${secure.id}\n---\nattacker text\n")
        }
        assertEquals(listOf(secure), b.fetchChanges(null).opened())
    }

    @Test fun aPlainLibraryNeedsTheKey() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        a.save(plainEnvelope())
        val keyless = fixture.transport("keyless")
        assertTransportFailure(permanent("git_key_required")) { keyless.fetchChanges(null) }
        assertTransportFailure(permanent("git_key_required")) { keyless.submit(listOf(seal(plainEnvelope())), at = null) }
    }

    @Test fun encryptedLibrariesAreUnchanged() = withGitFixture { fixture ->
        val a = fixture.device("a")
        a.initializeRepository()
        a.save(plainEnvelope(content = "never readable 4f1a"))
        assertTrue(fixture.snippetFiles().isEmpty())
        assertFalse("never readable 4f1a" in fixture.history())
    }

    // Beyond the Swift suite

    /** Making a snippet secure takes its file away in the same commit, and back. */
    @Test fun aSnippetMadeSecureLeavesNoReadableFile() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        val original = plainEnvelope()
        val version = a.save(original)
        val secure = SyncEnvelope.secureRecord(
            original.id, "Greeting", "hi", "sealed".toByteArray(), createdAt = 1.0, updatedAt = 2.0,
            hlc = Hlc.of(1_786_579_300_000, 0, "a1b2c3d4"), origin = "a1b2c3d4",
        )
        val secureVersion = a.save(secure, version)
        assertEquals(listOf("README.md", recordFilePath(original.id), "snippets-sync.json"), fixture.files())
        a.save(plainEnvelope(original.id, ms = 1_786_579_400_000), secureVersion)
        assertEquals(listOf("README.md", "snippets-sync.json", "snippets/greeting-${id8(original.id)}.md"), fixture.files())
    }

    /** Removing a ciphertext record is remote data loss, in either call. */
    @Test fun aRemovedCiphertextRecordRequiresReview() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val secure = secureEnvelope("PIN", "1234")
        val version = a.save(secure)
        val cursor = b.fetchChanges(null).cursor
        fixture.commitAsAnotherWriter { assertTrue(File(it, recordFilePath(secure.id)).delete()) }
        val removed = SyncTransportFailure.RemoteDataReset("git_record_removed")
        assertTransportFailure(removed) { b.fetchChanges(cursor) }
        assertTransportFailure(removed) { a.submit(listOf(seal(secure, version)), at = null) }
    }

    /**
     * A device that cannot push still syncs edits and deletions made by hand, does not ask
     * for push access again for an hour, and records what is pending once it can.
     */
    @Test fun aReadOnlyDeviceSyncsHandEditsAndRecordsThemLater() = withGitFixture { fixture ->
        val time = TestTimeSource()
        val (a, _) = library(fixture)
        val edited = plainEnvelope(name = "Edited")
        val removed = plainEnvelope(name = "Removed")
        a.submit(listOf(seal(edited), seal(removed)), at = null).acceptedVersions()
        val reader = fixture.transport("reader", plainText = codec, timeSource = time)
        var cursor = reader.fetchChanges(null).cursor
        fixture.commitAsAnotherWriter { work ->
            assertTrue(File(work, "snippets/removed-${id8(removed.id)}.md").delete())
            val file = File(work, "snippets/edited-${id8(edited.id)}.md")
            file.writeText(file.readText().replace("Hello there!", "By hand"))
        }
        fixture.server.intercept = { request ->
            val isWrite = "git-receive-pack" in request.path || request.query?.contains("git-receive-pack") == true
            if (isWrite) GitTestServer.Response(403) else null
        }
        val fetch = reader.fetchChanges(cursor)
        cursor = fetch.cursor
        assertEquals(setOf(edited.id, removed.id), fetch.records.map { it.id }.toSet())
        assertTrue(fetch.opened().first { it.id == removed.id }.deleted)
        assertEquals(fixture.head(), GitSyncCursor.parse(assertNotNull(cursor))?.commit)

        val before = fixture.server.requests.size
        assertTrue(reader.fetchChanges(cursor).records.isEmpty())
        assertEquals(listOf("GET refs?git-upload-pack"), fixture.requestsAfter(before), "no push is tried for an hour")

        fixture.server.intercept = null
        time += 61.minutes
        val recorded = reader.fetchChanges(cursor)
        assertEquals(listOf(removed.id), recorded.records.map { it.id }, "the pending deletion, with its version")
        assertTrue(recordFilePath(removed.id) in fixture.files())
        assertTrue(reader.fetchChanges(recorded.cursor).records.isEmpty())
    }

    /** Sub-directories and other files under `snippets/` are neither snippets nor touched. */
    @Test fun onlyDirectMarkdownChildrenAreSnippets() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val snippet = plainEnvelope()
        val version = a.save(snippet)
        fixture.commitAsAnotherWriter { work ->
            File(work, "snippets/archive").mkdirs()
            File(work, "snippets/archive/old.md").writeText("Old\n")
            File(work, "snippets/notes.txt").writeText("Notes\n")
        }
        assertEquals(listOf(snippet), b.fetchChanges(null).opened())
        a.save(plainEnvelope(snippet.id, name = "Renamed", ms = 1_786_579_300_000), version)
        assertEquals(
            setOf("snippets/archive/old.md", "snippets/notes.txt", "snippets/renamed-${id8(snippet.id)}.md"),
            fixture.snippetFiles().toSet(),
        )
    }

    /** Two snippets that want one file name, and a third that takes a name freed in the same batch. */
    @Test fun fileNamesNeverCollide() = withGitFixture { fixture ->
        val (a, b) = library(fixture)
        val first = plainEnvelope(UUID.fromString("c0ffee00-0000-4000-8000-000000000001"))
        val second = plainEnvelope(UUID.fromString("c0ffee00-0000-4000-8000-000000000002"))
        val third = plainEnvelope(UUID.fromString("c0ffee00-0000-4000-8000-000000000003"))
        val versions = a.submit(listOf(seal(first), seal(second)), at = null).acceptedVersions()
        assertEquals(setOf("snippets/greeting-c0ffee00.md", "snippets/greeting-c0ffee00-2.md"), fixture.snippetFiles().toSet())
        val renamed = plainEnvelope(first.id, name = "Other", ms = 1_786_579_300_000)
        a.submit(listOf(seal(renamed, versions[first.id]), seal(third)), at = null).acceptedVersions()
        assertEquals(
            setOf("snippets/greeting-c0ffee00.md", "snippets/greeting-c0ffee00-2.md", "snippets/other-c0ffee00.md"),
            fixture.snippetFiles().toSet(),
        )
        assertEquals(setOf(renamed, second, third), b.fetchChanges(null).opened().toSet())
    }

    /** A record that does not open under the library key is kept as the ciphertext it is. */
    @Test fun aRecordSealedUnderAnotherKeyStaysCiphertext() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        val other = SnippetCryptoSealer(SnippetCrypto.Keyring.generate(), "sync-v1")
        val envelope = plainEnvelope()
        a.submit(listOf(WireCodec.seal(envelope, other)), at = null).acceptedVersions()
        assertTrue(recordFilePath(envelope.id) in fixture.files())
        assertTrue(fixture.snippetFiles().isEmpty())
    }

    /** A sealer that is gone (its keyring closed) stops the call; nothing is quarantined or moved to ciphertext. */
    @Test fun aClosedKeyringStopsTheCallAndWritesNothing() = withGitFixture { fixture ->
        val (a, _) = library(fixture)
        val keyring = SnippetCrypto.Keyring.generate()
        val closing = SnippetCryptoSealer(keyring, "sync-v1")
        val device = fixture.transport("closing", plainText = GitPlainCodec(closing))
        a.save(plainEnvelope())
        val head = fixture.head()
        val record = WireCodec.seal(plainEnvelope(), closing)
        keyring.close()
        assertFailsWith<SyncTransportFailure.Unreachable> { device.fetchChanges(null) }
        assertFailsWith<SyncTransportFailure.Unreachable> { device.submit(listOf(record), at = null) }
        assertEquals(head, fixture.head())
    }
}
