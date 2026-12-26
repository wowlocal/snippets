package com.khm.snippets.android.testing

import com.khm.snippets.android.platform.security.SecretStore
import com.khm.snippets.core.icloud.CloudKitHttpEngine
import com.khm.snippets.core.icloud.CloudKitHttpRequest
import com.khm.snippets.core.icloud.CloudKitHttpResponse
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.vault.VaultFileIo
import com.khm.snippets.core.vault.VaultKeyStore
import java.io.File

/** The process has ended. An [Error], as nothing in the app may recover from it. */
class ProcessDeath : Error("the process died here")

/**
 * Ends a process at one of its durable steps: a file replaced or removed, a secret or a vault key
 * stored or removed, a request that has reached Apple. Afterwards nothing it does counts any more,
 * so what its `catch` and `finally` blocks would still repair is not repaired. The next process
 * gets a [PowerCut] of its own.
 */
class PowerCut {
    /** The steps so far, by name. Only names: a test prints them. */
    val log = ArrayList<String>()
    private var last = Int.MAX_VALUE
    private var diesAfter = false
    private var first = 0

    @Volatile var hasDied = false
        private set

    /** Die at the [step]th step from now, counted from 1, when it is done or just before. */
    @Synchronized
    fun dieAt(step: Int, after: Boolean) {
        first = log.size
        last = first + step
        diesAfter = after
    }

    /** @return the names of what [action] did. */
    suspend fun stepsOf(action: suspend () -> Unit): List<String> {
        val before = log.size
        action()
        return log.drop(before)
    }

    @Synchronized
    private fun begin(name: String) {
        if (hasDied) throw ProcessDeath()
        log += name
        if (log.size == last && !diesAfter) die()
    }

    @Synchronized
    private fun end(number: Int) {
        if (number == last && diesAfter) die()
    }

    private fun die(): Nothing {
        hasDied = true
        throw ProcessDeath()
    }

    private inline fun <T> step(name: String, action: () -> T): T {
        begin(name)
        val number = log.size
        return action().also { end(number) }
    }

    fun files(real: DurableFileIo = DurableFileIo.Default): DurableFileIo = object : DurableFileIo by real {
        override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) =
            step("write ${destination.name}") { real.writeAtomically(data, destination, temporaryDirectory) }
        override fun removeDurably(file: File) = step("remove ${file.name}") { real.removeDurably(file) }
        override fun moveAside(source: File, destination: File) = step("move ${source.name}") { real.moveAside(source, destination) }
    }

    fun vaultFiles(real: VaultFileIo = VaultFileIo.Default): VaultFileIo = object : VaultFileIo by real {
        override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) =
            step("write ${destination.name}") { real.writeAtomically(data, destination, temporaryDirectory) }
        override fun removeDurably(file: File) = step("remove ${file.name}") { real.removeDurably(file) }
    }

    fun keys(real: VaultKeyStore): VaultKeyStore = object : VaultKeyStore by real {
        override fun store(key: ByteArray, keyId: String) = step("store vault key") { real.store(key, keyId) }
        override fun addIfAbsent(key: ByteArray, keyId: String) = step("store vault key") { real.addIfAbsent(key, keyId) }
        override fun delete(keyId: String) = step("delete vault key") { real.delete(keyId) }
    }

    fun secrets(real: SecretStore): SecretStore = object : SecretStore by real {
        override fun write(name: String, value: ByteArray) = step("write secret $name") { real.write(name, value) }
        override fun remove(name: String) = step("remove secret $name") { real.remove(name) }
    }

    /** A request whose answer is lost has still changed something on the other side. */
    fun engine(real: CloudKitHttpEngine): CloudKitHttpEngine = object : CloudKitHttpEngine {
        override suspend fun execute(request: CloudKitHttpRequest, maximumBodyBytes: Long): CloudKitHttpResponse =
            step("send ${request.url.substringBefore('?').substringAfterLast("production/")}") { real.execute(request, maximumBodyBytes) }
    }
}
