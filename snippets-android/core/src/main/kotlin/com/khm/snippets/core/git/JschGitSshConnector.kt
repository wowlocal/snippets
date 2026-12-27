package com.khm.snippets.core.git

import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.Identity
import com.jcraft.jsch.IdentityRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchAlgoNegoFailException
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SocketFactory
import com.jcraft.jsch.UserInfo
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Vector
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * SSH through JSch, authenticated with this device's own key ([GitSshSigner]) and
 * accepting only host keys the user confirmed ([GitSshHostKeyStore]). The counterpart of
 * the iOS app's `GitNIOSSHConnector`.
 *
 * One authenticated connection per account and host is kept open for a while and each git
 * exchange runs on its own exec channel over it, so a poll does not pay a full SSH
 * handshake. JSch blocks, so everything that touches a connection runs on `ioDispatcher`
 * or on the connection's own reader thread; [open] never blocks its caller and gives up at
 * once when it is cancelled.
 *
 * JSch is given nothing of the user's: no `~/.ssh`, agent, `known_hosts`, configuration
 * file, password or prompt, and no logger. Nothing a server sends is kept; failures leave
 * as closed [GitRemoteFailure] codes.
 *
 * ## Algorithms
 *
 * The offer is a fixed list that works the same on every Android version from API 28, rather
 * than whatever JSch finds at run time, so that a host presents the same key on every device.
 *
 * Key exchange is a post-quantum hybrid where the host has one: ML-KEM-768 with X25519, else
 * Streamlined NTRU Prime 761 with X25519. NIST ECDH and classic Diffie-Hellman follow for
 * hosts without. The first of this list that the host also has is used, and the signed
 * handshake covers both lists, so nobody in between can take the hybrid out. The hybrids are
 * JSch's, over Bouncy Castle's lightweight classes. Those are called directly: Bouncy Castle
 * is never registered as a security provider, and everything else (ECDH, host key signatures,
 * AES, HMAC, SHA-2) stays with the platform's own.
 *
 * Host keys are ECDSA and RSA (SHA-2), ciphers AES-CTR and AES-GCM. GitHub, GitLab, Codeberg
 * and Bitbucket all accept the offer, and so do OpenSSH and Gitea with their default settings.
 *
 * What it cannot reach is a server restricted to Ed25519 host keys, to plain curve25519 key
 * exchange, or to ChaCha20-Poly1305: `UnsupportedServer("ssh_algorithms")`, for which setup
 * recommends the HTTPS address.
 */
