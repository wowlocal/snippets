package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.acceptedVersions
import com.khm.snippets.core.git.testing.assertTransportFailure
import com.khm.snippets.core.git.testing.authenticationRequired
import com.khm.snippets.core.git.testing.conflictingRecord
import com.khm.snippets.core.git.testing.permanent
import com.khm.snippets.core.git.testing.sshTransport
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.git.testing.wireRecord
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The transport over SSH framing, with the remote command run locally: the transport-level
 * tests of `GitSSHTransportTests` in `Tests/Core/GitSSHTests.swift`. Those about one
 * exchange (lingering child, early exit, cancellation, stall) are in [GitSshClientTest].
 */
class GitSshTransportTest {
    /**
     * The same repository reached over SSH and HTTPS is one library: the same records,
     * versions and compare-and-swap, whichever way each device connects.
     */
    @Test fun sshAndHttpsDevicesShareOneLibrary() = withGitFixture { fixture ->
        val overSsh = fixture.sshTransport("ssh")
        val dataset = overSsh.initializeRepository()
        val overHttps = fixture.transport("https")
        assertEquals(GitSyncTransport.RepositoryState.Library(dataset, GitLibraryMode.ENCRYPTED), overHttps.inspectRepository())

        val first = wireRecord("r1", "from ssh")
        val version = overSsh.submit(listOf(first), at = null).acceptedVersions().getValue(first.id)
        val fetched = overHttps.fetchChanges(null)
        assertEquals(listOf(first.copy(recordVersion = version)), fetched.records)

        val edit = wireRecord("r2", "from https", id = first.id, version = version)
        overHttps.submit(listOf(edit), at = fetched.cursor).acceptedVersions()
        // The SSH device's stale generation is now a conflict, exactly as over HTTPS.
        val stale = wireRecord("r2b", "late ssh edit", id = first.id, version = version)
        assertEquals("r2", overSsh.submit(listOf(stale), at = null).conflictingRecord().rev)
        assertEquals("r2", overSsh.fetchChanges(null).records.first().rev)
        assertTrue("git-receive-pack 'repo.git'" in fixture.sshConnector.commands)
    }

    /** Another writer moves the branch between this device's discovery and its push. */
    @Test fun aStalePushIsRefusedWithoutUploadingThePack() = withGitFixture { fixture ->
        val pushes = AtomicInteger()
        val inner = fixture.sshConnector
        val other = fixture.transport("b")
        // Every exchange is a new channel: the second receive-pack one is the first push.
        val racing = object : GitSshConnector {
            override suspend fun open(command: String, location: GitSshLocation): GitSshChannel {
                if (command.startsWith("git-receive-pack") && pushes.incrementAndGet() == 2) {
                    other.submit(listOf(wireRecord("r", "b")), at = null).acceptedVersions()
                }
                return inner.open(command, location)
            }
        }
        fixture.transport("setup").initializeRepository()
        val a = fixture.sshTransport("a", racing)
        a.preflightScope()
        a.submit(listOf(wireRecord("r", "a")), at = null).acceptedVersions()
        assertEquals(4, pushes.get(), "discovery, refused push, discovery, push")
        assertEquals(2, other.fetchChanges(null).records.size)
    }

    @Test fun sshFailuresSurfaceAsActionableCodes() = withGitFixture { fixture ->
        val transport = fixture.sshTransport()
        for ((failure, expected) in listOf(
            (255 to "Host key verification failed.") to authenticationRequired("git_ssh_host_key_unknown"),
            (255 to "git@x: Permission denied (publickey).") to authenticationRequired("git_ssh_permission_denied"),
            (128 to "ERROR: Repository not found.") to authenticationRequired("git_repository_not_found"),
            (255 to "ssh: connect to host x port 22: Connection refused") to SyncTransportFailure.Unreachable("git_ssh_connection"),
            (127 to "sh: git-upload-pack: command not found") to permanent("git_unsupported_ssh_no_git"),
        )) {
            fixture.sshConnector.failure = failure
            assertTransportFailure(expected, failure.second) { transport.inspectRepository() }
        }
        fixture.sshConnector.failure = null
        assertEquals(GitSyncTransport.RepositoryState.Empty, transport.inspectRepository())
    }

    /** `aMissingSSHExecutableIsReportedNotCrashed`: here, a device without any SSH connection. */
    @Test fun aDeviceWithoutSshReportsIt() = withGitFixture { fixture ->
        val transport = GitSyncTransport(GitSyncTransport.Configuration(fixture.sshRemote(), File(fixture.root, "cache")))
        assertTransportFailure(permanent("git_unsupported_ssh")) { transport.inspectRepository() }
    }
}
