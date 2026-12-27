package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.sync.journal.sameVersion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A conflict inside a conflict copy, stopped half way. Then the user does something, then the online library
 * is replaced or another provider chosen once more, or a vault without some of the records takes the place
 * of this one, and the process dies on the way. Every text somebody still wants is there in the end, once,
 * here and on a device that comes new.
 *
 * `-Pengine.simulations=1000` or more plays every history with a death at every step, instead of
 * a quarter of them with one death.
 */
class NestedReviewTest {
    private enum class Sent { NOTHING, LOSING_VERSION, LOSING_VERSION_WITHOUT_ANSWER, COPY, COPY_WITHOUT_ANSWER }
    private enum class Doing { NOTHING, EDIT, DELETE, DEMOTE }
    private enum class Which { SOURCE, COPY, SECOND }
    private enum class After { NOTHING, REPLACED_AGAIN, OTHER_PROVIDER }

    private val isThorough = (System.getProperty("engine.simulations")?.toLong() ?: 0) >= 1_000
    private val threads = System.getProperty("engine.threads")?.toInt() ?: 1
    private val wrong = ConcurrentLinkedQueue<String>()
    private val played = AtomicInteger()
    private val deaths = AtomicInteger()
    private val histories = ArrayList<() -> Unit>()

    private fun NestedCopyWorld.id(which: Which): UUID = when (which) {
        Which.SOURCE -> source
        Which.COPY -> copy
        Which.SECOND -> second
    }

    private suspend fun NestedCopyWorld.reached(sent: Sent) {
        fun only(vararg ids: UUID) {
            backend.refuses = { envelope -> "quota_exceeded".takeIf { envelope.id !in ids } }
        }
        when (sent) {
            Sent.NOTHING -> only(other)
            Sent.LOSING_VERSION -> only(other, second)
            Sent.COPY -> only(other, second, copy)
            Sent.LOSING_VERSION_WITHOUT_ANSWER -> { backend.submitsLeft = 1; backend.losesReplyTo = 1 }
            Sent.COPY_WITHOUT_ANSWER -> { backend.submitsLeft = 2; backend.losesReplyTo = 2 }
        }
        settled(engine)
    }

    /** Runs [begin] and what follows without a death, and then with one at the steps of the first rounds. */
    private fun atSteps(place: String, begin: suspend EngineTestScope.() -> Pair<NestedCopyWorld, Set<String>>) {
        if (isThorough || place.hashCode() and 3 == 0) histories.add { playAtSteps(place, begin) }
    }

    private fun playAtSteps(place: String, begin: suspend EngineTestScope.() -> Pair<NestedCopyWorld, Set<String>>) {
        var step = 0
        while (step <= 80) {
            val at = step
            var isOver = at != 0
            try {
                engineTest(seconds = 120) {
                    val (world, expected) = begin()
                    played.incrementAndGet()
                    if (at != 0) {
                        world.sender.disk.dieAt(at, after = at % 2 == 0)
                        try {
                            world.settled(world.engine)
                        } catch (_: ProcessDeath) {
                            isOver = false
                            deaths.incrementAndGet()
                        }
                        world.sender.disk.revive()
                        world.engine = world.sender.relaunched(followUpRounds = 2)
                    }
                    world.settled(world.engine)
                    world.sender.library.isUnlocked = true
                    world.assertEnd(*expected.toTypedArray(), withPeer = false)
                }
            } catch (failure: Throwable) {
                wrong.add("$place, step $at: ${failure.toString().lines().first().take(400)}")
            }
            if (isOver) break
            step += if (isThorough) 1 else if (step == 0) 1 + (place.hashCode() and 15) else break
        }
    }

    private suspend fun NestedCopyWorld.follow(after: After, dataset: Int) {
        if (after == After.NOTHING) return
        backend.checks = ::assertSwiftTakes
        backend.replace()
        if (after == After.REPLACED_AGAIN) backend.dataset = dataset.toByte() else {
            sender.disk.remove(sender.provider.baseFile)
            sender.disk.remove(sender.provider.journalFile)
        }
        engine = sender.relaunched(followUpRounds = 2)
    }

