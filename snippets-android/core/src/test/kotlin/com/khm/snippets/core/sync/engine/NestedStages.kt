package com.khm.snippets.core.sync.engine

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * How far an earlier version came with a copy that it had frozen with the losing version inside. Copied into the
 * tests of 8cd46736 and b1d01051, whose own journal code then wrote `fixtures/journal/nested-states.json`
 * ([NestedCopyOfEarlierVersionsTest] goes on from there).
 */
internal enum class NestedStage {
    /** Frozen, and nothing of the conflict was taken. */
    NOTHING_SENT,

    /** Only the losing version was. */
    LOSING_VERSION_ACCEPTED,

    /** Offered, and it never arrived. */
    COPY_NEVER_ARRIVED,

    /** Offered, and the backend has it. The device does not know. */
    COPY_WITHOUT_ANSWER,

    /** The same, and the user has edited the copy since. */
    COPY_WITHOUT_ANSWER_EDITED,

    /** The same, and the user has deleted the copy since. */
    COPY_WITHOUT_ANSWER_DELETED,

    /** The copy without its losing version. */
    COPY_ACCEPTED_ALONE,

    /** Both, and the source was not. */
    COPY_ACCEPTED,

    SOURCE_WITHOUT_ANSWER,
}

internal suspend fun NestedCopyWorld.reach(stage: NestedStage, trigger: ResetTrigger) {
    backend.checks = {}
    conflictInsideACopy()
    reset(trigger)
    backend.refuses = { envelope ->
        "quota_exceeded".takeIf {
            when (stage) {
                NestedStage.NOTHING_SENT -> envelope.id != other
                NestedStage.LOSING_VERSION_ACCEPTED -> envelope.id != other && envelope.id != second
                NestedStage.COPY_ACCEPTED_ALONE -> envelope.id == second
                else -> false
            }
        }
    }
    when (stage) {
        NestedStage.NOTHING_SENT, NestedStage.LOSING_VERSION_ACCEPTED -> Unit
        NestedStage.COPY_NEVER_ARRIVED -> backend.submitsLeft = 0
        NestedStage.COPY_WITHOUT_ANSWER, NestedStage.COPY_WITHOUT_ANSWER_EDITED, NestedStage.COPY_WITHOUT_ANSWER_DELETED -> {
            backend.submitsLeft = 1
            backend.losesReplyTo = 1
        }
        NestedStage.COPY_ACCEPTED, NestedStage.COPY_ACCEPTED_ALONE -> backend.submitsLeft = 1
        NestedStage.SOURCE_WITHOUT_ANSWER -> {
            backend.submitsLeft = 2
            backend.losesReplyTo = 2
        }
    }
    settled(engine)
    if (stage == NestedStage.COPY_WITHOUT_ANSWER_EDITED) edit(sender, copy, "typed here, edited")
    if (stage == NestedStage.COPY_WITHOUT_ANSWER_DELETED) {
        later()
        sender.library.delete(copy)
        engine.noteUserDeletions(setOf(copy))
    }
    settled(engine)
}

/** One device and its backend at every stage. */
internal fun nestedStates(): JsonObject {
    val states = LinkedHashMap<String, JsonObject>()
    for (trigger in ResetTrigger.entries) for (stage in NestedStage.entries) engineTest(seconds = 120) {
        val world = NestedCopyWorld(this, MakeUserDevice.OVER_FILES)
        world.reach(stage, trigger)
        val ids = mapOf("copy" to JsonPrimitive(world.copy.toString()), "second" to JsonPrimitive(world.second.toString()))
        states["$trigger $stage"] = JsonObject(writtenState(world.sender, world.backend.memory) + ids)
    }
    return JsonObject(states)
}
