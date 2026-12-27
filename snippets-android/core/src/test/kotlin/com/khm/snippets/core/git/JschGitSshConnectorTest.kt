package com.khm.snippets.core.git

import com.jcraft.jsch.Session
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.MainThreadWatch
import com.khm.snippets.core.git.testing.SoftwareSshSigner
import com.khm.snippets.core.git.testing.SshServer
import com.khm.snippets.core.git.testing.acceptedVersions
import com.khm.snippets.core.git.testing.assertTransportFailure
import com.khm.snippets.core.git.testing.authenticationRequired
import com.khm.snippets.core.git.testing.permanent
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.git.testing.wireRecord
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.Security
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The JSch connector against a real `sshd` on loopback: `GitRealSSHTests` in
 * `Tests/Core/GitSSHTests.swift`, and what the iOS connector promises.
 */
class JschGitSshConnectorTest {
    private val quick = JschGitSshConnector.Timeouts(connect = 2_000, handshake = 1_000, channel = 2_000, keepAlive = 90_000, teardown = 500)

    private fun transport(
        server: SshServer, fixture: GitFixture, name: String, connector: GitSshConnector = server.connector(), repository: File = fixture.bare,
    ) = GitSyncTransport(
        GitSyncTransport.Configuration(
            GitRemote.ssh(server.location(repository), "main"), fixture.cacheDirectory(name), sshConnector = connector,
        ),
    )

    private suspend fun eventually(message: String, condition: () -> Boolean) {
        repeat(200) {
            if (condition()) return
            delay(25)
        }
        throw AssertionError(message)
    }

