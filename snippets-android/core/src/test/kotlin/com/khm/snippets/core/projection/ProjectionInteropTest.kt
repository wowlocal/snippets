package com.khm.snippets.core.projection

import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.projection.InteropCases.text
import com.khm.snippets.core.projection.InteropCases.textOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.TreeMap
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The projection against the shipping Swift code (`tools/swift-interop/checks/projection-interop`,
 * see `run.sh` there).
 *
 * - Always: `fixtures/projection/interop-sample.json.gz`, requests with the answers Swift
 *   gave, must still get the same answers from Kotlin.
 * - With `PROJECTION_INTEROP_TOOL` and `PROJECTION_INTEROP_DIR` set: the live runs.
 */
class ProjectionInteropTest {

    /** How often each kind of request was answered, and how (`ok`, or the error). */
    private class Tally {
        val counts = TreeMap<String, Int>()
        val disagreements = ArrayList<JsonObject>()

        fun compare(request: JsonObject, swift: JsonObject) {
            val expected = InteropCases.comparable(request, swift)
            val actual = InteropCases.comparable(request, InteropCases.answer(request))
            val operation = request.text("op")
            counts.merge("$operation ${swift.textOrNull("error") ?: "ok"}", 1, Int::plus)
            if (operation == "applyBatch" && "error" !in swift) {
                for (kind in listOf("changed", "deferred", "incompatible", "evidence")) {
                    if (swift.getValue(kind).jsonArray.isNotEmpty()) counts.merge("applyBatch with $kind", 1, Int::plus)
                }
            }
            if (expected == actual) return
            disagreements.add(InteropCases.obj("request" to request, "swift" to expected, "kotlin" to actual))
        }

        override fun toString(): String =
            counts.entries.joinToString("\n") { "${it.value.toString().padStart(6)}  ${it.key}" } +
                "\n${disagreements.size} disagreements" + disagreements.take(20).joinToString("") { case ->
                    val swift = case.getValue("swift").jsonObject
                    val kotlin = case.getValue("kotlin").jsonObject
                    val differing = (swift.keys + kotlin.keys).filter { swift[it] != kotlin[it] }
                    "\n${case.getValue("request").jsonObject.text("op")} differs in $differing"
                }
    }

    @Test fun theCheckedInSwiftAnswersStillHold() {
        val stream = javaClass.getResourceAsStream("/fixtures/projection/interop-sample.json.gz")
            ?: error("fixtures/projection/interop-sample.json.gz is missing")
        val sample = GZIPInputStream(stream).bufferedReader().use { Json.parseToJsonElement(it.readText()) }.jsonObject
        val tally = Tally()
        for (entry in sample.getValue("cases").jsonArray) {
            tally.compare(entry.jsonObject.getValue("request").jsonObject, entry.jsonObject.getValue("answer").jsonObject)
        }
        assertEquals(emptyList(), tally.disagreements, tally.toString())
        for (operation in listOf("project", "sidecar", "vaultRecord", "materialize", "applyBatch")) {
            assertTrue((tally.counts["$operation ok"] ?: 0) >= 30, "the sample covers $operation: $tally")
        }
    }

    /** The work directory of a live run; without one the test is skipped. */
    private fun workDirectory(): File {
        val work = System.getenv("PROJECTION_INTEROP_DIR")
        assumeTrue("PROJECTION_INTEROP_TOOL is not set", !work.isNullOrEmpty() && !System.getenv("PROJECTION_INTEROP_TOOL").isNullOrEmpty())
        return File(work!!)
    }

    /** [block] for every index below [count], over a few tools at once: most of the time is spent in `fsync`. */
    private fun <T> live(name: String, count: Int, block: (SwiftDeviceTool, Int) -> T): List<T> {
        val binary = File(System.getenv("PROJECTION_INTEROP_TOOL"))
        val pool = Executors.newFixedThreadPool(TOOLS)
        try {
            val parts = (0 until TOOLS).map { part ->
                pool.submit<List<Pair<Int, T>>> {
                    val work = File(workDirectory(), "$name-$part").apply { mkdirs() }
                    SwiftDeviceTool(binary, work).use { tool ->
                        (part until count step TOOLS).map { it to block(tool, it) }
                    }
                }
            }
            return parts.flatMap { it.get() }.sortedBy { it.first }.map { it.second }
        } finally {
            pool.shutdown()
        }
    }

    private fun setting(name: String, default: Long): Long = System.getenv(name)?.toLong() ?: default

    @Test fun liveAgreementWithSwift() {
        val work = workDirectory()
        val generator = InteropCases.Generator(setting("PROJECTION_INTEROP_SEED", 0x5EED_CAFE))
        val requests = generator.requests(setting("PROJECTION_INTEROP_COUNT", 600).toInt())
        val tally = Tally()
        val sample = ArrayList<JsonObject>()
        val answers = live("agreement", requests.size) { tool, index -> tool.ask(requests[index]) }
        for ((index, request) in requests.withIndex()) {
            val answer = answers[index]
            tally.compare(request, answer)
            if (index < SAMPLED_REQUESTS) sample.add(InteropCases.obj("request" to request, "answer" to answer))
        }
        File(work, "report.txt").appendText("agreement\n$tally\n")
        File(work, "disagreements.jsonl").writeText(tally.disagreements.joinToString("\n"))
        GZIPOutputStream(File(work, "sample.json.gz").outputStream()).bufferedWriter().use {
            it.write(JsonObject(mapOf("cases" to JsonArray(sample))).toString())
        }
        assertEquals(0, tally.disagreements.size, tally.toString())
    }

    // Two devices, one of them Swift

    @Test fun liveSyncWithSwift() {
        val work = workDirectory()
        val count = setting("PROJECTION_INTEROP_LIBRARIES", 300).toInt()
        val seed = setting("PROJECTION_INTEROP_SEED", 0x5EED_CAFE)
        val tally = TreeMap<String, Int>()
        val failures = live("sync", count) { tool, index ->
            val events = ArrayList<String>()
            val failure = try {
                SharedLibrary(tool, ToolBackend(tool), MergeRandom(seed + index * 7919L), events).live()
                null
            } catch (failure: Throwable) {
                "library $index after $events: ${failure.message?.take(3_000)}"
            }
            synchronized(tally) { events.forEach { tally.merge(it, 1, Int::plus) } }
            failure
        }.filterNotNull()
        File(work, "sync-report.txt").writeText(
            "sync\n" + tally.entries.joinToString("\n") { "${it.value.toString().padStart(6)}  ${it.key}" } +
                "\n$count libraries, ${failures.size} failures\n" + failures.joinToString("\n"),
        )
        assertEquals(0, failures.size, failures.take(3).joinToString("\n"))
    }

    private companion object {
        const val TOOLS = 4
        const val SAMPLED_REQUESTS = 5 * 70
    }
}
