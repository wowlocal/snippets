package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Random histories against a simple oracle. Users type, delete and undo on one or two
 * devices; rounds are cut short by crashes at any durable step, lost replies and partial
 * acceptance; accounts and keys change. Then the faults stop, and what everybody holds
 * must be what the users did:
 *
 * - nothing typed is lost unless somebody replaced or deleted it;
 * - nothing replaced or deleted comes back unless somebody restored it;
 * - a source is never published before the copies of its losing bodies were accepted;
 * - an accepted version is not sent again;
 * - every edge is worked off, and a settled device writes nothing.
 *
 * A failure prints its seed and history; `JOURNAL_MODEL_SEED` replays that one alone, and
 * `JOURNAL_MODEL_ITERATIONS` runs more histories than the default.
 */
class JournalModelTest {

    private val iterations = System.getenv("JOURNAL_MODEL_ITERATIONS")?.toInt() ?: 1_200

    private fun forEachSeed(count: Int, test: (Long) -> Unit) {
        System.getenv("JOURNAL_MODEL_SEED")?.let { return test(it.toLong()) }
        for (seed in 1L..count) test(seed)
    }

    /** What was typed where, and what became of it. */
    private class Texts {
        private class Fate {
            var replaced = false
            var isFree = false
            val deletedOn = HashSet<String>()
        }

        private val revived = HashSet<UUID>()

        private val texts = LinkedHashSet<String>()

        /** By record and text: a conflict copy holds a text of its source as a record of its own. */
        private val fates = LinkedHashMap<Pair<UUID, String>, Fate>()

        private fun fate(envelope: SyncEnvelope): Fate = fates.getOrPut(envelope.id to typed(envelope)) { Fate() }

        fun new(device: String): String = "$device-${texts.size}".also(texts::add)

        fun replaced(envelope: SyncEnvelope) {
            fate(envelope).replaced = true
        }

        fun deleted(envelope: SyncEnvelope, device: String) {
            fate(envelope).deletedOn.add(device)
        }

        fun restored(envelope: SyncEnvelope, device: String) {
            fate(envelope).deletedOn.remove(device)
            revived.add(envelope.id)
        }

        /** Something other than a user keeps this alive; see [ModelDevice.onAdopted]. */
        fun adopted(envelope: SyncEnvelope) {
            fate(envelope).isFree = true
        }

        /** Never replaced, and not deleted by anybody: these must be there in the end. */
        val wanted: Set<String>
            get() = texts - fates.filterValues { it.replaced || it.deletedOn.isNotEmpty() }.keys.map { it.second }.toSet()

        /**
         * Whether somebody replaced or deleted this and nobody ever undid a deletion of its
         * record: it must be gone. An Undo is a new version of the whole record, and can
         * win over a deletion of whatever another device has made of it.
         */
        fun isUnwanted(envelope: SyncEnvelope): Boolean = envelope.id !in revived &&
            fates[envelope.id to typed(envelope)]?.let { (it.replaced || it.deletedOn.isNotEmpty()) && !it.isFree } ?: false
    }

    /** One history in progress: devices, the oracle, and a log for failures. */
    private class History(seed: Long, deviceNames: List<String>, private val secure: Boolean) {
        val random = MergeRandom(seed * 0x5DEECE66DL + 11)
        val log = ArrayList<String>()
        val texts = Texts()
        val devices = deviceNames.map { ModelDevice(it, ModelBackend()) }.also { all -> all.forEach { it.backend = all[0].backend } }
        private val deletedRecords = ArrayList<Pair<ModelDevice, SyncEnvelope>>()
        private var created = 0

        /** What the last action on each record left there. The whole truth for a single device. */
        val latest = HashMap<UUID, String>()

        /** `false` once something happened after which a deleted or replaced text may return. */
        var isExact = true

        /** Per device: the copies of the losing bodies every source has had there. */
        val copies = devices.associateWith { HashMap<UUID, MutableSet<UUID>>() }