    private fun report(atLeast: Int) {
        val next = AtomicInteger()
        List(threads) { thread { while (true) histories.getOrNull(next.getAndIncrement())?.invoke() ?: break } }.forEach(Thread::join)
        assertEquals("", wrong.take(40).joinToString("\n") + if (wrong.size > 40) "\n${wrong.size} in all" else "")
        assertTrue(deaths.get() >= if (isThorough) atLeast else atLeast / 25, "$deaths deaths in $played histories")
    }

    @Test fun whateverTheUserDoesHalfWay() {
        for (trigger in ResetTrigger.entries) for (sent in Sent.entries) for (doing in Doing.entries) for (which in Which.entries) {
            if (doing == Doing.NOTHING && which != Which.SOURCE) continue
            for (after in After.entries) for (isLocked in listOf(false, true)) {
                atSteps("$trigger, $sent, $doing $which, $after, locked $isLocked") {
                    val world = NestedCopyWorld(this, MakeUserDevice.OVER_FILES)
                    world.conflictInsideACopy()
                    world.reset(trigger)
                    world.reached(sent)
                    val texts = hashMapOf(Which.SOURCE to "third", Which.COPY to "typed here", Which.SECOND to "typed there")
                    val id = world.id(which)
                    world.later()
                    when (doing) {
                        Doing.NOTHING -> Unit
                        Doing.EDIT -> { world.edit(world.sender, id, "edited"); texts[which] = "edited" }
                        Doing.DELETE -> { world.sender.library.delete(id); world.engine.noteUserDeletions(setOf(id)); texts.remove(which) }
                        Doing.DEMOTE -> world.sender.library.demote(id)
                    }
                    world.backend.refuses = { null }
                    world.backend.submitsLeft = Int.MAX_VALUE
                    world.follow(after, 3)
                    world.sender.library.isUnlocked = !isLocked
                    world to texts.values.toSet() + "other"
                }
            }
        }
        report(atLeast = 500)
    }

    /** Whatever the vault in its place lacks, nobody has deleted anything. */
    @Test fun aVaultThatLacksSomeOfThem() {
        for (trigger in listOf(null) + ResetTrigger.entries) for (sent in Sent.entries) for (lacks in 1..7) {
            if (trigger == null && sent != Sent.NOTHING) continue
            atSteps("$trigger, $sent, lacks $lacks") {
                val world = NestedCopyWorld(this, MakeUserDevice.OVER_FILES)
                world.conflictInsideACopy()
                if (trigger != null) world.reset(trigger) else world.engine = world.sender.relaunched(2)
                if (trigger != null) world.reached(sent)
                val missing = Which.entries.filter { lacks shr it.ordinal and 1 == 1 }.mapTo(HashSet()) { world.id(it) }
                val device = world.sender as SimpleFileDevice
                val vault = device.library.files.vault!!
                device.library.open(device.library.files.copy(vault = vault.copy(records = vault.records.filter { it.id !in missing })), device.library.sidecar!!)
                device.marker.write()
                device.halt = Halt(HaltReason.LOCAL_LIBRARY_QUARANTINED, testDetail, 1.0, RecoveryContext.LocalLibraryQuarantine)
                world.backend.refuses = { null }
                world.backend.submitsLeft = Int.MAX_VALUE
                world.engine = device.relaunched(4)
                world to setOf("third", "other", "typed there", "typed here")
            }
        }
        report(atLeast = 100)
    }

