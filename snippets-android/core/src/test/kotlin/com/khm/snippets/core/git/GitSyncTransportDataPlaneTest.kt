package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.GitTestServer
import com.khm.snippets.core.git.testing.acceptedVersions
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.assertTransportFailure
import com.khm.snippets.core.git.testing.authenticationRequired
import com.khm.snippets.core.git.testing.commitCount
import com.khm.snippets.core.git.testing.conflictingRecord
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.permanent
import com.khm.snippets.core.git.testing.recordFile
import com.khm.snippets.core.git.testing.recordFilePath
import com.khm.snippets.core.git.testing.requestsAfter
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.git.testing.wireRecord
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * The data plane of an encrypted library against real git: the "Data plane" part of
 * `GitSyncTransportTests` (`Tests/Core/GitSyncTransportTests.swift`), and what the
 * Kotlin transport adds (cancellation, concurrent callers).
 */
class GitSyncTransportDataPlaneTest {
    private fun edited(record: WireRecord, rev: String, body: String, version: com.khm.snippets.core.sync.transport.SyncRecordVersion?) =
        record.copy(rev = rev, blob = body.toByteArray(), recordVersion = version)

    @Test fun submittedRecordsReachAnotherDevice() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        val first = wireRecord("r1", "one")
        val second = wireRecord("r1", "two", deleted = true)
        val versions = a.submit(listOf(first, second), at = null).acceptedVersions()
        assertEquals(2, versions.size)

        val b = fixture.transport("b")
        val fetch = b.fetchChanges(null)
        assertTrue(fetch.isFullResync)
        assertFalse(fetch.hasMore)
        assertFalse(fetch.replacesPriorPages)
        assertEquals(setOf(first.id, second.id), fetch.records.map { it.id }.toSet())
        for (fetched in fetch.records) {
            val original = if (fetched.id == first.id) first else second
            assertEquals(original.copy(recordVersion = versions[fetched.id]), fetched)
        }
        val preflight = b.preflightScope()
        assertEquals(preflight.identity, fetch.accountIdentity)
        assertEquals(preflight.datasetIdentity, fetch.datasetIdentity)

        val again = b.fetchChanges(fetch.cursor)
        assertTrue(again.records.isEmpty())
        assertEquals(fetch.cursor, again.cursor)
        assertFalse(again.isFullResync)

