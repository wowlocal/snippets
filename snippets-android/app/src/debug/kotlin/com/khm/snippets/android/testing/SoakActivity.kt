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
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.fake.FakeDiagnosticsArchive
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.security.KeystoreKeys
import com.khm.snippets.android.platform.security.KeystoreSecretStore
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.platform.sync.SyncSchedule
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.VaultKeyStore
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random
import org.json.JSONObject

/**
 * Debug builds: edits a library of its own as fast as it can, until `scripts/kill-soak.sh` ends the
 * process at a random moment. Every start first checks that nothing which was acknowledged before
 * the kill is missing, and that nothing is there twice.
 *
 * A ledger beside the library says what was asked (`?`, before) and what was acknowledged (`!`,
 * after a successful flush). The library has to be what the acknowledged steps made, with or
 * without the one step that was under way.
 *
 * Extras: `crash-after-ms` ends the process with an exception instead; `restart` starts over. With
 * `sync` the library also syncs all the time, with a Git library on the development machine
 * (`tools/git-host/run.sh`), so most kills hit a round. `verify` edits nothing: a second installation
 * joins that library and has to find what is here. `start` names this start in its report, because
 * a log cannot be relied on to be cleared.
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
        fun installation(name: String) = AppContainer(this, memoryDiagnostics = AppDiagnostics(diagnostics, diagnostics)) { services ->
            val own = File(folder, name)
            val secrets = KeystoreSecretStore(File(own, "Secrets"), diagnostics, KeystoreKeys(), "snippets.soak.secrets")
            CoreBackends(
                services, root = File(own, "Library"), vaultKeys = FileKeys(File(own, "keys")), schedule = NoSchedule,
                git = GitServices(secrets, File(own, "Git"), File(own, "GitScratch"), allowsLoopback = true),
            )
        }.also {
            it.authenticator.scripted = FakeDeviceAuthenticator()
            it.open()
        }
        container = installation("First")
        val syncs = intent.getBooleanExtra("sync", false)
        val verifies = intent.getBooleanExtra("verify", false)
        container.appScope.launch(Dispatchers.Default) {
            ledger = RandomAccessFile(File(folder, "ledger"), "rw")
            var report = check()
            if (syncs && report.startsWith("OK")) {
                connect(folder)
                if (verifies) report = verify(folder, withContext(Dispatchers.Main) { installation("Second") })
            }
            Log.i(TAG, "${intent.getStringExtra("start")} $report")
            runOnUiThread { text.text = report }
            if (!report.startsWith("OK") || verifies) return@launch
            if (syncs) {
                launch {
                    while (true) {
                        container.sync.syncNow()
                        delay(Random.nextLong(SYNC_PAUSE_MILLIS))
                    }
                }
            }
            if (crashAfter > 0) {
                launch {
                    delay(crashAfter.toLong())
                    throw IllegalStateException("a crash for the soak test")
                }
            }
            edit()
        }
    }

    /** A Git library of its own, the first time. */
    private suspend fun connect(folder: File) {
        val code = File(folder, "code")
        if (code.exists()) return
        val url = URL("http://127.0.0.1:18480/control/repository").openConnection() as HttpURLConnection
        url.requestMethod = "POST"
        url.doOutput = true
        url.outputStream.use { it.write("{}".toByteArray()) }
        val repository = JSONObject(url.inputStream.readBytes().decodeToString())
        File(folder, "repository").writeText(repository.toString())
        val made = container.gitSetup.createLibrary(formOf(repository), GitLibraryMode.ENCRYPTED, confirmedPrivate = true)
        container.sync.connectionsChanged()
        check(container.sync.switchTo(SyncProviderKind.Git) is Outcome.Success) { "the first round failed" }
        code.writeText(made.text)
    }

    private fun formOf(repository: JSONObject) =
        GitSetupForm(repository.getString("url"), username = repository.getString("username"), token = repository.getString("token"))

    private suspend fun verify(folder: File, second: AppContainer): String {
        repeat(SETTLING_ROUNDS) { if (container.sync.syncNow() !is Outcome.Success) delay(SYNC_PAUSE_MILLIS) }
        if (container.sync.syncNow() !is Outcome.Success) return "FAIL not in sync: ${container.sync.status.value.state}"
        second.library.snapshot.first { it.availability != LibraryAvailability.Loading }
        val form = formOf(JSONObject(File(folder, "repository").readText()))
        val found = second.gitSetup.inspect(form) as? GitInspection.Library ?: return "FAIL there is no library"
        second.gitSetup.connect(form, found.datasetId, found.mode, File(folder, "code").readText())
        second.sync.connectionsChanged()
        if (second.sync.switchTo(SyncProviderKind.Git) !is Outcome.Success) return "FAIL the second installation does not sync"
        val here = rowsOf(container) ?: return "FAIL a body cannot be opened"
        val there = rowsOf(second) ?: return "FAIL a body cannot be opened by the second installation"
        return if (here == there) "OK both have ${here.size} snippets" else "FAIL here $here, there $there"
    }

    private suspend fun rowsOf(installation: AppContainer): List<String>? = installation.library.snapshot.value.entries.map { entry ->
        val body = if (entry.isSecure) (installation.vault.reveal(entry.id) as? VaultResult.Success)?.value ?: return null else entry.snippet.content
        "${entry.id} ${entry.snippet.name} ${entry.isSecure} $body"
    }.sorted()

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
        // What was under way is settled now, one way or the other. A kill leaves the old ledger or the new one.
        val settled = File(cacheDir, "Soak/ledger.new")
        settled.delete()
        ledger.close()
        ledger = RandomAccessFile(settled, "rw")
        for ((name, row) in found) {
            write("? create $name ${row.body} .")
            write("! .")
            if (row.isSecure) {
                write("? secure $name - .")
                write("! .")
            }
        }
        check(settled.renameTo(File(cacheDir, "Soak/ledger"))) { "the ledger cannot be replaced" }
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

    /** Work of the system would run in the app's own library. */
    private object NoSchedule : SyncSchedule {
        override fun setOn(isOn: Boolean) = Unit
        override fun pushSoon() = Unit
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
        const val SYNC_PAUSE_MILLIS = 300L
        const val SETTLING_ROUNDS = 5
    }
}