class JschGitSshConnector(
    private val signer: GitSshSigner,
    private val hostKeys: GitSshHostKeyStore,
    private val timeouts: Timeouts = Timeouts(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : GitSshConnector, Closeable {

    /** All in milliseconds. How long an exchange may stall is [GitSshExchangeRunner]'s business. */
    class Timeouts(
        /** For the TCP connection, over all of a host's addresses. */
        val connect: Long = 20_000,
        /** For the SSH handshake and authentication after it. */
        val handshake: Long = 30_000,
        /** For the exec channel. A connection that died unnoticed never answers. */
        val channel: Long = 15_000,
        /** How long an unused connection stays open: a little longer than the 60-second poll. */
        val keepAlive: Long = 90_000,
        /** For taking down a channel politely before its connection is cut. */
        val teardown: Long = 2_000,
    )

    private sealed class Attempt {
        class Connected(val connection: Connection) : Attempt()
        class Failed(val failure: GitRemoteFailure) : Attempt()
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()

    /** Shared connections (or attempts at one) by everything that decides who we are to whom. */
    private val connections = HashMap<String, Deferred<Attempt>>()

    /** Every connection not yet closed, shared or already retired. */
    private val live = HashSet<Connection>()
    private var isClosed = false

    /** Connections currently shared, for tests. */
    internal val openConnectionCount: Int get() = synchronized(lock) { connections.size }

    override suspend fun open(command: String, location: GitSshLocation): GitSshChannel {
        val key = "${location.user ?: DEFAULT_USER}@${GitSshHostKeyStore.hostId(location)}"
        repeat(2) {
            val connection = connection(key, location)
            // Null: it was gone before the channel opened, so nothing was sent and it is
            // safe to try once more on a fresh connection.
            connection.openChannel(command)?.let { return it }
            forget(key, connection)
        }
        throw GitRemoteFailure.Unreachable("ssh_connection")
    }

    /** Closes every connection. Exchanges still running fail; later ones are refused. */
    override fun close() {
        val remaining = synchronized(lock) {
            isClosed = true
            connections.clear()
            live.toList()
        }
        scope.launch { remaining.forEach { it.cut() } }.invokeOnCompletion { scope.cancel() }
    }

    /** A connection with one use reserved on it. */
    private suspend fun connection(key: String, location: GitSshLocation): Connection {
        repeat(2) {
            // Concurrent exchanges wait for one connection attempt instead of racing.
            val shared = synchronized(lock) {
                if (isClosed) throw GitRemoteFailure.Unreachable("ssh_connection")
                connections.getOrPut(key) { scope.async { connect(key, location) } }
            }
            when (val attempt = shared.result()) {
                is Attempt.Failed -> {
                    forget(key, shared)
                    throw attempt.failure
                }
                is Attempt.Connected -> {
                    if (attempt.connection.reserve()) return attempt.connection
                    forget(key, shared)
                }
            }
        }
        throw GitRemoteFailure.Unreachable("ssh_connection")
    }

    /** Awaits work of this connector's own scope, which ends when the connector is closed. */
    private suspend fun <T> Deferred<T>.result(): T = try {
        await()
    } catch (cancellation: CancellationException) {
        // The caller's own cancellation passes; the connector's is a lost connection.
        currentCoroutineContext().ensureActive()
        throw GitRemoteFailure.Unreachable("ssh_connection")
    }

    private fun forget(key: String, shared: Deferred<Attempt>) = synchronized(lock) {
        // Never the connection that has already replaced this one.
        if (connections[key] === shared) connections.remove(key)
    }

    private fun forget(key: String, connection: Connection) = synchronized(lock) {
        val current = connections[key]
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        if (current != null && current.isCompleted && !current.isCancelled &&
            (current.getCompleted() as? Attempt.Connected)?.connection === connection
        ) {
            connections.remove(key)
        }
    }

    /** Runs on `ioDispatcher`. */
    private fun connect(key: String, location: GitSshLocation): Attempt {
        val identity = try {
            DeviceIdentity(OpenSshKeys.publicKeyBlob(signer.publicPoint()), signer)
        } catch (_: Exception) {
            return Attempt.Failed(GitRemoteFailure.Unreachable("ssh_device_key_unavailable"))
        }
        val connection = Connection(key, location, identity)
        synchronized(lock) {
            if (isClosed) return Attempt.Failed(GitRemoteFailure.Unreachable("ssh_connection"))
            live.add(connection)
        }
        val failure = connection.connect() ?: return Attempt.Connected(connection)
        connection.cut()
        return Attempt.Failed(failure)
    }

    /** One SSH connection that git exchanges share, one exec channel each. */
    private inner class Connection(
        private val key: String,
        private val location: GitSshLocation,
        private val identity: DeviceIdentity,
    ) {
        private val hostId = GitSshHostKeyStore.hostId(location)
        private val hostKeyCheck = HostKeyCheck(hostId)
        private val wire = Wire()

        @Volatile private var timedOut = false
        private lateinit var session: Session

        // Guarded by `this`.
        private var running = 0
        private var retired = false
        private var idleClose: Job? = null
        private val channels = HashSet<Channel>()

        /** The whole handshake; null when it succeeded. Blocks. */
        fun connect(): GitRemoteFailure? {
            var deadline: Job? = null
            return try {
                session = newSession()
                session.setSocketFactory(object : SocketFactory by wire {
                    override fun createSocket(host: String, port: Int): Socket {
                        val socket = wire.createSocket(host, port)
                        // JSch's own timeout is per read; a host that trickles would hold it for ever.
                        deadline = scope.launch {
                            delay(timeouts.handshake)
                            timedOut = true
                            wire.cut()
                        }
                        return socket
                    }
                })
                session.connect(timeouts.handshake.toInt())
                synchronized(this) { scheduleIdleClose() }
                null
            } catch (error: Exception) {
                failure(error)
            } catch (_: LinkageError) {
                // An algorithm this platform turned out not to have.
                GitRemoteFailure.UnsupportedServer("ssh_handshake")
            } finally {
                deadline?.cancel()
            }
        }

        private fun newSession(): Session {
            val jsch = JSch()
            jsch.identityRepository = identity.repository
            jsch.hostKeyRepository = hostKeyCheck
            val session = jsch.getSession(
                location.user ?: DEFAULT_USER, location.host, location.port ?: GitSshHostKeyStore.DEFAULT_PORT,
            )
            // The name the host key is looked up by, whatever JSch would derive.
            session.setHostKeyAlias(hostId)
            for ((name, value) in SETTINGS) session.setConfig(name, value)
            session.setConfig("server_host_key", hostKeyAlgorithms(hostKeyCheck.trustedKeyType()))
            session.setDaemonThread(true)
            session.setThreadFactory { work ->
                Thread {
                    // JSch names the thread after the host.
                    Thread.currentThread().name = "git-ssh"
                    try {
                        work.run()
                    } finally {
                        ended()
                    }
                }
            }
            return session
        }

        /**
         * What a failed handshake means. JSch's messages quote the server and are never
         * kept; the two it is recognized by here are its own constants.
         */
        private fun failure(error: Exception): GitRemoteFailure = when {
            hostKeyCheck.failure != null -> hostKeyCheck.failure!!
            identity.failed -> GitRemoteFailure.Unreachable("ssh_device_key_unavailable")
            timedOut || generateSequence<Throwable>(error) { it.cause }.any { it is SocketTimeoutException } ->
                GitRemoteFailure.Unreachable(if (wire.connected) "ssh_timeout" else "ssh_connection")
            !wire.connected -> GitRemoteFailure.Unreachable("ssh_connection")
            error is JSchAlgoNegoFailException -> GitRemoteFailure.UnsupportedServer("ssh_algorithms")
            // Before the authentication result: JSch reports a connection that drops
            // while it authenticates as a refused key.
            wire.lost -> GitRemoteFailure.Unreachable("ssh_connection")
            // The one key this device has was refused, or keys are not accepted at all.
            error is JSchException && error.message.orEmpty().startsWith("Auth ") -> GitRemoteFailure.SshPermissionDenied()
            error is JSchException && error.message.orEmpty().startsWith("SSH_MSG_DISCONNECT") ->
                GitRemoteFailure.Unreachable("ssh_connection")
            else -> GitRemoteFailure.UnsupportedServer("ssh_handshake")
        }

        /** Counts one more exchange, unless the connection takes no new ones. */
        @Synchronized
        fun reserve(): Boolean {
            if (retired || !session.isConnected) return false
            running += 1
            idleClose?.cancel()
            idleClose = null
            return true
        }

        /** Opens an exec channel on a reserved connection. Null when the connection was no good. */
        suspend fun openChannel(command: String): GitSshChannel? {
            val channel = Channel(this)
            synchronized(this) { channels.add(channel) }
            val opening = scope.async { channel.start(session, command, timeouts.channel.toInt()) }
            val opened = try {
                opening.result()
            } catch (error: Exception) {
                channel.close()
                throw error
            }
            when (opened) {
                Opened.YES -> return channel
                Opened.NOTHING_SENT -> channel.close()
                Opened.REFUSED -> {
                    channel.close()
                    throw GitRemoteFailure.UnsupportedServer("ssh_exec")
                }
                Opened.UNANSWERED -> {
                    channel.close()
                    throw GitRemoteFailure.Unreachable("ssh_timeout")
                }
            }
            return null
        }

        /**
         * Takes a finished channel down. One that was given up (cancelled, stalled, too
         * much output, not opened) also retires the connection: it may be wedged, so no new
         * exchange starts on it, while the others on it finish.
         */
        fun release(channel: Channel, gaveUp: Boolean) {
            if (gaveUp) synchronized(this) { retired = true }
            scope.launch {
                val teardown = scope.launch { channel.disconnect() }
                // It writes to the socket, which blocks when the host has stopped reading.
                if (withTimeoutOrNull(timeouts.teardown) { teardown.join() } == null) cut()
                finished(channel)
            }
        }

        private fun finished(channel: Channel) {
            val close = synchronized(this) {
                channels.remove(channel)
                running -= 1
                if (running == 0 && !retired) scheduleIdleClose()
                running == 0 && retired
            }
            if (close) cut()
        }

        private fun scheduleIdleClose() {
            idleClose?.cancel()
            idleClose = scope.launch {
                delay(timeouts.keepAlive)
                val close = synchronized(this@Connection) {
                    if (running == 0) retired = true
                    running == 0
                }
                if (close) cut()
            }
        }

        /** The reader thread has ended: the host closed the connection, or it was cut. */
        private fun ended() {
            val waiting = synchronized(this) {
                retired = true
                channels.toList()
            }
            waiting.forEach { it.connectionEnded() }
            gone()
        }

        /** Closes the socket, which ends every blocked read and write on it. Blocks briefly. */
        fun cut() {
            synchronized(this) { retired = true }
            wire.cut()
            if (::session.isInitialized) session.disconnect()
            gone()
        }

        private fun gone() {
            forget(key, this)
            synchronized(lock) { live.remove(this) }
        }
    }

    private enum class Opened { YES, NOTHING_SENT, REFUSED, UNANSWERED }

    private class Channel(private val connection: Connection) : GitSshChannel {
        /** Set when JSch closes the channel's streams: the host is done with it, or the connection ended. */
        private val finished = CompletableDeferred<Unit>()
        private val closed = AtomicBoolean()
        private val output = SshChannelPipe(OUTPUT_BUFFER_BYTES)
        private val errors = SshChannelPipe(ERROR_BUFFER_BYTES, dropsWhenFull = true) { finished.complete(Unit) }

        @Volatile private var exec: ChannelExec? = null

        override val stdout: InputStream get() = output.source
        override val stderr: InputStream get() = errors.source
        override lateinit var stdin: OutputStream
            private set

        /** Blocks until the channel is open and the host has accepted the command, or not. */
        fun start(session: Session, command: String, timeoutMillis: Int): Opened {
            val exec = try {
                (session.openChannel("exec") as ChannelExec?) ?: return Opened.NOTHING_SENT
            } catch (_: JSchException) {
                return Opened.NOTHING_SENT
            }
            exec.setCommand(command.toByteArray(Charsets.UTF_8))
            exec.setPty(false)
            exec.setAgentForwarding(false)
            // Where what the host sends goes, and (the getter is another stream) what to
            // write to it. JSch's own piped streams are not used; see [SshChannelPipe].
            exec.setInputStream(null)
            exec.setOutputStream(output.sink)
            exec.setErrStream(errors.sink)
            stdin = exec.getOutputStream()
            this.exec = exec
            if (closed.get()) return Opened.NOTHING_SENT
            return try {
                exec.connect(timeoutMillis)
                Opened.YES
            } catch (error: JSchException) {
                // JSch's own constants. Anything else happened before the command was sent.
                when (error.message) {
                    "failed to send channel request" -> Opened.REFUSED
                    "channel request: timeout" -> Opened.UNANSWERED
                    else -> Opened.NOTHING_SENT
                }
            }
        }

        override suspend fun exitStatus(): Int? {
            finished.await()
            return exec?.exitStatus?.takeIf { it >= 0 }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val gaveUp = !finished.isCompleted
            output.source.close()
            errors.source.close()
            finished.complete(Unit)
            connection.release(this, gaveUp)
        }

        fun disconnect() {
            exec?.disconnect()
        }

        /** JSch closes the streams of channels that were open; one still opening waits for an answer. */
        fun connectionEnded() {
            output.sink.close()
            errors.sink.close()
            val exec = exec ?: return
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            synchronized(exec) { (exec as Object).notifyAll() }
        }
    }

    /** The TCP connection, which can be cut from any thread, and what became of it. */
    private inner class Wire : SocketFactory {
        @Volatile private var socket: Socket? = null

        @Volatile private var isCut = false

        @Volatile var connected = false
            private set

        /** The stream ended or failed underneath the protocol. */
        @Volatile var lost = false
            private set

        override fun createSocket(host: String, port: Int): Socket {
            val deadline = System.nanoTime() + timeouts.connect * 1_000_000
            var failure: IOException? = null
            // Every address in turn: a host with an unreachable IPv6 address still has its IPv4 one.
            for (address in InetAddress.getAllByName(host)) {
                val remaining = (deadline - System.nanoTime()) / 1_000_000
                if (remaining <= 0) break
                val socket = Socket()
                this.socket = socket
                if (isCut) throw IOException("closed").also { socket.close() }
                try {
                    socket.connect(InetSocketAddress(address, port), minOf(remaining, ADDRESS_TIMEOUT).toInt())
                    connected = true
                    return socket
                } catch (error: IOException) {
                    socket.close()
                    failure = error
                }
            }
            throw failure ?: IOException("no address answered")
        }

        fun cut() {
            isCut = true
            try {
                socket?.close()
            } catch (_: IOException) {
                // Closed is all it needs to be.
            }
        }

        override fun getInputStream(socket: Socket): InputStream {
            val stream = socket.getInputStream().buffered()
            return object : InputStream() {
                override fun read(): Int = noting { stream.read() }
                override fun read(target: ByteArray, offset: Int, length: Int): Int = noting { stream.read(target, offset, length) }
                override fun close() = stream.close()
            }
        }

        override fun getOutputStream(socket: Socket): OutputStream {
            val stream = socket.getOutputStream()
            return object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    noting {
                        stream.write(bytes, offset, length)
                        0
                    }
                }

                override fun close() = stream.close()
            }
        }

        private inline fun noting(operation: () -> Int): Int = try {
            operation().also { if (it < 0) lost = true }
        } catch (error: IOException) {
            lost = true
            throw error
        }
    }

    /** Answers JSch from [GitSshHostKeyStore] and remembers why a key was refused. */
    private inner class HostKeyCheck(private val hostId: String) : HostKeyRepository {
        @Volatile var failure: GitRemoteFailure? = null
            private set

        fun trustedKeyType(): String? = try {
            hostKeys.trustedKeyType(hostId)
        } catch (_: IOException) {
            null
        }

        override fun check(host: String, key: ByteArray): Int = try {
            when (hostKeys.check(hostId, OpenSshKeys.keyText(key))) {
                GitSshHostKeyStore.Verdict.TRUSTED -> HostKeyRepository.OK
                GitSshHostKeyStore.Verdict.UNKNOWN -> refuse(GitRemoteFailure.SshHostKeyUnknown(), HostKeyRepository.NOT_INCLUDED)
                GitSshHostKeyStore.Verdict.CHANGED -> refuse(GitRemoteFailure.SshHostKeyChanged(), HostKeyRepository.CHANGED)
            }
        } catch (_: Exception) {
            // Which keys are trusted could not be read: that is not "none".
            refuse(GitRemoteFailure.Unreachable("local_storage"), HostKeyRepository.NOT_INCLUDED)
        }

        private fun refuse(reason: GitRemoteFailure, verdict: Int): Int {
            failure = reason
            return verdict
        }

        // JSch may ask which keys it knows, to word a message. It is told nothing, and
        // nothing it learns is stored: only the user trusts a key.
        override fun getHostKey(): Array<HostKey> = emptyArray()
        override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
        override fun getKnownHostsRepositoryID(): String = "snippets"
        override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
        override fun remove(host: String?, type: String?) = Unit
        override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
    }

    /** The device key as JSch sees it: a public blob and a function that signs. */
    private class DeviceIdentity(private val blob: ByteArray, private val signer: GitSshSigner) : Identity {
        @Volatile var failed = false
            private set

        override fun getPublicKeyBlob(): ByteArray = blob.copyOf()
        override fun getAlgName(): String = OpenSshKeys.ECDSA_P256
        override fun getName(): String = "device"
        override fun isEncrypted(): Boolean = false
        override fun setPassphrase(passphrase: ByteArray?): Boolean = true
        override fun clear() = Unit

        /** Null makes JSch go on without a signature; [failed] then says why the login failed. */
        override fun getSignature(data: ByteArray): ByteArray? = try {
            OpenSshKeys.signatureBlob(signer.sign(data))
        } catch (_: Exception) {
            failed = true
            null
        }

        /** Offers exactly this key, never one from `~/.ssh`. */
        val repository: IdentityRepository = object : IdentityRepository {
            override fun getName(): String = "device"
            override fun getStatus(): Int = IdentityRepository.RUNNING
            override fun getIdentities(): Vector<Identity> = Vector(listOf<Identity>(this@DeviceIdentity))
            override fun add(identity: ByteArray?): Boolean = false
            override fun remove(blob: ByteArray?): Boolean = false
            override fun removeAll() = Unit
        }
    }

    private companion object {
        const val DEFAULT_USER = "git"
        const val OUTPUT_BUFFER_BYTES = 1024 * 1024
        const val ERROR_BUFFER_BYTES = 64 * 1024
        const val ADDRESS_TIMEOUT = 10_000L

        const val CIPHERS = "aes256-ctr,aes192-ctr,aes128-ctr,aes256-gcm@openssh.com,aes128-gcm@openssh.com"
        const val MACS = "hmac-sha2-256-etm@openssh.com,hmac-sha2-512-etm@openssh.com,hmac-sha2-256,hmac-sha2-512"

        /** Everything JSch would otherwise take from its process-wide defaults and system properties. */
        val SETTINGS = mapOf(
            "StrictHostKeyChecking" to "yes",
            "PreferredAuthentications" to "publickey",
            "PubkeyAcceptedAlgorithms" to OpenSshKeys.ECDSA_P256,
            "MaxAuthTries" to "1",
            // Post-quantum hybrids first. `@openssh.com` is the name OpenSSH before 9.9 knows the second one by.
            "kex" to "mlkem768x25519-sha256,sntrup761x25519-sha512,sntrup761x25519-sha512@openssh.com," +
                "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
                "diffie-hellman-group16-sha512,diffie-hellman-group14-sha256,diffie-hellman-group-exchange-sha256",
            // By name, because JSch would choose by Java version: the same code on a device as in the tests.
            "mlkem768" to "com.jcraft.jsch.bc.MLKEM768",
            "sntrup761" to "com.jcraft.jsch.bc.SNTRUP761",
            "xdh" to "com.jcraft.jsch.bc.XDH",
            "cipher.c2s" to CIPHERS,
            "cipher.s2c" to CIPHERS,
            "mac.c2s" to MACS,
            "mac.s2c" to MACS,
            "compression.c2s" to "none",
            "compression.s2c" to "none",
            // The lists above need no probing, and the trusted key's type is put first here.
            "CheckKexes" to "",
            "CheckCiphers" to "",
            "CheckMacs" to "",
            "CheckSignatures" to "",
            "prefer_known_host_key_types" to "no",
        )

        /** Host key algorithms, by the type name their keys carry. */
        val HOST_KEY_ALGORITHMS = listOf(
            "ecdsa-sha2-nistp256" to "ecdsa-sha2-nistp256",
            "ecdsa-sha2-nistp384" to "ecdsa-sha2-nistp384",
            "ecdsa-sha2-nistp521" to "ecdsa-sha2-nistp521",
            "ssh-rsa" to "rsa-sha2-512",
            "ssh-rsa" to "rsa-sha2-256",
        )

        /** The type of the trusted key first: a host with several keys must go on presenting that one. */
        fun hostKeyAlgorithms(trustedType: String?): String =
            HOST_KEY_ALGORITHMS.sortedByDescending { it.first == trustedType }.joinToString(",") { it.second }
    }
}
