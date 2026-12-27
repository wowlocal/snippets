package com.khm.snippets.android.live

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** The remote control of `tools/git-host/git_host.py` on the development machine. */
internal object GitHost {
    private const val CONTROL = "http://127.0.0.1:18480/control"

    class Repository(private val fields: JsonObject) {
        val name = text("name")
        val url = text("url")
        val ssh = text("ssh")
        val username = text("username")
        val token = text("token")

        private fun text(key: String) = fields.getValue(key).jsonPrimitive.content

        fun git(vararg arguments: String): String =
            call("git", "name" to JsonPrimitive(name), "arguments" to JsonArray(arguments.map(::JsonPrimitive))).getValue("output").jsonPrimitive.content.trim()

        fun files(branch: String = "main"): List<String> = git("ls-tree", "-r", "--name-only", branch).lines()

        fun hasBranch(branch: String = "main"): Boolean = try {
            git("rev-parse", "--verify", "--quiet", "refs/heads/$branch").isNotEmpty()
        } catch (_: IOException) {
            false
        }

        fun commit(branch: String = "main", vararg files: Pair<String, String>) {
            call(
                "commit", "name" to JsonPrimitive(name), "branch" to JsonPrimitive(branch),
                "files" to JsonObject(files.associate { it.first to JsonPrimitive(it.second) }),
            )
        }

        fun setToken(token: String) {
            call("token", "name" to JsonPrimitive(name), "token" to JsonPrimitive(token))
        }

        /**
         * @param match Part of `GET info/refs git-upload-pack`; empty is every request.
         * @param kind `drop`, `drop-answer`, `delay` or `status`.
         * @param skip Requests that match and pass before the fault begins.
         */
        fun fault(kind: String, match: String = "", skip: Int = 0, times: Int = 1, seconds: Double = 0.0, status: Int = 500) {
            call(
                "fault", "name" to JsonPrimitive(name), "kind" to JsonPrimitive(kind), "match" to JsonPrimitive(match), "skip" to JsonPrimitive(skip),
                "times" to JsonPrimitive(times), "seconds" to JsonPrimitive(seconds), "status" to JsonPrimitive(status),
            )
        }

        fun heal() {
            call("heal", "name" to JsonPrimitive(name))
        }

        /** Those since the last call. */
        fun requests(): List<String> = call("log", "name" to JsonPrimitive(name)).getValue("requests").jsonArray.map { it.jsonPrimitive.content }
    }

    /** Skips the test unless `tools/git-host/run.sh` runs it. */
    fun assumeReachable() = Assume.assumeTrue("start this test through tools/git-host/run.sh", isReachable())

    private fun isReachable(): Boolean = try {
        call("ping")
        true
    } catch (_: IOException) {
        false
    }

    fun newRepository() = Repository(call("repository"))

    /** @param key The one key the SSH server lets in; empty for none. */
    fun authorize(key: String) {
        call("ssh/authorize", "key" to JsonPrimitive(key))
    }

    /** `ssh-keygen -lf` on the server. */
    fun hostKeyFingerprint(): String = call("ssh/fingerprint").getValue("fingerprint").jsonPrimitive.content

    fun newHostKey(type: String = "ecdsa"): String = call("ssh/new-host-key", "type" to JsonPrimitive(type)).getValue("fingerprint").jsonPrimitive.content

    /** Of every SSH connection of this run, as `sshd` reports them. */
    fun keyExchanges(): List<String> = call("ssh/key-exchanges").getValue("algorithms").jsonArray.map { it.jsonPrimitive.content }

    private fun call(command: String, vararg arguments: Pair<String, kotlinx.serialization.json.JsonElement>): JsonObject {
        val connection = URL("$CONTROL/$command").openConnection() as HttpURLConnection
        connection.connectTimeout = 2_000
        connection.readTimeout = 60_000
        connection.requestMethod = "POST"
        connection.doOutput = true
        try {
            connection.outputStream.use { it.write(JsonObject(arguments.toMap()).toString().toByteArray()) }
            if (connection.responseCode != 200) throw IOException("$command: ${connection.errorStream?.readBytes()?.decodeToString()}")
            return Json.parseToJsonElement(connection.inputStream.readBytes().decodeToString()).jsonObject
        } finally {
            connection.disconnect()
        }
    }
}