    @Test fun aDeviceKeySyncsOverSshWithAnHttpsDevice() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val ssh = transport(server, fixture, "ssh")
            val dataset = ssh.initializeRepository()
            val records = List(3) { wireRecord("r", "s$it") }
            ssh.submit(records, at = null).acceptedVersions()
            val https = fixture.transport("https")
            assertEquals(GitSyncTransport.RepositoryState.Library(dataset, GitLibraryMode.ENCRYPTED), https.inspectRepository())
            assertEquals(records.map { it.id }.toSet(), https.fetchChanges(null).records.map { it.id }.toSet())
            ssh.verifyWriteAccess()
        }
    }

    /** Polls reuse one authenticated connection instead of a handshake per request, also side by side. */
    @Test fun connectionsAreSharedBetweenExchanges() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val connector = server.connector()
            val first = transport(server, fixture, "a", connector)
            first.initializeRepository()
            first.preflightScope()
            coroutineScope {
                List(6) { index -> async { transport(server, fixture, "p$index", connector).inspectRepository() } }.awaitAll()
            }
            assertEquals(1, server.logins)
            assertEquals(1, server.signer.signatures.get())
            assertEquals(1, connector.openConnectionCount)
        }
    }

    /** The first connection fails, shows the key's fingerprint, and only confirming exactly it lets the next one through. */
    @Test fun aHostKeyIsTrustedOnlyAfterItWasConfirmed() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            val location = server.location(fixture.bare)
            val ssh = transport(server, fixture, "ssh")
            repeat(2) {
                assertTransportFailure(authenticationRequired("git_ssh_host_key_unknown")) { ssh.inspectRepository() }
            }
            val presented = assertNotNull(server.hostKeyStore.presentedKey(location))
            assertEquals(server.hostKeyFingerprint("ecdsa"), presented.fingerprint)
            assertEquals(server.hostKey("ecdsa"), presented.openSshKey)
            assertNull(presented.publishedBy)
            assertEquals(0, server.signer.signatures.get(), "the device key is not used with a host that is not trusted")
            assertTrue(server.hostKeyStore.trustPresentedKey(location, presented.fingerprint))
            assertEquals(GitSyncTransport.RepositoryState.Empty, ssh.inspectRepository())
        }
    }

    @Test fun aChangedHostKeyIsRefusedUntilItWasConfirmed() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val location = server.location(fixture.bare)
            val connector = server.connector()
            val ssh = transport(server, fixture, "ssh", connector)
            assertEquals(GitSyncTransport.RepositoryState.Empty, ssh.inspectRepository())
            val before = server.trustedKeys.load()

            server.newHostKey("ecdsa")
            server.restart()
            eventually("the old connection ends") { connector.openConnectionCount == 0 }
            repeat(2) {
                assertTransportFailure(authenticationRequired("git_ssh_host_key_changed")) { ssh.inspectRepository() }
            }
            assertEquals(before, server.trustedKeys.load(), "nothing is trusted by itself")
            assertEquals(1, server.signer.signatures.get())
            val presented = assertNotNull(server.hostKeyStore.presentedKey(location))
            assertTrue(presented.replacesTrustedKey)
            server.hostKeyStore.trustPresentedKey(location, presented.fingerprint)
            assertEquals(GitSyncTransport.RepositoryState.Empty, ssh.inspectRepository())
        }
    }

    /**
     * A host with several keys keeps presenting the trusted one, whatever either side would
     * prefer: that a different type could be negotiated is not a changed key.
     */
    @Test fun theTrustedKeyTypeIsAskedForFirst() = withGitFixture { fixture ->
        SshServer(fixture.root, hostKeyTypes = listOf("ed25519", "rsa", "ecdsa")).use { server ->
            for (type in listOf("rsa", "ecdsa")) {
                server.trust(type)
                assertEquals(GitSyncTransport.RepositoryState.Empty, transport(server, fixture, type).inspectRepository(), type)
            }
            // The host no longer has the trusted key: that is a change, and only the user can accept it.
            server.trust("rsa")
            server.removeHostKey("rsa")
            server.restart()
            assertTransportFailure(authenticationRequired("git_ssh_host_key_changed")) { transport(server, fixture, "gone").inspectRepository() }
        }
    }

    /** Trusted keys that cannot be read are not "no keys": the host is not offered for confirmation as a new one. */
    @Test fun unreadableTrustedKeysAreALocalProblem() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            val broken = GitSshHostKeyStore(object : GitSshTrustedKeys {
                override fun load(): Map<String, String> = throw java.io.IOException("unreadable")
                override fun save(keys: Map<String, String>) = Unit
            })
            JschGitSshConnector(server.signer, broken).use { connector ->
                assertTransportFailure(SyncTransportFailure.Unreachable("git_local_storage")) {
                    transport(server, fixture, "ssh", connector).inspectRepository()
                }
            }
        }
    }

    @Test fun anUnknownDeviceKeyIsPermissionDenied() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            server.authorize(SoftwareSshSigner())
            assertTransportFailure(authenticationRequired("git_ssh_permission_denied")) {
                transport(server, fixture, "ssh").inspectRepository()
            }
            server.authorize(server.signer)
            assertEquals(GitSyncTransport.RepositoryState.Empty, transport(server, fixture, "ssh").inspectRepository())
        }
    }

    /** A key store that does not work is not a key the host refused. */
    @Test fun aDeviceKeyThatCannotBeUsedIsReportedAsThat() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val expected = SyncTransportFailure.Unreachable("git_ssh_device_key_unavailable")
            server.signer.failSigning = true
            assertTransportFailure(expected) { transport(server, fixture, "a").inspectRepository() }
            server.signer.failSigning = false
            server.signer.isUnavailable = true
            assertTransportFailure(expected) { transport(server, fixture, "b").inspectRepository() }
        }
    }

    /**
     * Every algorithm this client offers works by itself, so none of them is only for show.
     * These are also what the hosted services accept (see the class comment).
     */
    @Test fun everyOfferedAlgorithmWorks() = withGitFixture { fixture ->
        SshServer(fixture.root, hostKeyTypes = listOf("ecdsa", "rsa")).use { server ->
            val variants = listOf(
                "KexAlgorithms ecdh-sha2-nistp256", "KexAlgorithms ecdh-sha2-nistp384", "KexAlgorithms ecdh-sha2-nistp521",
                "KexAlgorithms diffie-hellman-group14-sha256", "KexAlgorithms diffie-hellman-group16-sha512",
                "KexAlgorithms diffie-hellman-group-exchange-sha256",
                "Ciphers aes256-ctr", "Ciphers aes192-ctr", "Ciphers aes128-ctr",
                "Ciphers aes256-gcm@openssh.com", "Ciphers aes128-gcm@openssh.com",
                "MACs hmac-sha2-256-etm@openssh.com", "MACs hmac-sha2-512-etm@openssh.com", "MACs hmac-sha2-256", "MACs hmac-sha2-512",
                "HostKeyAlgorithms rsa-sha2-512", "HostKeyAlgorithms rsa-sha2-256",
            )
            for (variant in variants) {
                server.trust(if (variant.contains("rsa")) "rsa" else "ecdsa")
                server.restart(listOf(variant))
                assertEquals(GitSyncTransport.RepositoryState.Empty, transport(server, fixture, "v").inspectRepository(), variant)
            }
        }
    }

    /** What `sshd` says was negotiated: a post-quantum hybrid with every server that has one, else what both have. */
    @Test fun theKeyExchangeIsAHybridWhereTheServerHasOne() = withGitFixture { fixture ->
        val classical = "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group16-sha512," +
            "diffie-hellman-group14-sha256,diffie-hellman-group-exchange-sha256"
        val mlkem = "mlkem768x25519-sha256"
        val sntrup = "sntrup761x25519-sha512"
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            suspend fun negotiated(options: List<String>): String {
                server.restart(options)
                val before = server.keyExchanges.size
                assertEquals(GitSyncTransport.RepositoryState.Empty, transport(server, fixture, "kex").inspectRepository(), "$options")
                return server.keyExchanges.drop(before).single()
            }
            assertEquals(mlkem, negotiated(emptyList()), "sshd with its default settings (OpenSSH 9.9 or later)")
            assertEquals(mlkem, negotiated(listOf("KexAlgorithms $classical,$sntrup,$mlkem")), "the client's order decides")
            assertEquals(sntrup, negotiated(listOf("KexAlgorithms $classical,$sntrup")))
            assertEquals("$sntrup@openssh.com", negotiated(listOf("KexAlgorithms $classical,$sntrup@openssh.com")))
            for (only in listOf(mlkem, sntrup, "$sntrup@openssh.com")) assertEquals(only, negotiated(listOf("KexAlgorithms $only")))
            assertEquals("ecdh-sha2-nistp256", negotiated(listOf("KexAlgorithms curve25519-sha256,$classical")))
        }
    }

    /** Android has a provider of the same name, and nothing else here may start using another one. */
    @Test fun bouncyCastleIsNotRegisteredAsAProvider() = withGitFixture { fixture ->
        val before = Security.getProviders().toList()
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            transport(server, fixture, "ssh").inspectRepository()
        }
        assertEquals(before, Security.getProviders().toList())
        assertNull(Security.getProvider("BC"))
    }

    /** The servers this client offers nothing to, reported as what they are. */
    @Test fun serversWithOnlyOtherAlgorithmsAreIncompatible() = withGitFixture { fixture ->
        val expected = permanent("git_unsupported_ssh_algorithms")
        SshServer(fixture.root, hostKeyTypes = listOf("ed25519")).use { server ->
            assertTransportFailure(expected) { transport(server, fixture, "a").inspectRepository() }
        }
        SshServer(fixture.root, options = listOf("KexAlgorithms curve25519-sha256")).use { server ->
            assertTransportFailure(expected) { transport(server, fixture, "b").inspectRepository() }
            server.restart(listOf("Ciphers chacha20-poly1305@openssh.com"))
            assertTransportFailure(expected) { transport(server, fixture, "c").inspectRepository() }
        }
    }

    @Test fun whatTheRemoteCommandSaysIsClassified() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            assertTransportFailure(authenticationRequired("git_repository_not_found")) {
                transport(server, fixture, "a", repository = File(fixture.root, "nothing-here")).inspectRepository()
            }
            server.restart(listOf("ForceCommand /bin/sh -c 'echo \"zsh: command not found: git-upload-pack\" >&2; exit 127'"))
            assertTransportFailure(permanent("git_unsupported_ssh_no_git")) { transport(server, fixture, "b").inspectRepository() }
            // The host allows logins but no commands.
            server.restart(listOf("MaxSessions 0"))
            assertTransportFailure(SyncTransportFailure.Unreachable("git_ssh_connection")) { transport(server, fixture, "c").inspectRepository() }
        }
    }

    /** More than a window and a pipe hold, in both directions. */
    @Test fun largePacksTravelBothWays() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val records = List(24) { WireRecord(UUID.randomUUID(), "r", false, Random.nextBytes(700 * 1024), null) }
            val writer = transport(server, fixture, "writer")
            writer.initializeRepository()
            writer.submit(records, at = null).acceptedVersions()
            val read = transport(server, fixture, "reader").fetchChanges(null).records
            assertEquals(records.map { it.id to it.blob.contentHashCode() }.toSet(), read.map { it.id to it.blob.contentHashCode() }.toSet())
        }
    }

    /** The host closed the pooled connection (a restart, a timeout, a network change): the next exchange logs in again. */
    @Test fun aLostConnectionIsReplaced() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val connector = server.connector()
            val ssh = transport(server, fixture, "ssh", connector)
            ssh.inspectRepository()
            val started = System.nanoTime()
            server.dropConnections()
            // At once, and again once the client has noticed.
            assertEquals(GitSyncTransport.RepositoryState.Empty, ssh.inspectRepository())
            assertTrue(System.nanoTime() - started < 5_000_000_000, "a dead connection is noticed, not waited for")
            server.restart()
            eventually("noticed") { connector.openConnectionCount == 0 }
            assertEquals(GitSyncTransport.RepositoryState.Empty, ssh.inspectRepository())
        }
    }

    @Test fun anUnusedConnectionIsClosed() = withGitFixture { fixture ->
        SshServer(fixture.root).use { server ->
            server.trust("ecdsa")
            val connector = server.connector(JschGitSshConnector.Timeouts(keepAlive = 300))
            val ssh = transport(server, fixture, "ssh", connector)
            ssh.inspectRepository()
            assertEquals(1, connector.openConnectionCount)
            eventually("closed after its idle time") { connector.openConnectionCount == 0 }
            ssh.inspectRepository()
            assertEquals(2, server.logins)
        }
    }

    /** A stalled exchange fails, and the next one does not start on the connection that stalled. */
    @Test fun aStalledExchangeTimesOutAndItsConnectionIsNotReused() = withGitFixture { fixture ->
        SshServer(fixture.root, options = listOf("ForceCommand sleep 60")).use { server ->
            server.trust("ecdsa")
            val connector = server.connector()
            val location = server.location(fixture.bare)
            val client = GitSshClient(GitRemote.ssh(location, "main"), location, connector, idleTimeoutMillis = 400)
            repeat(2) {
                assertEquals(GitRemoteFailure.Unreachable("ssh_timeout"), assertFailsWith { client.discover(GitService.UPLOAD_PACK) })
            }
            assertEquals(2, server.logins)
            eventually("given up connections are closed") { connector.openConnectionCount == 0 }
        }
    }

    @Test fun cancellingAnExchangeReturnsAtOnceAndLeavesTheConnectorUsable() = withGitFixture { fixture ->
        SshServer(fixture.root, options = listOf("ForceCommand sleep 60")).use { server ->
            server.trust("ecdsa")
            val connector = server.connector()
            val ssh = transport(server, fixture, "ssh", connector)
            coroutineScope {
                val running = async { ssh.inspectRepository() }
                eventually("logged in") { server.logins == 1 }
                delay(100)
                running.cancel()
                withTimeout(2_000) { assertFailsWith<CancellationException> { running.await() } }
            }
            server.restart(emptyList())
            assertEquals(GitSyncTransport.RepositoryState.Empty, ssh.inspectRepository())
        }
    }

    /** A port that accepts and then says nothing, says nonsense, or hangs up. */
    @Test fun hostsThatDoNotSpeakSsh() {
        fun serving(talk: (Socket) -> Unit, test: suspend (GitSshLocation) -> Unit) {
            ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { listener ->
                thread(isDaemon = true) {
                    while (true) {
                        val socket = try { listener.accept() } catch (_: java.io.IOException) { break }
                        thread(isDaemon = true) { runCatching { talk(socket) } }
                    }
                }
                runBlocking { test(GitSshLocation("git", "127.0.0.1", listener.localPort, "/a", false)) }
            }
        }
        suspend fun failure(location: GitSshLocation): GitRemoteFailure =
            JschGitSshConnector(SoftwareSshSigner(), GitSshHostKeyStore(GitSshTrustedKeys.InMemory()), quick).use { connector ->
                assertFailsWith { connector.open("git-upload-pack '/a'", location) }
            }

        val silent: (Socket) -> Unit = { Thread.sleep(30_000) }
        serving(silent) { assertEquals(GitRemoteFailure.Unreachable("ssh_timeout"), failure(it)) }
        // One byte at a time would keep a per-read timeout alive for ever.
        serving({ socket -> while (true) { socket.getOutputStream().write('x'.code); Thread.sleep(50) } }) {
            assertEquals(GitRemoteFailure.Unreachable("ssh_timeout"), failure(it))
        }
        serving({ it.close() }) { assertEquals(GitRemoteFailure.Unreachable("ssh_connection"), failure(it)) }
        serving({ socket -> socket.getOutputStream().write("SSH-2.0-x\r\n${"not a packet ".repeat(400)}".toByteArray()); Thread.sleep(30_000) }) {
            assertEquals(GitRemoteFailure.UnsupportedServer("ssh_handshake"), failure(it))
        }
        val closed = ServerSocket(0).use { it.localPort }
        runBlocking {
            assertEquals(GitRemoteFailure.Unreachable("ssh_connection"), failure(GitSshLocation("git", "127.0.0.1", closed, "/a", false)))
            assertEquals(GitRemoteFailure.Unreachable("ssh_connection"), failure(GitSshLocation("git", "no-such-host.invalid", null, "/a", false)))
        }
        // Cancelled while it waits for the host.
        serving(silent) { location ->
            val connector = JschGitSshConnector(SoftwareSshSigner(), GitSshHostKeyStore(GitSshTrustedKeys.InMemory()))
            val waiting = launchedOpen(connector, location)
            delay(200)
            withTimeout(1_000) {
                waiting.cancel()
                waiting.join()
            }
            // And closed while another caller waits: that caller fails, it is not cancelled.
            coroutineScope {
                val other = async { assertFailsWith<GitRemoteFailure> { connector.open("git-upload-pack '/a'", location) } }
                delay(200)
                connector.close()
                assertEquals(GitRemoteFailure.Unreachable("ssh_connection"), withTimeout(2_000) { other.await() })
            }
            assertEquals(GitRemoteFailure.Unreachable("ssh_connection"), assertFailsWith { connector.open("x", location) })
        }
    }

    private fun kotlinx.coroutines.CoroutineScope.launchedOpen(connector: GitSshConnector, location: GitSshLocation) =
        launch { connector.open("git-upload-pack '/a'", location) }

    private suspend fun launchedOpen(connector: GitSshConnector, location: GitSshLocation) =
        kotlinx.coroutines.CoroutineScope(kotlin.coroutines.coroutineContext).launchedOpen(connector, location)

    @Test fun theMainThreadNeverWaitsForTheNetwork() {
        GitFixture().use { fixture ->
            SshServer(fixture.root).use { server ->
                server.trust("ecdsa")
                MainThreadWatch().use { watch ->
                    watch.onMain {
                        val connector = server.connector()
                        val location = server.location(fixture.bare)
                        val channel = connector.open("git-upload-pack '${fixture.bare.path}'", location)
                        channel.close()
                        transport(server, fixture, "main", connector).initializeRepository()
                        connector.close()
                    }
                    assertEquals(emptySet(), watch.heavyWork)
                }
            }
        }
    }

    /**
     * Two failures are told apart by the messages JSch gives its own exceptions, for lack
     * of a type. A JSch update that rewords them must fail here, not in the field.
     */
    @Test fun jschStillUsesTheMessagesFailuresAreRecognizedBy() {
        fun constants(name: String): String =
            Session::class.java.getResourceAsStream("$name.class")!!.readBytes().toString(Charsets.ISO_8859_1)
        assertTrue("failed to send channel request" in constants("Request"))
        assertTrue("channel request: timeout" in constants("Request"))
        assertTrue("Auth fail" in constants("Session") && "Auth cancel" in constants("Session"))
        assertTrue("SSH_MSG_DISCONNECT: " in constants("Session"))
    }
}