        init {
            for (device in devices) {
                device.trace = { log += it }
                device.onAdopted = texts::adopted
                device.onAncestryLost = { isExact = false }
                device.onStaged = { source, staged -> copies.getValue(device).getOrPut(source) { HashSet() }.addAll(staged) }
                device.beforeSubmit = { batch ->
                    for (envelope in batch) {
                        val missing = copies.getValue(device)[envelope.id].orEmpty().filter { device.backend[it] == null }
                        // A copy that is a source itself is published in its frozen form first.
                        val isFrozenCopy = device.journal.conflictDependencies.values.any { edge ->
                            edge.requirements.values.any { it.copyId == envelope.id && it.offered != null }
                        }
                        // The exact retry of an ambiguous offer is right, whatever was done since.
                        val isRetry = device.submissions.any { sameVersion(it.first, envelope) }
                        val isGone = envelope.id !in device.library && device.base.envelope(envelope.id)?.deleted == true
                        check(envelope.deleted || isFrozenCopy || isRetry || !isGone || device.journal.dependency(envelope.id) == null) {
                            "a deleted and confirmed source is published alive"
                        }
                        check(missing.isEmpty() || isFrozenCopy) { "a source is published before ${missing.size} of its copies" }
                    }
                }
            }
        }

        fun user(device: ModelDevice) {
            val ids = device.library.keys.sortedWith(ConflictCopies.idOrder)
            when (random.int(10)) {
                in 0..5 -> if (ids.isEmpty()) create(device) else edit(device, random.pick(ids))
                6 -> create(device)
                7, 8 -> if (ids.isNotEmpty()) delete(device, random.pick(ids))
                else -> undo(device)
            }
        }

        private fun create(device: ModelDevice) {
            if (created >= 4) return
            val id = MergeFixtures.id(++created)
            val text = texts.new(device.name)
            log += "${device.name} creates $id: $text"
            device.write(id, text, secure = secure && random.bool())
            latest[id] = text
        }

        private fun edit(device: ModelDevice, id: UUID) {
            val text = texts.new(device.name)
            log += "${device.name} edits $id: ${typed(device.library.getValue(id))} -> $text"
            texts.replaced(device.library.getValue(id))
            // Sometimes the snippet moves into or out of the vault with the edit.
            val moves = secure && random.oneIn(12)
            device.write(id, text, secure = device.library.getValue(id).secure != moves)
            latest[id] = text
        }

        private fun delete(device: ModelDevice, id: UUID) {
            val old = device.library.getValue(id)
            log += "${device.name} deletes $id: ${typed(old)}"
            texts.deleted(old, device.name)
            deletedRecords.add(device to old)
            device.delete(id, inTheApp = random.bool())
            latest.remove(id)
        }

        private fun undo(device: ModelDevice) {
            val (_, old) = deletedRecords.lastOrNull { it.first === device } ?: return
            deletedRecords.removeAll { it.first === device && it.second.id == old.id }
            if (old.id in device.library) return
            log += "${device.name} undoes the deletion of ${old.id}: ${typed(old)}"
            texts.restored(old, device.name)
            device.restore(old)
            latest[old.id] = typed(old)
        }

        fun round(device: ModelDevice) {
            val faults = when (random.int(6)) {
                0, 1 -> RoundFaults(crashAt = 1 + random.int(14), crashAfter = random.bool())
                2 -> RoundFaults(loseReply = true)
                3 -> RoundFaults(acceptAtMost = random.int(3))
                else -> RoundFaults()
            }
            val typing = random.oneIn(4)
            log += "${device.name} syncs: crash=${faults.crashAt}${if (faults.crashAfter) "+" else ""} lose=${faults.loseReply} " +
                "atMost=${faults.acceptAtMost} typing=$typing"
            device.sync(
                RoundFaults(faults.crashAt, faults.crashAfter, faults.loseReply, faults.acceptAtMost) { if (typing) user(device) },
            )
        }

        fun settle() {
            log += "-- the faults stop"
            repeat(60) {
                val before = devices[0].backend.sequence
                devices.forEach { it.sync() }
                if (devices.all { it.isSettled } && devices[0].backend.sequence == before) return
            }
            error("the devices never settle: ${devices.map { it.journal }}")
        }

        fun check() {
            val backend = devices[0].backend
            for (device in devices) {
                check(device.library == backend.live) { "${device.name} and the backend hold different libraries" }
                check(device.journal.isEmpty) { "${device.name} still has ${device.journal}" }
            }
            check(backend.live.values.none(ConflictCopies::hasUnresolvedContentConflict)) { "a losing body is still inside its source" }
            val held = backend.live.values.map(::typed)
            check(held.containsAll(texts.wanted)) { "lost: ${texts.wanted - held.toSet()}" }
            val back = backend.live.values.filter(texts::isUnwanted)
            check(back.isEmpty() || !isExact) { "came back: ${back.map(::typed)}" }
        }
    }

