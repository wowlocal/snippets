package com.khm.snippets.core.git.testing

import com.khm.snippets.core.git.GitHttpEngine
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitPlainCodec
import com.khm.snippets.core.git.GitRemote
import com.khm.snippets.core.git.GitSshConnector
import com.khm.snippets.core.git.GitSyncLayout
import com.khm.snippets.core.git.GitSyncTransport
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.TimeSource
import kotlinx.coroutines.runBlocking

// What the transport tests add to `GitFixture`: devices, records, and short names for
// what the Swift tests assert on.

/** One device: a transport with its own cache, over HTTP to the real backend. */
fun GitFixture.transport(
    name: String = UUID.randomUUID().toString(),
    branch: String = "main",
    password: String? = null,
    plainText: GitPlainCodec? = null,
    expectedMode: GitLibraryMode? = null,
    expectedDatasetId: UUID? = null,
    remote: GitRemote = remote(branch, password),
    now: () -> Instant = Instant::now,
    timeSource: TimeSource = TimeSource.Monotonic,
    httpEngine: GitHttpEngine? = engine(),
): GitSyncTransport = GitSyncTransport(
    GitSyncTransport.Configuration(
        remote, cacheDirectory(name), expectedDatasetId, plainText = plainText, expectedMode = expectedMode,
    ),
    httpEngine = httpEngine, now = now, timeSource = timeSource,
)

/** One device that reaches the same repository over SSH. */
fun GitFixture.sshTransport(
    name: String = UUID.randomUUID().toString(),
    connector: GitSshConnector = sshConnector,
    timeSource: TimeSource = TimeSource.Monotonic,
): GitSyncTransport = GitSyncTransport(
    GitSyncTransport.Configuration(sshRemote(), cacheDirectory(name), sshConnector = connector), timeSource = timeSource,
)

/** Every path on the branch, as `git ls-tree -r --name-only` lists them. */
fun GitFixture.files(branch: String = "main"): List<String> =
    bareGit("ls-tree", "-r", "--name-only", branch).split('\n').filter { it.isNotEmpty() }

/** The files directly or indirectly under `snippets/`. */
fun GitFixture.snippetFiles(): List<String> = files().filter { it.startsWith("snippets/") }

fun GitFixture.show(path: String): String = bareGit("show", "main:$path")

fun GitFixture.commitCount(): Int = bareGit("rev-list", "--count", "main").toInt()

fun GitFixture.lastMessage(): String = bareGit("log", "-1", "--format=%s", "main")

/** Every version of every file that was ever on the branch. */
fun GitFixture.history(): String = bareGit("log", "-p", "main")

fun GitFixture.assertStrictlyValid() {
    assertEquals("", bareGit("fsck", "--strict", "--no-dangling", "--no-progress"), "git fsck --strict is clean")
}

/** Rewrites one file of the branch as another writer. */
fun GitFixture.editFile(path: String, change: (String) -> String) = commitAsAnotherWriter { work ->
    val file = File(work, path)
    file.writeText(change(file.readText()))
}

/** The request log after the first `count` requests. */
fun GitFixture.requestsAfter(count: Int): List<String> = server.requests.drop(count)

fun recordFile(work: File, id: UUID): File {
    val file = File(work, GitSyncLayout.recordPath(id).components.joinToString("/"))
    file.parentFile.mkdirs()
    return file
}

fun recordFilePath(id: UUID): String = GitSyncLayout.recordPath(id).components.joinToString("/")

fun wireRecord(
    rev: String,
    body: String,
    deleted: Boolean = false,
    id: UUID = UUID.randomUUID(),
    version: SyncRecordVersion? = null,
): WireRecord = WireRecord(id, rev, deleted, body.toByteArray(), version)

/** Incompressible content of a realistic, varying size (`GitSyncHostBenchmarkTests.record`). */
fun benchmarkRecord(index: Int, rev: String, id: UUID = UUID.randomUUID(), version: SyncRecordVersion? = null): WireRecord =
    WireRecord(id, "$rev-$index", false, Random.nextBytes(400 + (index * 37 + rev.length * 101) % 2_600), version)

/** The version of every record, after checking that all were accepted. */
fun SyncSubmission.acceptedVersions(): Map<UUID, SyncRecordVersion> = results.associate { result ->
    val outcome = result.outcome
    assertIs<SyncSubmitOutcome.Accepted>(outcome, "record was not accepted: $outcome")
    result.id to outcome.recordVersion
}

/** The record a conflict at `index` discloses. */
fun SyncSubmission.conflictingRecord(index: Int = 0): WireRecord {
    val outcome = results[index].outcome
    val rejection = (outcome as? SyncSubmitOutcome.Rejected)?.rejection
    assertIs<SyncRejection.Conflict>(rejection, "expected a conflict: $outcome")
    return rejection.remote ?: error("the conflict does not carry the authoritative record")
}

fun permanent(detail: String): SyncTransportFailure = SyncTransportFailure.Rejected(SyncRejection.Permanent(detail))

fun authenticationRequired(detail: String): SyncTransportFailure =
    SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired(detail))

/** Requires that `work` throws exactly `expected`. */
suspend fun assertTransportFailure(expected: SyncTransportFailure, message: String? = null, work: suspend () -> Unit) {
    val failure = assertFailsWith<SyncTransportFailure>(message) { work() }
    assertEquals(expected, failure, message)
}

/** Runs one test against a fresh repository, in real time. */
fun withGitFixture(body: suspend (GitFixture) -> Unit) = GitFixture().use { fixture -> runBlocking { body(fixture) } }
