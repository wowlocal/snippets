package com.khm.snippets.core.git.testing

import com.khm.snippets.core.git.GitSshHostKeyStore
import com.khm.snippets.core.git.GitSshLocation
import com.khm.snippets.core.git.GitSshSigner
import com.khm.snippets.core.git.GitSshTrustedKeys
import com.khm.snippets.core.git.JschGitSshConnector
import com.khm.snippets.core.git.OpenSshKeys
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assume

/** A device key in memory, standing in for one in the Android Keystore. */
class SoftwareSshSigner : GitSshSigner {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val signatures = AtomicInteger()

    /** When set, the key is there but signing with it fails. */
    @Volatile var failSigning = false

    /** When set, the key cannot be read at all. */
    @Volatile var isUnavailable = false

    override fun publicPoint(): ByteArray {
        check(!isUnavailable) { "the key store is not available" }
        return OpenSshKeys.point(pair.public as ECPublicKey)
    }

    override fun sign(data: ByteArray): ByteArray {
        signatures.incrementAndGet()
        check(!failSigning) { "the key store refused" }
        return Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(data)
            sign()
        }
    }
}

/**
 * A real, unprivileged `sshd` on loopback serving the current user's files, in a temporary
 * folder of its own: throwaway host keys, a throwaway authorized key (`restrict`, so not
 * even `~/.ssh/rc` runs) and no other way in. The client under test is a library that is
 * given its key and its trusted host keys, so nothing here can reach the user's agent,
 * keys, configuration or `known_hosts`.
 */
class SshServer(
    root: File,
    hostKeyTypes: List<String> = listOf("ecdsa"),
    /** Further `sshd_config` lines. */
    private val options: List<String> = emptyList(),
    val signer: SoftwareSshSigner = SoftwareSshSigner(),
) : Closeable {
    private val directory = File(root, "sshd-${counter.incrementAndGet()}").apply { mkdirs() }
    private val log = File(directory, "sshd.log")
    private val hostKeys = LinkedHashMap<String, File>()
    val port: Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
    private var process: Process? = null

    /** What the device under test trusts. */
    val trustedKeys = GitSshTrustedKeys.InMemory()
    val hostKeyStore = GitSshHostKeyStore(trustedKeys)
    private val connectors = ArrayList<Closeable>()

    init {
        Assume.assumeTrue("sshd is not installed", File(SSHD).canExecute() && File(KEYGEN).canExecute())
        authorize(signer)
        hostKeyTypes.forEach { newHostKey(it) }
        start()
    }

    fun authorize(signer: GitSshSigner?) {
        val line = signer?.let { "restrict ${OpenSshKeys.publicKeyLine(it.publicPoint(), "test-device")}\n" } ?: ""
        File(directory, "authorized_keys").writeText(line)
    }

    /** Creates, or replaces, the host key of one type. Takes effect with [restart]. */
    fun newHostKey(type: String) {
        val file = File(directory, "host_$type")
        file.delete()
        File(file.path + ".pub").delete()
        run(KEYGEN, "-q", "-t", type, "-N", "", "-C", "host", "-f", file.path)
        hostKeys[type] = file
    }

    fun removeHostKey(type: String) {
        hostKeys.remove(type)
    }

    /** `<type> <base64>` of one of this server's host keys. */
    fun hostKey(type: String): String =
        File(hostKeys.getValue(type).path + ".pub").readText().split(' ').take(2).joinToString(" ")

    /** `ssh-keygen -lf`: the fingerprint as a person would read it on the server. */
    fun hostKeyFingerprint(type: String): String = run(KEYGEN, "-lf", hostKeys.getValue(type).path + ".pub").split(' ')[1]

    fun trust(type: String) {
        trustedKeys.save(mapOf("[127.0.0.1]:$port" to hostKey(type)))
    }

    fun restart(options: List<String> = this.options) {
        stop()
        start(options)
    }

    private fun start(options: List<String> = this.options) {
        val configuration = File(directory, "sshd_config")
        configuration.writeText(
            (
                listOf("Port $port", "ListenAddress 127.0.0.1") + hostKeys.values.map { "HostKey ${it.path}" } + listOf(
                    "PidFile $directory/sshd.pid",
                    "AuthorizedKeysFile $directory/authorized_keys",
                    "AllowUsers ${System.getProperty("user.name")}",
                    "PasswordAuthentication no",
                    "KbdInteractiveAuthentication no",
                    "UsePAM no",
                    "StrictModes no",
                    "PermitUserRC no",
                    "PermitUserEnvironment no",
                    "SetEnv GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null",
                    "LogLevel DEBUG1",
                ) + options
                ).joinToString("\n", postfix = "\n"),
        )
        val builder = ProcessBuilder(SSHD, "-D", "-e", "-f", configuration.path)
            .redirectError(ProcessBuilder.Redirect.appendTo(log))
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.environment().clear()
        builder.environment()["PATH"] = "/usr/bin:/bin"
        val started = builder.start()
        process = started
        repeat(200) {
            if (!started.isAlive) error("sshd did not start: ${log.readText()}")
            if (accepts()) return
            Thread.sleep(25)
        }
        error("sshd does not answer")
    }

    /** Ends the server and every connection it has. */
    fun stop() {
        val running = process ?: return
        running.descendants().forEach { it.destroyForcibly() }
        running.destroy()
        if (!running.waitFor(5, TimeUnit.SECONDS)) running.destroyForcibly()
        process = null
    }

    /** Drops every connection; the server goes on listening. */
    fun dropConnections() {
        process?.descendants()?.forEach { it.destroyForcibly() }
    }

    /** How many times a client has logged in. */
    val logins: Int get() = log.readLines().count { it.contains("Accepted publickey") }

    /** The key exchange algorithm of every connection so far, as `sshd` reports it. */
    val keyExchanges: List<String> get() = Regex("kex: algorithm: (\\S+)").findAll(log.readText()).map { it.groupValues[1] }.toList()

    fun location(repository: File): GitSshLocation =
        GitSshLocation(System.getProperty("user.name"), "127.0.0.1", port, repository.path, scpStyle = false)

    fun connector(timeouts: JschGitSshConnector.Timeouts = JschGitSshConnector.Timeouts()): JschGitSshConnector =
        JschGitSshConnector(signer, hostKeyStore, timeouts).also { connectors.add(it) }

    override fun close() {
        connectors.forEach { it.close() }
        stop()
    }

    private fun accepts(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
        true
    } catch (_: java.io.IOException) {
        false
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).also { it.environment().clear() }.start()
        process.outputStream.close()
        val output = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "${command.first()} failed: $output" }
        return output
    }

    private companion object {
        const val SSHD = "/usr/sbin/sshd"
        const val KEYGEN = "/usr/bin/ssh-keygen"
        val counter = AtomicInteger()
    }
}
