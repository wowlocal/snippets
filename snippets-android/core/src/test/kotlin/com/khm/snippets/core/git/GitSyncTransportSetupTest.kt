package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.GitTestServer
import com.khm.snippets.core.git.testing.MainThreadWatch
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.assertTransportFailure
import com.khm.snippets.core.git.testing.authenticationRequired
import com.khm.snippets.core.git.testing.commitCount
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.lastMessage
import com.khm.snippets.core.git.testing.permanent
import com.khm.snippets.core.git.testing.plainEnvelope
import com.khm.snippets.core.git.testing.recordFile
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.git.testing.wireRecord
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import java.io.File
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Creating, joining and replacing a library, and its key files. Ports the "Setup and
 * scope" part of `GitSyncTransportTests` and `GitSyncRecoveryTests`
 * (`Tests/Core/GitSyncTransportTests.swift`). Every test talks to a real bare repository
 * through `git http-backend`.
 */
class GitSyncTransportSetupTest {
    private val material = ByteArray(64) { it.toByte() }

    private fun recoveryFile(datasetId: UUID): ByteArray =
        GitSyncRecovery.seal(material, GitSyncRecovery.Kit.generate(datasetId))

    @Test fun initializesOnlyAnEmptyBranchAndAdoptsAnExistingLibrary() = withGitFixture { fixture ->
        val device = fixture.transport("a")
        assertEquals(GitSyncTransport.RepositoryState.Empty, device.inspectRepository())

        val dataset = device.initializeRepository()
        assertEquals(GitSyncTransport.RepositoryState.Library(dataset, GitLibraryMode.ENCRYPTED), device.inspectRepository())
        assertEquals(listOf("README.md", "snippets-sync.json"), fixture.files())

        // A second device adopts the same library instead of minting another one.
        val other = fixture.transport("b")
        assertEquals(dataset, other.initializeRepository())
        assertEquals(1, fixture.commitCount())

        val first = device.preflightScope()
        val second = other.preflightScope()
        assertNotNull(first.identity)
        assertEquals(first.identity, second.identity)
        assertNotNull(first.datasetIdentity)
        assertEquals(first.datasetIdentity, second.datasetIdentity)
        fixture.assertStrictlyValid()
    }

    @Test fun uninitializedRepositoryIsReportedAndNeverCreatedImplicitly() = withGitFixture { fixture ->
        val device = fixture.transport()
        assertTransportFailure(permanent("git_repository_not_initialized")) { device.preflightScope() }
        assertTransportFailure(permanent("git_repository_not_initialized")) { device.fetchChanges(null) }
        assertTransportFailure(permanent("git_repository_not_initialized")) { device.submit(listOf(wireRecord("r", "x")), null) }
        assertTransportFailure(permanent("git_repository_not_initialized")) { device.writeFiles(mapOf("keys/x" to ByteArray(1)), "x") }
        assertTransportFailure(permanent("git_repository_not_initialized")) {
            device.replaceLibrary(UUID(1, 1), UUID(1, 2), emptyMap(), GitLibraryMode.ENCRYPTED)
        }
        assertEquals("", fixture.bareGit("for-each-ref"))
    }

    @Test fun foreignBranchIsNeverOverwritten() = withGitFixture { fixture ->
        fixture.commitAsAnotherWriter { File(it, "main.c").writeText("int main(void) { return 0; }\n") }
        val head = fixture.head()
        val device = fixture.transport()
        val foreign = permanent("git_branch_not_snippets_library")
        assertEquals(GitSyncTransport.RepositoryState.Foreign, device.inspectRepository())
        assertTransportFailure(foreign) { device.initializeRepository() }
        assertTransportFailure(foreign) { device.preflightScope() }
        assertTransportFailure(foreign) { device.submit(listOf(wireRecord("r", "x")), null) }
        assertTransportFailure(foreign) { device.writeFiles(mapOf("keys/x" to ByteArray(1)), "x") }
        assertTransportFailure(foreign) { device.replaceLibrary(UUID(1, 1), UUID(1, 2), emptyMap(), GitLibraryMode.ENCRYPTED) }
        assertEquals(listOf("main.c"), fixture.files())
        assertEquals(head, fixture.head())
    }