    /** What the earlier versions had begun, when something else happens right after the update. */
    @Test fun whatAnEarlierVersionBeganAndThen() {
        for (version in listOf("8cd46736", "b1d01051")) {
            val states = Json.parseToJsonElement(
                GZIPInputStream(javaClass.getResourceAsStream("/fixtures/journal/nested-states-$version.json.gz")!!).use { it.readBytes() }.decodeToString(),
            ).jsonObject
            for ((name, value) in states) for (doing in listOf(Doing.NOTHING, Doing.EDIT, Doing.DELETE)) for (after in After.entries) for (isLocked in listOf(false, true)) {
                val state: JsonObject = value.jsonObject
                atSteps("$version, $name, $doing SECOND, $after, locked $isLocked") {
                    val stage = NestedStage.valueOf(name.substringAfter(' '))
                    val world = NestedCopyWorld(this, MakeUserDevice.OVER_FILES)
                    world.copy = UUID.fromString(state.getValue("copy").jsonPrimitive.content)
                    world.second = UUID.fromString(state.getValue("second").jsonPrimitive.content)
                    world.backend.memory = backendOf(state)
                    if (ResetTrigger.valueOf(name.substringBefore(' ')) == ResetTrigger.REPLACED_LIBRARY) world.backend.dataset = 2
                    val device = world.sender as SimpleFileDevice
                    device.open(state)
                    val offered = device.journal.conflictDependencies.values.flatMap { it.requirements.values }.single { it.copyId == world.copy }.offered?.envelope
                    world.backend.checks = { if (!ConflictCopies.hasUnresolvedContentConflict(it) || !sameVersion(it, offered)) assertSwiftTakes(it) }
                    world.engine = device.relaunched(followUpRounds = 2)
                    repeat(30) { world.later() }
                    val texts = hashSetOf("third", "other")
                    if (stage == NestedStage.COPY_WITHOUT_ANSWER_EDITED) texts += "typed here, edited" else if (stage != NestedStage.COPY_WITHOUT_ANSWER_DELETED) texts += "typed here"
                    if (doing == Doing.EDIT) world.edit(device, world.second, "edited").also { texts += "edited" }
                    if (doing == Doing.DELETE) {
                        device.library.delete(world.second)
                        world.engine.noteUserDeletions(setOf(world.second))
                    }
                    if (doing == Doing.NOTHING) texts += "typed there"
                    world.follow(after, 3)
                    device.library.isUnlocked = !isLocked
                    world to texts
                }
            }
        }
        report(atLeast = 500)
    }

    /**
     * The user deletes the copy while nothing of the conflict is online yet. Then its losing version goes out, and
     * the submit of the copy gets no answer, before or after the backend took it. The copy still goes out as it was
     * made, its deletion follows, and that is all.
     *
     * `JournalDraft.offer` gets the frozen copy a second time then. It must not record the copy as the offered
     * source of its own edge: that keeps its edge until its carrier is gone, which nothing takes away from a
     * deleted copy, so the copy would be sent in every round and its deletion never.
     */
    @Test fun theDeletionOfTheCopyIsSentAfterASubmitThatFailed() {
        val wrong = ArrayList<String>()
        for (trigger in ResetTrigger.entries) for (isTaken in listOf(false, true)) engineTest(seconds = 120) {
            val world = NestedCopyWorld(this, MakeUserDevice.OVER_FILES)
            world.conflictInsideACopy()
            world.reset(trigger)
            world.reached(Sent.NOTHING)
            assertEquals(setOf(world.other), world.held().keys)
            world.later()
            world.sender.library.delete(world.copy)
            world.engine.noteUserDeletions(setOf(world.copy))
            world.backend.refuses = { null }
            if (isTaken) world.backend.losesReplyTo = 2 else world.backend.submitsLeft = 1
            world.engine.sync(bypassingBackoff = true)
            world.backend.submitsLeft = Int.MAX_VALUE
            repeat(6) { world.engine.sync(bypassingBackoff = true) }
            val sent = world.backend.submitted.size
            repeat(6) { world.engine.sync(bypassingBackoff = true) }
            val place = "$trigger, taken $isTaken"
            if (world.engine.state.value !is SyncEngineState.Idle) wrong.add("$place: ${world.engine.state.value}")
            if (world.backend.submitted.size != sent) wrong.add("$place: sends ${world.backend.submitted.size - sent} more records in six rounds")
            if (world.held()[world.copy]?.deleted != true) wrong.add("$place: the copy is not deleted online")
            if (!world.sender.journal.isEmpty) wrong.add("$place: ${world.sender.journal}")
            if (!world.sender.library.bodies().values.toSet().containsAll(setOf("third", "typed there"))) wrong.add("$place: a text is gone")
        }
        assertEquals("", wrong.joinToString("\n"))
    }
}
