package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import java.time.Instant
import java.util.UUID
import kotlin.math.floor
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * The Swift vectors G04: two whole repositories written by the Swift transport. The Kotlin
 * transport is given the same clock, key files and records and must push the same commits,
 * which fixes every blob, tree and commit id at once.
 */
class GitRepositorySwiftVectorsTest {
    private val cases = SwiftVectors.cases("G04-git-repository")

    private class Clock(var now: Instant)

    /** The vector's repository and what replaying it needs. */
    private inner class Replay(val case: SwiftVectors.Case, val fixture: GitFixture) {
        val commits = case.objects("commits")
        private val blobs = case.objects("blobs").associateBy { it.string("id") }
        val sealer = SyncKeyMaterial.sealer(case.bytes("syncKeyHex") + case.bytes("syncSaltHex"))
        val clock = Clock(Instant.EPOCH)
        val datasetId: UUID = assertNotNull(Uuids.parseLowercase(case.string("datasetID")))
        val transport: GitSyncTransport

        init {
            // The vector's own address, so its identities are the vector's too. Requests go to the fixture.
            val origin = case.string("remoteURL").removeSuffix("/repo.git")
            val engine = fixture.engine()
            val redirected = object : GitHttpEngine {
                override suspend fun execute(request: GitHttpRequest, maximumResponseBytes: Long): GitHttpResponse =
                    engine.execute(
                        GitHttpRequest(request.method, request.url.replaceFirst(origin, fixture.server.origin), request.headers, request.body),
                        maximumResponseBytes,
                    )
            }
            val plainText = if (case.string("mode") == "plainText") GitPlainCodec(sealer) else null
            transport = GitSyncTransport(
                GitSyncTransport.Configuration(
                    fixture.remote(case.string("branch"), url = case.string("remoteURL")), fixture.cacheDirectory("replay"),
                    plainText = plainText,
                ),
                httpEngine = redirected, now = { clock.now },
            )
        }

        fun setClock(unixSeconds: Double) {
            val whole = floor(unixSeconds)
            clock.now = Instant.ofEpochSecond(whole.toLong(), ((unixSeconds - whole) * 1e9).toLong())
        }

        fun content(commit: Int, path: String): ByteArray {
            val entry = commits[commit].objects("entries").first { it.string("path") == path }
            return assertNotNull(Base64Std.decodeCanonical(blobs.getValue(entry.string("id")).string("base64")))
        }

        /** The record the vector's result names, taken from the file it became in `commit`. */
        fun record(result: SwiftVectors.Case, commit: Int, version: SyncRecordVersion? = null): WireRecord {
            val id = assertNotNull(Uuids.parseLowercase(result.string("id")))
            val blob = result.string("recordVersionText").substringAfter(':')
            val path = blobs.getValue(blob).strings("paths").single { path ->
                commits[commit].objects("entries").any { it.string("path") == path && it.string("id") == blob }
            }
            val file = content(commit, path)
            if (path.startsWith("records/")) return GitRecordFile.decode(file, id, SyncRecordVersion(ByteArray(0))).copy(recordVersion = version)
            val reading = GitPlainSnippetFile.read(file, path)
            assertEquals(false, reading.edited, path)
            return WireCodec.seal(reading.envelope, sealer).copy(recordVersion = version)
        }

        fun assertResults(step: SwiftVectors.Case, submission: SyncSubmission) {
            val expected = step.objects("results")
            assertEquals(expected.size, submission.results.size)
            for ((result, actual) in expected.zip(submission.results)) {
                assertEquals(result.string("id"), Uuids.lowercase(actual.id))
                val outcome = assertIs<SyncSubmitOutcome.Accepted>(actual.outcome)
                assertEquals(result.string("rev"), outcome.rev)
                assertEquals(result.string("recordVersionText"), outcome.recordVersion.data.decodeToString())
            }
            if (step.has("cursor")) assertEquals(step.string("cursor"), submission.cursor?.rawValue)
        }

        fun versionsOf(step: SwiftVectors.Case): Map<String, SyncRecordVersion> = step.objects("results").associate {
            it.string("id") to SyncRecordVersion(it.string("recordVersionText").toByteArray())
        }

        fun assertHistory() {
            assertEquals(commits.map { it.string("id") }, fixture.bareGit("rev-list", "--reverse", "main").split('\n'))
            for (commit in commits) {
                assertContentEquals(commit.bytes("rawHex"), fixture.bareGitBytes("cat-file", "commit", commit.string("id")))
                val listed = fixture.bareGit("ls-tree", "-r", "-t", commit.string("id")).split('\n')
                assertEquals(
                    commit.objects("entries").map { "${it.string("mode").padStart(6, '0')} ${it.string("type")} ${it.string("id")}\t${it.string("path")}" }
                        .sorted(),
                    listed.sorted(),
                )
            }
            fixture.assertStrictlyValid()
        }
    }

    private fun repository(name: String) = cases.single { it.kind == "repository" && it.name == name }