    @Test fun differentBranchesAreDifferentAccounts() = withGitFixture { fixture ->
        val main = fixture.transport("main")
        val other = fixture.transport("other", branch = "snippets/other")
        main.initializeRepository()
        other.initializeRepository()
        val mainScope = main.preflightScope()
        val otherScope = other.preflightScope()
        assertNotEquals(mainScope.identity, otherScope.identity)
        assertNotEquals(mainScope.datasetIdentity, otherScope.datasetIdentity)
    }

    /**
     * Hosts that canonicalize `/owner/repo` to `/owner/repo.git` redirect discovery. POSTs
     * cannot follow redirects, so later requests must use the redirected base.
     */
    @Test fun sameHostRedirectIsFollowedAndRebasesLaterRequests() = withGitFixture { fixture ->
        fixture.server.redirect = GitTestServer.Redirect(prefix = "/repo.git/", base = "${fixture.server.origin}/repo.git")
        val device = fixture.transport("redirected", remote = fixture.remote(url = "${fixture.server.origin}/repo"))
        device.initializeRepository()
        device.submit(listOf(wireRecord("r1", "x")), at = null)
        val redirects = fixture.server.requests.filter { it.startsWith("REDIRECT") }
        assertTrue(redirects.isNotEmpty())
        assertTrue(redirects.all { it.startsWith("REDIRECT GET") }, "${fixture.server.requests}")
        assertTrue("POST git-receive-pack" in fixture.server.requests)
    }

    /** What the redirect guard permits is in `GitSmartHttpClientPolicyTest`. */
    @Test fun crossHostRedirectNeverReceivesTheCredential() = withGitFixture { fixture ->
        GitFixture().use { attacker ->
            fixture.server.redirect = GitTestServer.Redirect(prefix = "/never/", base = "${attacker.server.origin}/repo.git")
            assertTransportFailure(SyncTransportFailure.Unreachable("git_protocol_http_301")) {
                fixture.transport().inspectRepository()
            }
            assertTrue(attacker.server.authorizationHeaders.isEmpty())
        }
    }

    @Test fun wrongCredentialRequiresAuthentication() = withGitFixture { fixture ->
        fixture.transport().initializeRepository()
        val device = fixture.transport(password = "not-the-token")
        assertTransportFailure(authenticationRequired("git_http_401")) { device.preflightScope() }
        assertTransportFailure(authenticationRequired("git_http_401")) { device.verifyWriteAccess() }
        fixture.transport().verifyWriteAccess()
    }

    /** Losing the race to create the branch adopts the winner's library. */
    @Test fun aLibraryCreatedByAnotherDeviceDuringTheCreationIsAdopted() = withGitFixture { fixture ->
        val theirs = UUID.randomUUID()
        fixture.server.beforeNextReceivePack {
            fixture.commitAsAnotherWriter { File(it, "snippets-sync.json").writeBytes(GitSyncManifest(theirs).encoded()) }
        }
        val mine = UUID.randomUUID()
        assertEquals(theirs, fixture.transport().initializeRepository(mine))
        assertEquals(1, fixture.commitCount())
    }

    @Test fun aRefusedCreationIsPermanent() = withGitFixture { fixture ->
        refusePushes(fixture)
        assertTransportFailure(permanent("git_push_rejected")) { fixture.transport().initializeRepository() }
        assertNull(fixture.headOrNull())
    }

    // Key files

    @Test fun libraryIsCreatedWithItsKeyFilesAndTheyCanBeReadAndReplaced() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val dataset = UUID.randomUUID()
        val envelope = recoveryFile(dataset)
        assertEquals(dataset, a.initializeRepository(dataset, mapOf(GitSyncRecovery.PATH to envelope)))
        assertEquals(listOf("README.md", "keys/recovery.json", "snippets-sync.json"), fixture.files())

