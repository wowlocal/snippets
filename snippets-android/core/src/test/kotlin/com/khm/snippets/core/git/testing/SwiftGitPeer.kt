package com.khm.snippets.core.git.testing

import java.io.Closeable
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume

/**
 * The shipping Swift code as a process that answers one JSON object per line:
 * `tools/swift-interop/checks/git-transport`, whose `run.sh` sets `GIT_SWIFT_INTEROP` to
 * the program. Without it the tests that need Swift are skipped.
 */
class SwiftGitPeer(vararg arguments: String) : Closeable {
    private val process: Process
    private val input: java.io.BufferedWriter
    private val output: java.io.BufferedReader

    init {
        val program = System.getenv("GIT_SWIFT_INTEROP")
        Assume.assumeTrue("needs tools/swift-interop/checks/git-transport/run.sh", program != null && File(program).canExecute())
        process = ProcessBuilder(listOf(program!!) + arguments).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        input = process.outputStream.bufferedWriter()
        output = process.inputStream.bufferedReader()
    }

    /** Sends one command and waits for its answer, which may be an `error`. */
    @Synchronized
    fun askOrError(command: JsonObject): JsonObject {
        input.write(command.toString())
        input.write("\n")
        input.flush()
        return Json.parseToJsonElement(output.readLine() ?: error("the Swift process ended")).jsonObject
    }

    fun ask(vararg members: Pair<String, Any?>): JsonObject {
        val answer = askOrError(json(*members))
        check("error" !in answer) { "Swift answered ${answer["error"]} to ${members.first()}" }
        return answer
    }

    /** The error Swift answers, or null. */
    fun errorOf(vararg members: Pair<String, Any?>): String? = askOrError(json(*members))["error"]?.jsonPrimitive?.content

    override fun close() {
        input.close()
        if (!process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly()
    }

    companion object {
        fun json(vararg members: Pair<String, Any?>): JsonObject = JsonObject(members.associate { it.first to element(it.second) })

        private fun element(value: Any?): JsonElement = when (value) {
            null -> JsonNull
            is JsonElement -> value
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to element(it.value) })
            is List<*> -> kotlinx.serialization.json.JsonArray(value.map(::element))
            else -> JsonPrimitive(value.toString())
        }

        fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
        fun JsonObject.textOrNull(key: String): String? = get(key)?.jsonPrimitive?.contentOrNull
    }
}