        assertEquals(2, fixture.commitCount())
        assertEquals("Snippets Sync <sync@snippets.invalid>|Sync 2 records", fixture.bareGit("log", "-1", "--format=%an <%ae>|%s", "main"))
        fixture.assertStrictlyValid()
    }

    @Test fun recordCasRejectsStaleBlindAndOrphanedWrites() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val b = fixture.transport("b")
        a.initializeRepository()
        val original = wireRecord("r1", "v1")
        val v1 = a.submit(listOf(original), at = null).acceptedVersions().getValue(original.id)

        b.fetchChanges(null)
        val v2 = b.submit(listOf(edited(original, "r2", "v2", v1)), at = null).acceptedVersions().getValue(original.id)
        assertNotEquals(v1, v2)

        // Stale: built on v1, the branch now holds v2.
        val remote = a.submit(listOf(original.copy(rev = "r3", recordVersion = v1)), at = null).conflictingRecord()
        assertEquals("r2", remote.rev)
        assertEquals(v2, remote.recordVersion)

        // Blind create of an existing id.
        val existing = a.submit(listOf(original.copy(rev = "r3", recordVersion = null)), at = null).conflictingRecord()
        assertEquals(v2, existing.recordVersion)

        // An update whose generation exists nowhere: tombstones are saves, so the file was
        // removed by hand. That is remote data loss for review, not a conflict loop.
        assertTransportFailure(SyncTransportFailure.RemoteDataReset("git_record_removed")) {
            a.submit(listOf(wireRecord("r1", "orphan", version = v1)), at = null)
        }

        // The same id twice in one batch behaves like two sequential writes.
        val twice = wireRecord("x1", "x")
        val pair = a.submit(listOf(twice, twice.copy(rev = "x2")), at = null)
        assertIs<SyncSubmitOutcome.Accepted>(pair.results[0].outcome)
        assertEquals("x1", pair.conflictingRecord(1).rev)
        val third = wireRecord("y1", "y")
        val chained = GitRecordFile.version(GitObjectId.hash(GitObjectType.BLOB, GitRecordFile.encode(third)))
        a.submit(listOf(third, third.copy(rev = "y2", recordVersion = chained)), at = null).also {
            assertTrue(it.results.all { result -> result.outcome is SyncSubmitOutcome.Accepted })
        }
        assertEquals("y2", b.fetchChanges(null).records.single { it.id == third.id }.rev)
    }

    @Test fun identicalReuploadIsAcceptedWithoutACommit() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val value = wireRecord("r1", "same")
        val first = a.submit(listOf(value), at = null)
        val version = first.acceptedVersions().getValue(value.id)
        val again = a.submit(listOf(value.copy(recordVersion = version)), at = null)
        assertEquals(version, again.acceptedVersions()[value.id])
        assertEquals(first.cursor, again.cursor)
        assertEquals(2, fixture.commitCount())
    }

    @Test fun deltaFetchReturnsExactlyTheChangedRecordsAcrossManyCommits() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val b = fixture.transport("b")
        a.initializeRepository()
        val batch = (0 until 30).map { wireRecord("r1", "body $it") }
        val versions = a.submit(batch, at = null).acceptedVersions()
        val snapshot = b.fetchChanges(null)
        assertEquals(30, snapshot.records.size)

        val expected = HashMap<UUID, String>()
        for (index in listOf(3, 7, 19)) {
            val edit = edited(batch[index], "r2-$index", "edited $index", versions[batch[index].id])
            a.submit(listOf(edit), at = null).acceptedVersions()
            expected[edit.id] = edit.rev
        }
        val created = wireRecord("new", "new")
        a.submit(listOf(created), at = null).acceptedVersions()
        expected[created.id] = "new"

        val delta = b.fetchChanges(snapshot.cursor)
        assertFalse(delta.isFullResync)
        assertEquals(expected, delta.records.associate { it.id to it.rev })
        // The older cursor still works: its snapshot was kept beside the head.
        val repeated = b.fetchChanges(snapshot.cursor)
        assertFalse(repeated.isFullResync)
        assertEquals(delta.records, repeated.records)
    }

    @Test fun lostPushRaceRebasesOntoTheNewHeadAndPreservesForeignFiles() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        fixture.server.beforeNextReceivePack {
            fixture.commitAsAnotherWriter { File(it, "NOTES.md").writeText("hello\n") }
        }
        val value = wireRecord("r1", "raced")
        val before = fixture.server.requests.size
        a.submit(listOf(value), at = null).acceptedVersions()

        // Rejected push, re-discovery, download of only the new head, successful push.
        assertEquals(
            listOf(
                "GET refs?git-upload-pack", "GET refs?git-receive-pack", "POST git-receive-pack",
                "GET refs?git-receive-pack", "POST git-upload-pack", "POST git-receive-pack",
            ),
            fixture.requestsAfter(before),
        )
        assertEquals(listOf("NOTES.md", "README.md", recordFilePath(value.id), "snippets-sync.json"), fixture.files().sorted())
        fixture.assertStrictlyValid()
    }

    /** Whatever else is in the tree survives every commit: modes, links, submodules, names that are not text. */
    @Test fun entriesThisClientDoesNotOwnAreKeptByteForByte() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val blob = fixture.bareGit("hash-object", "-w", "--stdin", input = "#!/bin/sh\n".toByteArray())
        val submodule = fixture.head().hex
        val nested = fixture.bareGitBytes("mktree", "-z", input = "100755 blob $blob\trun.sh\u0000".toByteArray()).decodeToString().trim()
        val records = fixture.bareGitBytes(
            "mktree", "-z", input = "100644 blob $blob\tREADME\u0000040000 tree $nested\tzz\u0000".toByteArray(),
        ).decodeToString().trim()
        val present = fixture.bareGitBytes("ls-tree", "-z", "main")
        val odd = ("100755 blob $blob\ta b\u0000120000 blob $blob\tlink\u0000160000 commit $submodule\tsub\u0000" +
            "040000 tree $records\trecords\u0000100644 blob $blob\t").toByteArray() + byteArrayOf(0x66, 0xff.toByte(), 0x6f, 0)
        val root = fixture.bareGitBytes("mktree", "-z", input = present + odd).decodeToString().trim()
        val commit = fixture.bareGit("commit-tree", root, "-p", "main", "-m", "odd entries")
        fixture.bareGit("update-ref", "refs/heads/main", commit)

        fun foreign(): List<String> = fixture.bareGitBytes("ls-tree", "-r", "-t", "-z", "main").toString(Charsets.ISO_8859_1)
            .split('\u0000').filter { "blob $blob" in it || "commit" in it || nested in it }
        val before = foreign()
        assertEquals(7, before.size)
        val value = wireRecord("r1", "x")
        a.submit(listOf(value), at = null).acceptedVersions()
        a.writeFiles(mapOf("keys/x.json" to ByteArray(1)), "x")
        assertEquals(before, foreign())
        assertEquals(listOf(value.id), fixture.transport("b").fetchChanges(null).records.map { it.id })
    }

    @Test fun recordChangedDuringRaceIsReportedAsConflictOnRetry() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val created = wireRecord("r1", "v1")
        val value = created.copy(recordVersion = a.submit(listOf(created), at = null).acceptedVersions()[created.id])

        val external = value.copy(rev = "external", blob = "from another device".toByteArray())
        fixture.server.beforeNextReceivePack {
            fixture.commitAsAnotherWriter { recordFile(it, external.id).writeBytes(GitRecordFile.encode(external)) }
        }
        val submission = a.submit(listOf(value.copy(rev = "r2", blob = "v2".toByteArray())), at = null)
        assertEquals("external", submission.conflictingRecord().rev)
    }

    @Test fun rejectionThatDoesNotMoveTheBranchIsPermanent() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        refusePushes(fixture)
        val before = fixture.server.requests.size
        assertTransportFailure(permanent("git_push_rejected")) { a.submit(listOf(wireRecord("r1", "x")), at = null) }
        assertEquals(1, fixture.requestsAfter(before).count { it == "POST git-receive-pack" }, "a refusal is not retried")
    }

    /** Five lost races in a row are reported as a rate limit, not as a refusal. */
    @Test fun aBranchThatKeepsMovingIsTriedFiveTimes() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val pushes = AtomicInteger()
        fixture.server.intercept = { request ->
            if (request.method == "POST" && request.path.endsWith("/git-receive-pack")) {
                val number = pushes.incrementAndGet()
                fixture.commitAsAnotherWriter { File(it, "NOTES.md").writeText("$number\n") }
            }
            null
        }
        assertTransportFailure(SyncTransportFailure.Rejected(SyncRejection.RateLimited(5.0))) {
            a.submit(listOf(wireRecord("r1", "x")), at = null)
        }
        assertEquals(GitSyncTransport.MAXIMUM_PUSH_ATTEMPTS, pushes.get())
    }

    @Test fun tombstoneIsARecordSave() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val b = fixture.transport("b")
        a.initializeRepository()
        val value = wireRecord("r1", "alive")
        val version = a.submit(listOf(value), at = null).acceptedVersions()[value.id]
        val cursor = b.fetchChanges(null).cursor

        val tombstone = WireRecord(value.id, "r2", true, "sealed tombstone".toByteArray(), version)
        a.submit(listOf(tombstone), at = null).acceptedVersions()
        val delta = b.fetchChanges(cursor)
        assertEquals(listOf(true), delta.records.map { it.deleted })
        assertTrue(recordFilePath(value.id) in fixture.files(), "the record file stays")
    }

    @Test fun missingCacheFallsBackToAFullSnapshot() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        a.submit(listOf(wireRecord("r1", "x"), wireRecord("r1", "y")), at = null).acceptedVersions()
        val cursor = fixture.transport("b").fetchChanges(null).cursor
        a.submit(listOf(wireRecord("r1", "z")), at = null).acceptedVersions()

        assertTrue(fixture.cacheDirectory("b").deleteRecursively())
        val fetch = fixture.transport("b").fetchChanges(cursor)
        assertTrue(fetch.isFullResync)
        assertTrue(fetch.replacesPriorPages)
        assertEquals(3, fetch.records.size)
    }

    private fun corrupt(cache: File) {
        val objects = File(cache, "objects").walk().filter { it.isFile }.toList()
        assertTrue(objects.isNotEmpty())
        for (file in objects) file.writeText("garbage")
    }

    @Test fun corruptCachedObjectIsRefetched() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        a.submit(listOf(wireRecord("r1", "x")), at = null).acceptedVersions()
        val cursor = fixture.transport("b").fetchChanges(null).cursor
        corrupt(fixture.cacheDirectory("b"))
        a.submit(listOf(wireRecord("r1", "y")), at = null).acceptedVersions()
        val fetch = fixture.transport("b").fetchChanges(cursor)
        assertTrue(fetch.isFullResync)
        assertEquals(2, fetch.records.size)
    }

    /** A cache damaged under a running transport, in every operation that reads it. */
    @Test fun aCacheDamagedWhileInUseHeals() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository(files = mapOf("keys/x.json" to "x".toByteArray()))
        val value = wireRecord("r1", "x")
        val version = a.submit(listOf(value), at = null).acceptedVersions()[value.id]
        // Only blobs: the trees still say what must be there.
        fun damageBlobs() = File(fixture.cacheDirectory("a"), "objects").walk().filter { it.isFile }
            .filter { it.readBytes().decodeToString().startsWith("blob") }.forEach { it.writeText("garbage") }
        damageBlobs()
        assertContentEquals("x".toByteArray(), a.readFile("keys/x.json"))
        damageBlobs()
        assertEquals(1, a.fetchChanges(null).records.size)
        damageBlobs()
        assertEquals("r1", a.submit(listOf(value.copy(rev = "r2")), at = null).conflictingRecord().rev)
        damageBlobs()
        a.submit(listOf(value.copy(rev = "r2", recordVersion = version)), at = null).acceptedVersions()
        assertEquals(listOf("r2"), a.fetchChanges(null).records.map { it.rev })
    }

    @Test fun manualRevertIsDeliveredEvenThoughItsBlobIsOnlyInHistory() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val b = fixture.transport("b")
        a.initializeRepository()
        val value = wireRecord("r1", "v1")
        val v1 = a.submit(listOf(value), at = null).acceptedVersions()[value.id]
        b.fetchChanges(null)
        a.submit(listOf(edited(value, "r2", "v2", v1)), at = null).acceptedVersions()
        val cursor = b.fetchChanges(null).cursor

        fixture.commitAsAnotherWriter { fixture.git("-C", it.path, "revert", "--no-edit", "--no-commit", "HEAD") }
        val delta = b.fetchChanges(cursor)
        assertEquals(listOf("r1"), delta.records.map { it.rev })
        assertEquals(v1, delta.records.first().recordVersion)
    }

    @Test fun removedRecordFileRequiresReview() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val b = fixture.transport("b")
        a.initializeRepository()
        val value = wireRecord("r1", "x")
        a.submit(listOf(value, wireRecord("r1", "y")), at = null).acceptedVersions()
        val cursor = b.fetchChanges(null).cursor
        fixture.commitAsAnotherWriter { assertTrue(recordFile(it, value.id).delete()) }
        assertTransportFailure(SyncTransportFailure.RemoteDataReset("git_record_removed")) { b.fetchChanges(cursor) }
    }

    @Test fun replacedManifestIsARemoteResetUntilReviewed() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        a.submit(listOf(wireRecord("r1", "x")), at = null).acceptedVersions()
        val before = a.preflightScope()

        fixture.commitAsAnotherWriter { File(it, GitSyncLayout.MANIFEST_NAME).writeBytes(GitSyncManifest(UUID.randomUUID()).encoded()) }
        val after = a.preflightScope()
        assertEquals(before.identity, after.identity)
        assertNotEquals(before.datasetIdentity, after.datasetIdentity)
        val reset = SyncTransportFailure.RemoteDataReset("dataset_reset")
        assertTransportFailure(reset) { a.fetchChanges(null) }
        assertTransportFailure(reset) { a.submit(listOf(wireRecord("r1", "y")), at = null) }
        assertTransportFailure(reset) { a.resetAfterRemoteDataResetReview(before.identity, before.datasetIdentity) }
        assertTransportFailure(SyncTransportFailure.AccountChanged()) {
            a.resetAfterRemoteDataResetReview(SyncAccountIdentity(byteArrayOf(1)), after.datasetIdentity)
        }
        a.resetAfterRemoteDataResetReview(after.identity, after.datasetIdentity)
        val fetch = a.fetchChanges(null)
        assertEquals(after.datasetIdentity, fetch.datasetIdentity)
        assertEquals(1, fetch.records.size)
    }

    @Test fun manifestFromANewerSchemaStopsSync() = withGitFixture { fixture ->
        fixture.transport("a").initializeRepository()
        fixture.commitAsAnotherWriter { work ->
            File(work, GitSyncLayout.MANIFEST_NAME).writeText(
                """{"datasetID":"${UUID.randomUUID()}","format":"snippets-git-sync","recordProfile":"snippets-wire-v2","schemaVersion":2}""",
            )
        }
        assertTransportFailure(permanent("git_sync_schema_unsupported")) { fixture.transport("b").preflightScope() }
        assertTransportFailure(permanent("git_sync_schema_unsupported")) { fixture.transport("c").inspectRepository() }
    }

    @Test fun anEmptyBatchIsRejectedBeforeAnyRequest() = withGitFixture { fixture ->
        val a = fixture.transport()
        assertTransportFailure(permanent("invalid_batch_size")) { a.submit(emptyList(), at = null) }
        assertTrue(fixture.server.requests.isEmpty())
    }

    /**
     * The engine offers everything pending in one call; the transport splits it into
     * bounded commits instead of refusing it.
     */
    @Test fun largeBatchesAreSplitIntoBoundedCommits() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        val batch = (0 until 120).map { wireRecord("r1", "body $it") }
        val submission = a.submit(batch, at = null)
        assertEquals(batch.map { it.id }, submission.results.map { it.id })
        assertEquals(120, submission.acceptedVersions().size)
        assertEquals(4, fixture.commitCount(), "creation + 50 + 50 + 20")
        assertEquals(fixture.head(), GitSyncCursor.parse(assertNotNull(submission.cursor))?.commit)
        assertEquals(120, fixture.transport("b").fetchChanges(null).records.size)
    }

    /** 30 records of 850,000 bytes: 24 MiB holds 29 of them. */
    @Test fun aBatchOfLargeRecordsIsSplitByItsSize() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        val batch = (0 until 30).map { WireRecord(UUID.randomUUID(), "r", false, Random.nextBytes(850_000)) }
        assertEquals(30, a.submit(batch, at = null).acceptedVersions().size)
        assertEquals(3, fixture.commitCount())
    }

    @Test fun anOversizedRecordIsRefusedAloneAndTheRestSync() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val tooLarge = SyncSubmitOutcome.Rejected(SyncRejection.Permanent("record_too_large"))
        val largest = WireRecord(UUID.randomUUID(), "r", false, ByteArray(GitRecordFile.MAXIMUM_BLOB_BYTES))
        val huge = WireRecord(UUID.randomUUID(), "r", false, ByteArray(GitRecordFile.MAXIMUM_BLOB_BYTES + 1))
        val small = wireRecord("r", "small")
        val batch = listOf(huge, small, wireRecord("", "no rev"), wireRecord("é".repeat(129), "long rev"), largest)
        val outcomes = a.submit(batch, at = null).results.map { it.outcome }
        assertEquals(listOf(tooLarge, tooLarge, tooLarge), listOf(outcomes[0], outcomes[2], outcomes[3]))
        assertIs<SyncSubmitOutcome.Accepted>(outcomes[1])
        assertIs<SyncSubmitOutcome.Accepted>(outcomes[4])
        assertEquals(setOf(small.id, largest.id), fixture.transport("b").fetchChanges(null).records.map { it.id }.toSet())
    }

    /** HTTP 413 halves the commit until it fits; one record that never fits is refused on its own. */
    @Test fun aPushTheHostFindsTooLargeIsHalved() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        fixture.server.intercept = { request ->
            if (request.path.endsWith("/git-receive-pack") && request.body.size > 60_000) GitTestServer.Response(413) else null
        }
        val batch = (0 until 8).map { WireRecord(UUID.randomUUID(), "r$it", false, Random.nextBytes(if (it == 5) 90_000 else 20_000)) }
        val submission = a.submit(batch, at = null)
        assertEquals(batch.map { it.id }, submission.results.map { it.id })
        for ((index, result) in submission.results.withIndex()) {
            if (index == 5) assertEquals(SyncSubmitOutcome.Rejected(SyncRejection.Permanent("git_push_too_large")), result.outcome)
            else assertIs<SyncSubmitOutcome.Accepted>(result.outcome, "record $index")
        }
        assertEquals(7, fixture.transport("b").fetchChanges(null).records.size)
    }

    /** Once a commit landed its acknowledgements are never lost to a later failure. */
    @Test fun aFailureAfterTheFirstCommitReportsWhatLanded() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        val batch = (0 until 60).map { wireRecord("r1", "body $it") }
        for ((status, rejection) in listOf(
            500 to SyncRejection.RateLimited(5.0),
            401 to SyncRejection.AuthenticationRequired("git_http_401"),
        )) {
            val pushes = AtomicInteger()
            fixture.server.intercept = { request ->
                val isPush = request.method == "POST" && request.path.endsWith("/git-receive-pack")
                if (isPush && pushes.incrementAndGet() == 2) GitTestServer.Response(status) else null
            }
            val fresh = batch.map { it.copy(id = UUID.randomUUID()) }
            val submission = a.submit(fresh, at = null)
            assertEquals(fresh.take(50).map { it.id }, submission.acceptedIds)
            assertEquals(fresh.drop(50).map { it.id to rejection }, submission.rejections.map { it.id to it.rejection })
            assertEquals(fixture.head(), GitSyncCursor.parse(assertNotNull(submission.cursor))?.commit)
        }
        // With nothing landed the call itself fails.
        fixture.server.intercept = { GitTestServer.Response(500) }
        assertTransportFailure(SyncTransportFailure.Unreachable("git_http_500")) { a.submit(batch, at = null) }
        fixture.server.intercept = { GitTestServer.Response(429, mapOf("Retry-After" to "17")) }
        assertTransportFailure(SyncTransportFailure.Rejected(SyncRejection.RateLimited(17.0))) { a.fetchChanges(null) }
        fixture.server.intercept = { GitTestServer.Response(404) }
        assertTransportFailure(authenticationRequired("git_repository_not_found")) { a.preflightScope() }
    }

    @Test fun aMalformedRecordFileIsQuarantinedNotFatal() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        a.initializeRepository()
        val good = wireRecord("r1", "good")
        a.submit(listOf(good), at = null).acceptedVersions()
        val damaged = UUID.randomUUID()
        fixture.commitAsAnotherWriter { recordFile(it, damaged).writeText("not json") }
        val b = fixture.transport("b")
        val records = b.fetchChanges(null).records
        assertEquals(setOf(good.id, damaged), records.map { it.id }.toSet())
        val unreadable = records.first { it.id == damaged }
        assertEquals(0, unreadable.blobByteCount)
        assertEquals("git-unreadable-${fixture.bareGit("rev-parse", "main:${recordFilePath(damaged)}")}", unreadable.rev)
        // Its generation is real: a device that still has the snippet can write over the damage.
        val repaired = wireRecord("r2", "repaired", id = damaged, version = unreadable.recordVersion)
        b.submit(listOf(repaired), at = null).acceptedVersions()
        assertEquals("r2", a.fetchChanges(null).records.first { it.id == damaged }.rev)
    }

    @Test fun aDeletedBranchIsReportedAsUninitializedOnEveryPath() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        a.preflightScope()
        fixture.bareGit("update-ref", "-d", "refs/heads/main")
        val uninitialized = permanent("git_repository_not_initialized")
        assertTransportFailure(uninitialized) { a.submit(listOf(wireRecord("r1", "x")), at = null) }
        assertTransportFailure(uninitialized) { a.fetchChanges(null) }
    }

    @Test fun shutdownStopsFurtherWork() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        a.shutdown()
        a.shutdown()
        val before = fixture.server.requests.size
        val stopped = SyncTransportFailure.Unreachable("git_transport_shut_down")
        assertTransportFailure(stopped) { a.fetchChanges(null) }
        assertTransportFailure(stopped) { a.submit(listOf(wireRecord("r", "x")), at = null) }
        assertTransportFailure(stopped) { a.preflightScope() }
        assertEquals(before, fixture.server.requests.size)
    }

    /** Shutdown is a barrier: the operation in flight ends first, and a batch stops between its commits. */
    @Test fun shutdownWaitsForTheOperationInFlight() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val pushing = CountDownLatch(1)
        val release = CountDownLatch(1)
        fixture.server.beforeNextReceivePack {
            pushing.countDown()
            check(release.await(30, TimeUnit.SECONDS))
        }
        coroutineScope {
            val batch = (0 until 60).map { wireRecord("r1", "body $it") }
            val submission = async { a.submit(batch, at = null) }
            withContext(Dispatchers.IO) { assertTrue(pushing.await(30, TimeUnit.SECONDS)) }
            val shutdown = async { a.shutdown() }
            kotlinx.coroutines.delay(200)
            assertFalse(shutdown.isCompleted)
            release.countDown()
            shutdown.await()
            assertTrue(submission.await().let { it.acceptedIds.size == 50 && it.rejections.size == 10 })
        }
        assertEquals(2, fixture.commitCount())
    }

    @Test fun pollingAnUnchangedBranchCostsOneDiscoveryRequest() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        a.submit(listOf(wireRecord("r1", "x")), at = null).acceptedVersions()
        val cursor = a.fetchChanges(null).cursor
        val before = fixture.server.requests.size
        a.fetchChanges(cursor)
        assertEquals(listOf("GET refs?git-upload-pack"), fixture.requestsAfter(before))
        // With its preflight a whole idle round is the same single request.
        a.preflightScope()
        a.fetchChanges(cursor)
        assertEquals(2, fixture.requestsAfter(before).size)
    }

    /** The reuse needs the very next operation and three seconds, whichever ends first. */
    @Test fun aLatePreflightIsNotReused() = withGitFixture { fixture ->
        val time = TestTimeSource()
        val a = fixture.transport(timeSource = time)
        a.initializeRepository()
        val cursor = a.fetchChanges(null).cursor
        suspend fun requestsOfRound(pause: kotlin.time.Duration): Int {
            val before = fixture.server.requests.size
            a.preflightScope()
            time += pause
            a.fetchChanges(cursor)
            return fixture.requestsAfter(before).size
        }
        assertEquals(1, requestsOfRound(2.seconds))
        assertEquals(2, requestsOfRound(3.seconds))
        val before = fixture.server.requests.size
        a.preflightScope()
        a.fetchChanges(cursor)
        a.fetchChanges(cursor)
        assertEquals(2, fixture.requestsAfter(before).size, "a preflight is reused once")
    }

    /** Callers on any thread queue up; none sees another's half-finished work. */
    @Test fun concurrentCallersAreServedOneAtATime() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val records = (0 until 8).map { wireRecord("r$it", "body $it") }
        coroutineScope {
            records.map { record -> async(Dispatchers.Default) { a.submit(listOf(record), at = null).acceptedVersions() } }.awaitAll()
            (0 until 4).map { async(Dispatchers.Default) { a.fetchChanges(null) } }.awaitAll()
        }
        assertEquals(records.map { it.id }.toSet(), a.fetchChanges(null).records.map { it.id }.toSet())
        assertEquals(9, fixture.commitCount())
    }

    @Test fun cancellationIsLetThroughAndLeavesTheTransportUsable() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val pushing = CountDownLatch(1)
        fixture.server.beforeNextReceivePack {
            pushing.countDown()
            Thread.sleep(500)
        }
        coroutineScope {
            val submission = async { a.submit(listOf(wireRecord("r1", "x")), at = null) }
            withContext(Dispatchers.IO) { assertTrue(pushing.await(30, TimeUnit.SECONDS)) }
            submission.cancel()
            assertFailsWith<CancellationException> { submission.await() }
        }
        // The push may or may not have landed; the next calls read the branch again.
        val value = wireRecord("r2", "y")
        a.submit(listOf(value), at = null).acceptedVersions()
        assertTrue(value.id in a.fetchChanges(null).records.map { it.id })
    }
}