        val b = fixture.transport("b")
        assertContentEquals(envelope, b.readFile(GitSyncRecovery.PATH))
        assertNull(b.readFile("keys/absent.json"))
        assertNull(b.readFile("keys/recovery.json/deeper"))
        assertNull(b.readFile("keys/absent/deeper"))

        // A record commit in between must survive the key-file commit.
        a.submit(listOf(wireRecord("r1", "x")), at = null)
        val replacement = recoveryFile(dataset)
        b.writeFiles(mapOf(GitSyncRecovery.PATH to replacement), "Replace recovery envelope")
        assertContentEquals(replacement, a.readFile(GitSyncRecovery.PATH))
        assertEquals(1, fixture.transport("c").fetchChanges(null).records.size)
        assertEquals("Replace recovery envelope", fixture.lastMessage())

        // Identical content is not a commit.
        val before = fixture.head()
        b.writeFiles(mapOf(GitSyncRecovery.PATH to replacement), "No-op")
        assertEquals(before, fixture.head())
        fixture.assertStrictlyValid()
    }

    @Test fun keyFileWriteRetriesALostRace() = withGitFixture { fixture ->
        val a = fixture.transport()
        val dataset = a.initializeRepository()
        fixture.server.beforeNextReceivePack {
            fixture.commitAsAnotherWriter { File(it, "NOTES.md").writeText("notes\n") }
        }
        a.writeFiles(mapOf(GitSyncRecovery.PATH to recoveryFile(dataset)), "Add recovery envelope")
        assertTrue(fixture.files().containsAll(listOf("NOTES.md", "keys/recovery.json")))
    }

    @Test fun aKeyFileWriteTheHostRefusesIsPermanent() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        refusePushes(fixture)
        assertTransportFailure(permanent("git_push_rejected")) { a.writeFiles(mapOf("keys/x.json" to ByteArray(1)), "x") }
    }

    @Test fun onlyKeyPathsCanBeReadOrWritten() = withGitFixture { fixture ->
        val a = fixture.transport()
        a.initializeRepository()
        val invalid = permanent("git_invalid_path")
        for (path in listOf(
            "snippets-sync.json", "records/aa/x.json", "keys", "keys/../records", "keys/.hidden", "keys//x", "/keys/x",
            "keys/a b", "keys/a/b/c/d", "keys/" + "a".repeat(129), "keys/é", "",
        )) {
            assertTransportFailure(invalid, path) { a.writeFiles(mapOf(path to "x".toByteArray()), "x") }
            assertTransportFailure(invalid, path) { a.readFile(path) }
        }
        assertTransportFailure(invalid) { fixture.transport("x").initializeRepository(files = mapOf("README.md" to ByteArray(0))) }
    }

    // Replacing a library

    /**
     * Rotating a library's keys: one commit puts a new, empty library in the old one's
     * place. Nothing of the old library stays in the tree, files that are not ours do, and
     * every device connected to the old library stops.
     */
    @Test fun replacingALibraryLeavesNothingOfTheOldOneInTheTree() {
        for (mode in GitLibraryMode.entries) withGitFixture { fixture -> replaceLibrary(fixture, mode) }
    }

    private suspend fun replaceLibrary(fixture: GitFixture, mode: GitLibraryMode) {
        val setup = fixture.transport("setup")
        val old = UUID.randomUUID()
        setup.initializeRepository(
            old, mapOf(GitSyncRecovery.PATH to recoveryFile(old), "keys/extra.json" to "x".toByteArray()), mode,
        )
        val connected = fixture.transport("connected", expectedDatasetId = old)
        connected.preflightScope()
        val stale = UUID.randomUUID()
        fixture.commitAsAnotherWriter { work ->
            File(work, "NOTES.md").writeText("notes\n")
            recordFile(work, stale).writeBytes(GitRecordFile.encode(wireRecord("r1", "x")))
            if (mode == GitLibraryMode.PLAIN_TEXT) {
                File(work, "snippets").mkdirs()
                File(work, "snippets/hello.md").writeText("Hello\n")
            }
        }
        val head = fixture.head()

        val new = UUID.randomUUID()
        val envelope = recoveryFile(new)
        val files = mapOf(GitSyncRecovery.PATH to envelope)
        // A library that is not the one named, or stored another way, is left alone.
        assertTransportFailure(permanent("git_library_replaced")) { setup.replaceLibrary(UUID.randomUUID(), new, files, mode) }
        val otherMode = GitLibraryMode.entries.first { it != mode }
        assertTransportFailure(permanent("git_library_mode_changed")) { setup.replaceLibrary(old, new, files, otherMode) }
        assertTransportFailure(permanent("git_invalid_path")) {
            setup.replaceLibrary(old, new, mapOf("README.md" to ByteArray(0)), mode)
        }
        assertEquals(head, fixture.head())
        setup.replaceLibrary(old, new, files, mode, expectedHead = head)

        assertEquals(listOf("NOTES.md", "README.md", "keys/recovery.json", "snippets-sync.json"), fixture.files())
        assertEquals("Replace library keys", fixture.lastMessage())
        assertEquals(head.hex, fixture.bareGit("rev-parse", "main^"), "an ordinary commit on top of the old head, never a rewrite")
        assertEquals(
            GitSyncManifest(new, mode, GitSyncManifest.ROTATED_SCHEMA_VERSION),
            GitSyncManifest.decode(fixture.bareGitBytes("show", "main:snippets-sync.json")),
        )

        // The new library is empty and opens only with its own envelope.
        val joined = fixture.transport("joined", expectedDatasetId = new)
        assertContentEquals(envelope, joined.readFile(GitSyncRecovery.PATH))
        assertNull(joined.readFile("keys/extra.json"))
        if (mode == GitLibraryMode.ENCRYPTED) {
            assertTrue(joined.fetchChanges(null).records.isEmpty())
            assertEquals(1, joined.submit(listOf(wireRecord("r1", "y")), at = null).results.size)
        }
        // Every device of the old library stops instead of writing under its key.
        assertTransportFailure(permanent("git_library_replaced")) { connected.preflightScope() }
        // A repeated call (a lost response) is success and writes nothing.
        val before = fixture.head()
        setup.replaceLibrary(old, new, files, mode)
        assertEquals(before, fixture.head())
        fixture.assertStrictlyValid()
    }

    /**
     * The caller replaces only the library it has fully synced: a branch that moved since
     * holds changes it has not merged.
     */
    @Test fun replacingALibraryIsRefusedWhenTheBranchMoved() = withGitFixture { fixture ->
        val a = fixture.transport("a")
        val old = a.initializeRepository()
        val synced = fixture.head()
        fixture.transport("b").submit(listOf(wireRecord("r1", "x")), at = null)
        val files = mapOf(GitSyncRecovery.PATH to recoveryFile(old))
        val moved = SyncTransportFailure.Unreachable("git_ref_moved")
        assertTransportFailure(moved) {
            a.replaceLibrary(old, UUID.randomUUID(), files, GitLibraryMode.ENCRYPTED, expectedHead = synced)
        }
        // A writer that gets in between discovery and the push loses nothing either.
        val head = fixture.head()
        fixture.server.beforeNextReceivePack {
            fixture.commitAsAnotherWriter { File(it, "NOTES.md").writeText("notes\n") }
        }
        assertTransportFailure(moved) {
            a.replaceLibrary(old, UUID.randomUUID(), files, GitLibraryMode.ENCRYPTED, expectedHead = head)
        }
        val c = fixture.transport("c")
        assertEquals(1, c.fetchChanges(null).records.size)
        assertEquals(GitSyncTransport.RepositoryState.Library(old, GitLibraryMode.ENCRYPTED), c.inspectRepository())

        refusePushes(fixture)
        assertTransportFailure(permanent("git_push_rejected")) {
            a.replaceLibrary(old, UUID.randomUUID(), files, GitLibraryMode.ENCRYPTED)
        }
    }

    @Test fun connectedLibraryReplacedUnderneathStopsTheDataPlane() = withGitFixture { fixture ->
        val dataset = fixture.transport("setup").initializeRepository()
        val connected = fixture.transport("connected", expectedDatasetId = dataset)
        connected.preflightScope()
        connected.submit(listOf(wireRecord("r1", "x")), at = null)

        fixture.commitAsAnotherWriter { work ->
            File(work, GitSyncLayout.MANIFEST_NAME).writeBytes(GitSyncManifest(UUID.randomUUID()).encoded())
        }
        val replaced = permanent("git_library_replaced")
        assertTransportFailure(replaced, "preflight") { connected.preflightScope() }
        assertTransportFailure(replaced, "fetch") { connected.fetchChanges(null) }
        assertTransportFailure(replaced, "submit") { connected.submit(listOf(wireRecord("r1", "y")), at = null) }
        // A device connected to a different library never adopts this one either.
        assertTransportFailure(replaced) { fixture.transport("wrong", expectedDatasetId = UUID.randomUUID()).preflightScope() }
    }

    @Test fun aRotatedLibrarysManifestKeepsOlderBuildsOut() {
        val rotated = GitSyncManifest(UUID.randomUUID(), GitLibraryMode.PLAIN_TEXT, GitSyncManifest.ROTATED_SCHEMA_VERSION)
        val text = rotated.encoded().decodeToString()
        assertTrue("\"schemaVersion\" : 2" in text)
        assertEquals(rotated, GitSyncManifest.decode(text.toByteArray()))
        assertNotEquals(rotated, GitSyncManifest(rotated.datasetId, GitLibraryMode.PLAIN_TEXT))
        val future = text.replace("\"schemaVersion\" : 2", "\"schemaVersion\" : 3")
        val failure = runCatching { GitSyncManifest.decode(future.toByteArray()) }.exceptionOrNull()
        assertEquals<Throwable?>(GitSyncLayoutException(GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA), failure)
    }

    /** The whole life of a transport as the UI would drive it, from its one thread. */
    @Test fun everyOperationIsMainSafe() = GitFixture().use { fixture ->
        val codec = GitPlainCodec(SyncKeyMaterial.sealer(material))
        val engine = fixture.engine()
        // The default id would be drawn from `/dev/urandom` where the call is made.
        val dataset = UUID.randomUUID()
        // Sealing is this test's work, not the transport's.
        val (records, more) = listOf("body ".repeat(500), "more").map { text ->
            List(40) { WireCodec.seal(plainEnvelope(content = "$text$it"), codec.sealer) }
        }
        MainThreadWatch().use { main ->
            main.onMain {
                val device = fixture.transport("main", plainText = codec, httpEngine = engine)
                device.initializeRepository(dataset, mapOf("keys/x.json" to ByteArray(10)), mode = GitLibraryMode.PLAIN_TEXT)
                val first = device.submit(records, at = null)
                device.preflightScope()
                device.fetchChanges(null)
                device.writeFiles(mapOf("keys/x.json" to ByteArray(20)), "x")
                device.readFile("keys/x.json")
                fixture.transport("other", plainText = codec, httpEngine = engine).submit(more, at = null)
                device.fetchChanges(first.cursor)
                device.shutdown()

                // The engine a transport makes for itself, which refuses the plain-http fixture.
                val own = fixture.transport("own", httpEngine = null)
                assertFailsWith<SyncTransportFailure.Unreachable> { own.preflightScope() }
                own.shutdown()
            }
            assertEquals(emptySet(), main.heavyWork)
        }
    }

    /** Creating a transport touches neither the disk nor the network. */
    @Test fun makingATransportOpensNothing() = withGitFixture { fixture ->
        fixture.transport("untouched")
        assertTrue(!fixture.cacheDirectory("untouched").exists())
        assertTrue(fixture.server.requests.isEmpty())
    }
}

/** A hook that refuses every push, as a protected branch does. */
internal fun refusePushes(fixture: GitFixture) {
    val hook = File(fixture.bare, "hooks/pre-receive")
    hook.parentFile.mkdirs()
    hook.writeText("#!/bin/sh\nexit 1\n")
    check(hook.setExecutable(true))
}