    @Test fun theSameEncryptedLibraryHasTheSameCommits() = withGitFixture { fixture ->
        val replay = Replay(repository("encrypted-library"), fixture)
        val transport = replay.transport
        val steps = replay.case.objects("steps")
        assertEquals(6, steps.size)

        replay.setClock(steps[0].string("clockUnixSeconds").toDouble())
        val keys = steps[0].strings("files").associateWith { replay.content(0, it) }
        assertEquals(replay.datasetId, transport.initializeRepository(replay.datasetId, keys, GitLibraryMode.ENCRYPTED))
        val scope = replay.case.obj("transportScope")
        val preflight = transport.preflightScope()
        assertEquals(scope.string("accountIdentityHex"), Bytes.toHex(preflight.identity!!.data))
        assertEquals(scope.string("datasetIdentityHex"), Bytes.toHex(preflight.datasetIdentity!!.data))
        assertEquals(scope.string("cursorAfterCreation"), transport.fetchChanges(null).cursor?.rawValue)

        replay.setClock(steps[1].string("clockUnixSeconds").toDouble())
        val created = steps[1].objects("results").map { replay.record(it, commit = 1) }
        replay.assertResults(steps[1], transport.submit(created, at = SyncCursor(steps[1].string("atCursor"))))

        replay.setClock(steps[2].string("clockUnixSeconds").toDouble())
        val versions = replay.versionsOf(steps[1])
        val tombstones = steps[2].objects("results").map { replay.record(it, commit = 2, versions.getValue(it.string("id"))) }
        assertEquals(listOf(true), tombstones.map { it.deleted })
        replay.assertResults(steps[2], transport.submit(tombstones, at = null))

        val repeated = replay.versionsOf(steps[2])
        replay.assertResults(steps[3], transport.submit(tombstones.map { it.copy(recordVersion = repeated.values.single()) }, at = null))
        assertEquals(replay.commits[2].string("id"), fixture.head().hex, "the identical record made no commit")

        replay.setClock(steps[4].string("clockUnixSeconds").toDouble())
        transport.writeFiles(keys.keys.associateWith { replay.content(3, it) }, replay.commits[3].string("message"))

        replay.setClock(steps[5].string("clockUnixSeconds").toDouble())
        transport.replaceLibrary(
            replay.datasetId, assertNotNull(Uuids.parseLowercase(steps[5].string("newDatasetID"))),
            mapOf(GitSyncRecovery.PATH to replay.content(4, GitSyncRecovery.PATH)), GitLibraryMode.ENCRYPTED,
        )
        replay.assertHistory()
    }

    @Test fun theSamePlainTextLibraryHasTheSameCommits() = withGitFixture { fixture ->
        val replay = Replay(repository("plain-text-library"), fixture)
        val transport = replay.transport
        val steps = replay.case.objects("steps")
        assertEquals(3, steps.size)

        replay.setClock(steps[0].string("clockUnixSeconds").toDouble())
        val keys = mapOf(GitSyncRecovery.PATH to replay.content(0, GitSyncRecovery.PATH))
        transport.initializeRepository(replay.datasetId, keys, GitLibraryMode.PLAIN_TEXT)

        replay.setClock(steps[1].string("clockUnixSeconds").toDouble())
        val created = steps[1].objects("results").map { replay.record(it, commit = 1) }
        replay.assertResults(steps[1], transport.submit(created, at = null))

        replay.setClock(steps[2].string("clockUnixSeconds").toDouble())
        val versions = replay.versionsOf(steps[1])
        val changed = steps[2].objects("results").map { replay.record(it, commit = 2, versions.getValue(it.string("id"))) }
        replay.assertResults(steps[2], transport.submit(changed, at = null))
        replay.assertHistory()
        // Nothing in it reads as edited by hand.
        assertEquals(replay.commits.size, transport.fetchChanges(null).let { fixture.bareGit("rev-list", "--count", "main").toInt() })
    }

    @Test fun treeAndCommitPrimitivesMatch() {
        for (case in cases) when (case.kind) {
            "repository" -> Unit
            "tree" -> {
                val entries = case.objects("inputEntries").map {
                    GitTreeEntry(it.string("mode").toByteArray(), it.bytes("nameHex"), assertNotNull(GitObjectId.fromHex(it.string("id"))))
                }
                assertEquals(case.strings("sortedNamesHex"), GitTree.sorted(entries).map { Bytes.toHex(it.name) }, case.label)
                val tree = GitObject(GitObjectType.TREE, GitTree.serialize(entries))
                assertContentEquals(case.bytes("treeHex"), tree.content, case.label)
                assertEquals(case.string("treeID"), tree.id.hex, case.label)
            }
            "commit" -> {
                val id = { hex: String -> assertNotNull(GitObjectId.fromHex(hex)) }
                val seconds = floor(case.double("unixSeconds")).toLong()
                val content = GitCommit.serialize(id(case.string("tree")), case.strings("parents").map(id), Instant.ofEpochSecond(seconds), case.string("message"))
                assertContentEquals(case.bytes("rawHex"), content, case.label)
                assertEquals(case.string("commitID"), GitObjectId.hash(GitObjectType.COMMIT, content).hex, case.label)
            }
            "object-id" -> {
                val type = assertNotNull(GitObjectType.fromName(case.string("type")))
                val content = case.bytes("contentHex")
                assertContentEquals(case.bytes("headerHex"), GitObjectType.header(type, content.size), case.label)
                assertEquals(case.string("id"), GitObjectId.hash(type, content).hex, case.label)
            }
            else -> error("unknown kind in ${case.label}")
        }
        assertEquals(10, cases.size)
    }
}
