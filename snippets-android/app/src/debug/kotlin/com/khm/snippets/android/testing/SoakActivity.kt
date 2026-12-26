package com.khm.snippets.android.testing

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.AppDiagnostics
import com.khm.snippets.android.app.CoreBackends
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.VaultKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random

/**
 * Debug builds: edits a library of its own as fast as it can, until `scripts/kill-soak.sh` ends the
 * process at a random moment. Every start first checks that nothing which was acknowledged before
 * the kill is missing, and that nothing is there twice.
 *
 * A ledger beside the library says what was asked (`?`, before) and what was acknowledged (`!`,
 * after a successful flush). The library has to be what the acknowledged steps made, with or
 * without the one step that was under way.
 *
 * Extras: `crash-after-ms` ends the process with an exception instead; `restart` starts over.
 */
class SoakActivity : Activity() {
    private class Row(val body: String, val isSecure: Boolean) {
        override fun equals(other: Any?) = other is Row && other.body == body && other.isSecure == isSecure
        override fun hashCode() = body.hashCode()
        override fun toString() = if (isSecure) "[$body]" else body
    }

    private lateinit var container: AppContainer
    private lateinit var ledger: RandomAccessFile

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this)
        setContentView(text)
        val folder = File(cacheDir, "Soak")
        if (intent.getBooleanExtra("restart", false)) folder.deleteRecursively()
        folder.mkdirs()
        val crashAfter = intent.getIntExtra("crash-after-ms", 0)
        val diagnostics = FakeDiagnosticsArchive()
        container = AppContainer(this, memoryDiagnostics = AppDiagnostics(diagnostics, diagnostics)) { services ->
            CoreBackends(services, root = File(folder, "Library"), vaultKeys = FileKeys(File(folder, "keys")))
        }
        container.authenticator.scripted = FakeDeviceAuthenticator()
        container.open()
        container.appScope.launch(Dispatchers.Default) {
            ledger = RandomAccessFile(File(folder, "ledger"), "rw")
            val report = check()
            Log.i(TAG, report)
            runOnUiThread { text.text = report }
            if (!report.startsWith("OK")) return@launch
            if (crashAfter > 0) {
                launch {
                    delay(crashAfter.toLong())
                    throw IllegalStateException("a crash for the soak test")
                }
            }
            edit()
        }
    }

    private suspend fun check(): String {
        val snapshot = container.library.snapshot.first { it.availability != LibraryAvailability.Loading }
        val lines = File(cacheDir, "Soak/ledger").readLines()
        // The last line may be cut off by the kill.
        val steps = lines.filter { it.startsWith("? ") && it.endsWith(" .") }.map { it.split(' ') }
        val acknowledged = lines.count { it == "! ." }
        val expected = LinkedHashMap<String, Row>()
        steps.take(acknowledged).forEach { apply(it, expected) }
        val withNext = LinkedHashMap(expected)
        steps.drop(acknowledged).forEach { apply(it, withNext) }
        val found = LinkedHashMap<String, Row>()
        for (entry in snapshot.entries) {
            val before = found.put(entry.snippet.name, Row(bodyOf(entry) ?: return "FAIL a body cannot be opened", entry.isSecure))
            if (before != null) return "FAIL ${entry.snippet.name} is there twice"
        }
        if (found != expected && found != withNext) return "FAIL after $acknowledged steps: expected $expected or $withNext, found $found"
        // What was under way is settled now, one way or the other.
        ledger.setLength(0)
        for ((name, row) in found) {
            write("? create $name ${row.body} .")
            write("! .")
            if (row.isSecure) {
                write("? secure $name - .")
                write("! .")
            }
        }
        return "OK $acknowledged steps, ${found.size} snippets, ${found.values.count { it.isSecure }} secure, next=${found != expected}"
    }

    private suspend fun bodyOf(entry: LibraryEntry): String? =
        if (entry.isSecure) (container.vault.reveal(entry.id) as? VaultResult.Success)?.value else entry.snippet.content

    private fun apply(step: List<String>, library: MutableMap<String, Row>) {
        val (_, action, name, body) = step
        when (action) {
            "create" -> library[name] = Row(body, false)
            "edit" -> library[name] = Row(body, library.getValue(name).isSecure)
            "delete" -> library.remove(name)
            "secure" -> library[name] = Row(library.getValue(name).body, true)
            "ordinary" -> library[name] = Row(library.getValue(name).body, false)
        }
    }

    private fun write(line: String) {
        ledger.seek(ledger.length())
        ledger.write("$line\n".toByteArray())
        ledger.fd.sync()
    }

    private suspend fun edit() {
        val library = container.library
        val vault = container.vault
        var step = 0
        (vault.prepareVaultSetup() as? VaultResult.Success)?.value?.let { vault.commitVaultSetup(it) }
        while (true) {
            step += 1
            val entries = library.snapshot.value.entries
            val entry = entries.randomOrNull()
            val body = "b${System.nanoTime()}"
            val roll = Random.nextInt(100)
            val action = when {
                entry == null || (entries.size < 12 && roll < 30) -> "create"
                roll < 60 -> "edit"
                roll < 70 -> "delete"
                else -> if (entry.isSecure) "ordinary" else "secure"
            }
            val name = if (action == "create") "n${System.nanoTime()}" else checkNotNull(entry).snippet.name
            write("? $action $name $body .")
            val done = when (action) {
                "create" -> library.create(NewSnippet(name = name, content = body)) is Outcome.Success
                "edit" -> if (checkNotNull(entry).isSecure) {
                    vault.reveal(entry.id) is VaultResult.Success && vault.updateBody(entry.id, body) is VaultResult.Success
                } else {
                    library.update(entry.id, SnippetEdit(content = body)) is Outcome.Success
                }
                "delete" -> library.delete(checkNotNull(entry).id) is Outcome.Success
                "secure" -> vault.makeSecure(checkNotNull(entry).id) is VaultResult.Success
                else -> vault.makeOrdinary(checkNotNull(entry).id) is VaultResult.Success
            }
            check(done && library.flush() is Outcome.Success) { "$action was refused" }
            write("! .")
        }
    }

    /** The vault key in a file: this library has nothing to hide, and has to open after a kill. */
    private class FileKeys(private val folder: File, private val memory: InMemoryVaultKeyStore = InMemoryVaultKeyStore(read(folder))) : VaultKeyStore by memory {
        override fun store(key: ByteArray, keyId: String) {
            folder.mkdirs()
            File(folder, keyId).writeBytes(key)
            memory.store(key, keyId)
        }

        private companion object {
            fun read(folder: File) = folder.listFiles().orEmpty().filter { it.length() == 32L }.associate { it.name to it.readBytes() }
        }
    }

    private companion object {
        const val TAG = "SnippetsSoak"
    }
}
