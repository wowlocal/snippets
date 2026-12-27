package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.journal.sameVersion
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The app is updated while a conflict copy waits that the earlier version has frozen with its own losing
 * version inside ([NestedStage]). The files, and what the backend has, were written by the code of 8cd46736
 * and of b1d01051. The new version sends the copy without it, unless it was offered already: those bytes may
 * be on the backend, and only the same ones are recognised there.
 */
class NestedCopyOfEarlierVersionsTest {

    private fun states(version: String): JsonObject = Json.parseToJsonElement(
        GZIPInputStream(javaClass.getResourceAsStream("/fixtures/journal/nested-states-$version.json.gz")!!).use { it.readBytes() }.decodeToString(),
    ).jsonObject

    private fun isNested(envelope: SyncEnvelope?) = ConflictCopies.hasUnresolvedContentConflict(envelope)

    private suspend fun EngineTestScope.finishes(name: String, state: JsonObject, dieAt: Int? = null, after: Boolean = false): Boolean {
        val stage = NestedStage.valueOf(name.substringAfter(' '))
        val trigger = ResetTrigger.valueOf(name.substringBefore(' '))
        fun id(key: String) = UUID.fromString(state.getValue(key).jsonPrimitive.content)
        val copy = id("copy")
        val backend = ReplaceableBackend(this)
        backend.memory = backendOf(state)
        if (trigger == ResetTrigger.REPLACED_LIBRARY) backend.dataset = 2
        val device = fileDevice("bbbbbbb2", backend, TestVault.SHARED)
        device.open(state)

        val frozen = assertNotNull(device.journal.conflictDependencies.values.flatMap { it.requirements.values }.single { it.copyId == copy })
        assertTrue(isNested(frozen.snapshot), "there is nothing to test")
        val offered = frozen.offered?.envelope
        backend.checks = { if (!isNested(it) || !sameVersion(it, offered)) assertSwiftTakes(it) }
        val online = backend.memory.held()[copy]

        var engine = device.relaunched(followUpRounds = 2)
        var isDone = true
        if (dieAt != null) {
            device.disk.dieAt(dieAt, after)
            try {
                repeat(4) { engine.sync(bypassingBackoff = true) }
            } catch (_: ProcessDeath) {
                isDone = false
            }
            engine = device.relaunched(followUpRounds = 2)
        }
        repeat(4) { engine.sync(bypassingBackoff = true) }
        assertIdle(engine.state.value)
        assertTrue(device.journal.isEmpty, "${device.journal}")

        val expected = when (stage) {
            NestedStage.COPY_WITHOUT_ANSWER_EDITED -> setOf("third", "other", "typed there", "typed here, edited")
            NestedStage.COPY_WITHOUT_ANSWER_DELETED -> setOf("third", "other", "typed there")
            else -> setOf("third", "other", "typed there", "typed here")
        }
        val fresh = fileDevice("ccccccc3", backend, TestVault.SHARED)
        repeat(3) {
            assertIdle(fresh.engine(followUpRounds = 2).sync(bypassingBackoff = true))
            assertIdle(engine.sync(bypassingBackoff = true))
        }
        for (each in listOf(device, fresh)) {
            assertEquals(expected, each.library.bodies().values.toSet(), each.name)
            assertEquals(expected.size, each.library.liveIds.size, "${each.name} has a second copy")
        }
        assertEquals(device.library.bodies(), fresh.library.bodies())
        assertTrue(backend.memory.held().values.none(::isNested))
        if (online != null && offered == null) assertTrue(backend.submitted.none(::isNested))
        return isDone
    }

    private fun forEveryState(test: suspend EngineTestScope.(String, JsonObject) -> Unit) {
        for (version in listOf("8cd46736", "b1d01051")) {
            val states = states(version)
            assertEquals(ResetTrigger.entries.size * NestedStage.entries.size, states.size)
            for ((name, state) in states) try {
                engineTest { test(name, state.jsonObject) }
            } catch (failure: Throwable) {
                throw AssertionError("$version, $name: $failure", failure)
            }
        }
    }

    @Test fun whatAnEarlierVersionBeganIsFinishedOnceWithEveryText() = forEveryState { name, state -> finishes(name, state) }

    /** The process dies at every step of the first rounds after the update. */
    @Test fun andSoItIsAfterACrashAtEveryStep() = forEveryState { name, state ->
        var step = 1
        while (true) {
            val isDone = listOf(false, true).map { after ->
                try {
                    finishes(name, state, step, after)
                } catch (failure: Throwable) {
                    throw AssertionError("step $step ${if (after) "after" else "before"}: $failure", failure)
                }
            }
            if (isDone.all { it }) break
            step += 1
        }
        assertTrue(step > 5, "only $step steps")
    }
}
