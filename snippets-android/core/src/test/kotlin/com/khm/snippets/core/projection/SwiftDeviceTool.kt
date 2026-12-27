package com.khm.snippets.core.projection

import com.khm.snippets.core.projection.InteropCases.obj
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** The running Swift tool: one JSON object per line each way. */
internal class SwiftDeviceTool(binary: File, work: File) : AutoCloseable {

    private val process: Process = ProcessBuilder(binary.path, File(work, "devices").path)
        .redirectError(File(work, "tool.log"))
        .start()
    private val input = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private val output = process.inputStream.bufferedReader(Charsets.UTF_8)

    /** The answer as it is, an `error` included. */
    fun ask(request: JsonObject): JsonObject {
        input.write(request.toString())
        input.write("\n")
        input.flush()
        val line = output.readLine() ?: error("the Swift tool stopped; see tool.log in the work directory")
        return Json.parseToJsonElement(line).jsonObject
    }

    /** The answer to a request that must succeed. */
    fun call(operation: String, vararg members: Pair<String, Any?>): JsonObject {
        val answer = ask(obj("op" to operation, *members))
        val error = answer["error"]
        check(error == null) { "$operation failed in Swift: ${error!!.jsonPrimitive.content}" }
        return answer
    }

    override fun close() {
        input.close()
        process.waitFor()
    }
}