    private fun run(name: String, seed: Long, history: History, play: (History) -> Unit) {
        try {
            play(history)
            history.settle()
            history.check()
        } catch (failure: Throwable) {
            fail("$name, seed $seed: $failure\n${history.log.joinToString("\n")}", failure)
        }
    }

    // One device

    /** The last thing the user did wins, whatever happens to the rounds, the account, the key or the library file. */
    @Test
    fun oneDeviceEndsWithExactlyWhatItsUserDid() {
        var resets = 0
        forEachSeed(iterations) { seed ->
            run("one device", seed, History(seed, listOf(DEVICE_A), secure = seed % 2 == 0L)) { history ->
                val device = history.devices[0]
                val random = history.random
                var reviews = 0
                repeat(6 + random.int(16)) {
                    when (random.int(12)) {
                        in 0..5 -> history.user(device)
                        in 6..9 -> history.round(device)
                        10 -> device.restart().also { history.log += "-- the process restarts" }
                        else -> {
                            resets += 1
                            // Neither may hide an unfinished review; the engine finishes that first.
                            if (device.base.requiresNonDestructiveLibraryMerge) return@repeat
                            when (random.int(4)) {
                                // Not before the first full fetch after a recovery: what the damaged library
                                // lacked is then only in the old account.
                                0 -> if (device.base.cursor != null) {
                                    history.log += "-- another account"
                                    device.changeAccount(ModelBackend())
                                }
                                1 -> {
                                    history.log += "-- another transport key"
                                    device.changeTransportKey()
                                }
                                2 -> {
                                    history.log += "-- the checkpoint is repaired"
                                    // A second review before the first one's full fetch has no ancestor left.
                                    if (device.base.cursor == null) history.isExact = false
                                    device.repairCheckpoint(UUID(1, (++reviews).toLong()))
                                }
                                else -> {
                                    device.sync(RoundFaults(acceptAtMost = 0))
                                    // Check Again trusts no old ancestor. With changes still to upload, a deletion
                                    // can lose to the older remote value (as in Swift), so then only loss is checked.
                                    if (random.bool()) repeat(4) { device.sync() } else history.isExact = false
                                    val kept = device.library.filterKeys { random.int(3) > 0 }
                                    history.log += "-- the library is recovered without ${device.library.size - kept.size} records"
                                    device.recoverLibrary(kept, UUID(2, (++reviews).toLong()))
                                }
                            }
                        }
                    }
                }
                history.settle()
                val live = device.backend.live
                if (history.isExact) {
                    assertEquals<Map<UUID, String>>(history.latest, live.mapValues { typed(it.value) })
                } else {
                    for ((id, text) in history.latest) assertEquals(text, live[id]?.let(::typed), "record $id")
                }
            }
        }
        assertTrue(resets > iterations / 2 || iterations < 100)
    }

    /** What the backend accepted and the journal settled is not sent again. */
    @Test
    fun anAcceptedVersionIsNeverSentAgain() = forEachSeed(iterations) { seed ->
        val history = History(seed, listOf(DEVICE_A), secure = false)
        run("resend", seed, history) {
            val device = history.devices[0]
            repeat(6 + history.random.int(16)) {
                if (history.random.bool()) history.user(device) else history.round(device)
            }
            history.settle()
            // One device and no resets: every accepted submit changed what the backend held,
            // except the retries of a reply that never came, and those are refused.
            val accepted = device.submissions.filter { it.second }.map { it.first.id to it.first.envelopeHash() }
            assertEquals(accepted.distinct(), accepted)
        }
    }

    // Two devices

    @Test
    fun twoDevicesNeverLoseOrResurrectAnOrdinaryText() = twoDevices(secure = false)

    @Test
    fun twoDevicesNeverLoseOrResurrectASecureText() = twoDevices(secure = true)

    private fun twoDevices(secure: Boolean) {
        var conflicts = 0
        forEachSeed(iterations) { seed ->
            run("two devices (secure=$secure)", seed, History(seed, listOf(DEVICE_A, DEVICE_B), secure)) { history ->
                repeat(8 + history.random.int(24)) {
                    val device = history.random.pick(history.devices)
                    if (history.random.int(5) < 3) history.user(device) else history.round(device)
                }
                conflicts += history.copies.values.sumOf { it.size }
            }
        }
        assertTrue(conflicts > iterations / 10, "only $conflicts conflicts were staged")
    }
}
