package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.cloud.testing.CloudPhone
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.WireCodec
import java.util.UUID
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Whole devices over the real Snippets Cloud transport and [FakeCloudServer], whose deltas are a history as the server's are. */
class CloudEngineTest {
    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"

    private fun edit(id: UUID, name: String, content: String, ms: Long, device: String) =
        MergeFixtures.plainEnvelope(id, ms, device, content, name = name, keyword = name)

    private fun cloudEngineTest(test: suspend EngineTestScope.(FakeCloudServer, CloudPhone) -> Unit) = FakeCloudServer().use { fake ->
        engineTest(seconds = 120) { test(fake, CloudPhone(fake)) }
    }

    /** A device of its own of the same account. */
    private fun CloudPhone.another() = CloudPhone(fake, account, library)

    @Test fun twoDevicesConvergeThroughOneLibrary() = cloudEngineTest { fake, phone ->
        fake.pageLimit = 2
        val first = valueDevice(a, phone.transport())
        val second = valueDevice(b, phone.another().transport())
        val firstEngine = first.engine()
        val secondEngine = second.engine()
        val shared = UUID.randomUUID()
        first.library.put(edit(shared, "shared", "one", 1_000, a), *(1..12).map { edit(UUID.randomUUID(), "s$it", "c$it", 1_000, a) }.toTypedArray())
        assertIdle(firstEngine.sync())
        assertIdle(secondEngine.sync())
        assertEquals(first.library.envelopes, second.library.envelopes)
        assertEquals(13, second.library.envelopes.size)

        second.library.put(edit(shared, "shared", "two", 2_000, b))
        assertIdle(secondEngine.sync())
        first.library.remove(first.library.envelopes.keys.first { it != shared })
        assertIdle(firstEngine.sync())
        assertIdle(secondEngine.sync())
        assertEquals("two", contentOf(first.library.envelopes[shared]))
        assertEquals(12, second.library.envelopes.size)
        assertEquals(first.library.envelopes, second.library.envelopes)
        assertTrue(fake.calls.none { it.status == 400 })
    }

    /**
     * The server's delta has every version since the cursor, so a device that wrote twice is given
     * back its first text after its second was accepted. It must not take it for news.
     */
    @Test fun olderVersionsInTheHistoryOfADeltaDoNotBringOldTextBack() = cloudEngineTest { fake, phone ->
        fake.pageLimit = 1
        val connection = HookedTransport(phone.transport())
        val device = valueDevice(a, connection)
        val engine = device.engine()
        val id = MergeFixtures.id(1)
        device.library.put(edit(id, "x", "one", 1_000, a), edit(MergeFixtures.id(2), "y", "y", 1_000, a))
        assertIdle(engine.sync())

        val other = valueDevice(b, phone.another().transport())
        assertIdle(other.engine().sync())
        for (round in 2..5) {
            device.library.put(edit(id, "x", "text $round", round * 1_000L, a))
            // The records are stored and nothing after that arrives: the cursor stays where it was.
            connection.beforeFetch = { fake.plan(Fault.Refuse(503, "dependency_unavailable"), "GET changes") }
            assertIs<SyncEngineState.Offline>(engine.sync())
            device.clock.time += 7_200
        }
        connection.beforeFetch = {}
        val seen = ArrayList<String?>()
        device.library.afterApply = { applied -> applied.filter { it.id == id }.mapTo(seen, ::contentOf) }
        repeat(3) { assertIdle(engine.sync()) }
        assertEquals("text 5", contentOf(device.library.envelopes[id]))
        assertEquals(emptyList(), seen.filter { it != "text 5" }, "an older text was never shown")
        assertEquals(2, device.library.envelopes.size, "and it made no conflict copy")
        assertIdle(other.engine().sync())
        assertEquals("text 5", contentOf(other.library.envelopes[id]))
        assertEquals(2, other.library.envelopes.size)
    }

    @Test fun anAnswerThatGotLostIsNoConflictWithOneself() = cloudEngineTest { fake, phone ->
        val device = valueDevice(a, phone.transport())
        val engine = device.engine()
        val id = MergeFixtures.id(1)
        device.library.put(edit(id, "x", "one", 1_000, a))
        fake.plan(Fault.LostAnswer, "POST batch")
        assertIs<SyncEngineState.Offline>(engine.sync())
        device.clock.time += 7_200
        assertEquals(1, fake.recordCount(phone.library))
        repeat(3) { assertIdle(engine.sync()) }
        device.library.put(edit(id, "x", "two", 2_000, a))
        fake.plan(Fault.LostAnswer, "POST batch")
        assertIs<SyncEngineState.Offline>(engine.sync())
        device.clock.time += 7_200
        device.library.put(edit(id, "x", "three", 3_000, a))
        repeat(3) { assertIdle(engine.sync()) }
        assertEquals(listOf("three"), device.library.envelopes.values.map(::contentOf))
        assertEquals(1, fake.recordCount(phone.library))
    }

    /** One record of a batch, and then the whole request: the text is still to be sent, and nobody may read "synced". */
    @Test fun whatTheServicePutsOffIsNotCalledSynced() = cloudEngineTest { fake, phone ->
        val device = valueDevice(a, phone.transport())
        val engine = device.engine()
        val (first, second) = MergeFixtures.id(1) to MergeFixtures.id(2)
        device.library.put(edit(first, "x", "x", 1_000, a), edit(second, "y", "y", 1_000, a))
        val pauses = listOf<Pair<Double, Fault>>(
            40.0 to Fault.RefuseRecord(second, "rate_limited", retryAfter = 40), 90.0 to Fault.Refuse(429, "rate_limited", retryAfter = 90),
        )
        for ((pause, fault) in pauses) {
            fake.plan(fault, "POST batch")
            val before = device.clock.time
            val offline = assertIs<SyncEngineState.Offline>(engine.sync())
            assertTrue(offline.retryAfter >= before + pause, "comes back after ${offline.retryAfter - before} s, not before $pause s")
            assertEquals(1, fake.recordCount(phone.library))
            device.clock.time += 7_200
        }
        assertIdle(engine.sync())
        assertEquals(2, fake.recordCount(phone.library))
    }

    @Test fun aRotatedFeedNeedsNoReviewAndBringsNothingBack() = cloudEngineTest { fake, phone ->
        val device = valueDevice(a, phone.transport())
        val engine = device.engine()
        val deleted = MergeFixtures.id(1)
        device.library.put(edit(deleted, "x", "x", 1_000, a), edit(MergeFixtures.id(2), "y", "y", 1_000, a))
        assertIdle(engine.sync())
        device.library.remove(deleted)
        assertIdle(engine.sync())
        fake.rotateFeed(phone.library)
        device.library.put(edit(MergeFixtures.id(3), "z", "z", 2_000, a))
        repeat(2) { assertIdle(engine.sync()) }
        assertNull(device.halt)
        assertEquals(setOf(MergeFixtures.id(2), MergeFixtures.id(3)), device.library.envelopes.keys)
        assertEquals(3, fake.recordCount(phone.library))
    }

    @Test fun aReplacedDataSetAndAnotherMembershipWaitForAReview() {
        for ((reason, change) in listOf<Pair<HaltReason, (FakeCloudServer, CloudPhone) -> Unit>>(
            HaltReason.REMOTE_DATA_RESET to { fake, phone -> fake.rotateDataset(phone.library) },
            HaltReason.ACCOUNT_CHANGED to { fake, phone -> fake.rebind(phone.library, phone.account) },
        )) cloudEngineTest { fake, phone ->
            val device = valueDevice(a, phone.transport())
            val engine = device.engine()
            device.library.put(edit(MergeFixtures.id(1), "x", "x", 1_000, a))
            assertIdle(engine.sync())
            change(fake, phone)
            device.library.put(edit(MergeFixtures.id(2), "y", "y", 2_000, a))
            engine.sync()
            assertEquals(reason, device.halt?.reason)
            assertEquals(1, fake.recordCount(phone.library), "nothing is uploaded before the review")
            engine.sync()
            assertEquals(1, fake.recordCount(phone.library))
        }
    }

    @Test fun concurrentEditsMatchTheReferenceTransport() = cloudEngineTest { fake, phone ->
        suspend fun run(transport: (String) -> SyncTransport): List<List<String?>> {
            val devices = listOf(a, b).map { valueDevice(it, transport(it)) }
            val engines = devices.map { it.engine() }
            val id = MergeFixtures.id(1)
            devices[0].library.put(edit(id, "x", "base", 1_000, a))
            for (engine in engines) assertIdle(engine.sync())
            devices[0].library.put(edit(id, "x", "mac edit", 5_000, a))
            devices[1].library.put(edit(id, "x", "phone edit", 6_000, b))
            for (index in listOf(0, 1, 0, 1, 0, 1, 0)) assertIdle(engines[index].sync())
            return devices.map { device -> device.library.envelopes.values.map(::contentOf).sortedBy { it } }
        }
        val memory = InMemoryTransport()
        assertEquals(run { memory }, run { phone.another().transport() })
        assertTrue(fake.calls.isNotEmpty())
    }

    @Test fun randomHistories() {
        val count = System.getProperty("engine.cloudSimulations")?.toLong() ?: 40
        val seeds = System.getProperty("engine.seed")?.toLong()?.let { it..it } ?: 1..count
        for (seed in seeds) cloudEngineTest { fake, phone ->
            fake.pageLimit = 1 + (seed % 4).toInt()
            val random = MergeRandom(seed * 0x5DEECE66DL)
            var isCalm = false
            val world = SimulatedWorld(random, listOf(a, b), SimulatedWorld.Options(secure = true), dispatcher) { _, _ ->
                object : HookedTransport(phone.another().transport()) {}.apply {
                    beforeFetch = { if (isCalm) Unit else if (random.oneIn(15)) fake.rotateFeed(phone.library) else if (random.oneIn(15)) fake.plan(Fault.LostAnswer) }
                    beforeSubmit = { _, _ -> if (isCalm) Unit else if (random.oneIn(10)) fake.plan(Fault.LostAnswer) else if (random.oneIn(15)) fake.rotateFeed(phone.library) }
                }
            }
            try {
                world.play(25)
                isCalm = true
                fake.forgetFaults()
                world.settle()
                val reader = phone.another().transport()
                val held = LinkedHashMap<UUID, com.khm.snippets.core.wire.WireRecord>()
                var page = reader.fetchChanges(null)
                page.records.forEach { held[it.id] = it }
                while (page.hasMore) {
                    page = reader.fetchChanges(page.cursor)
                    page.records.forEach { held[it.id] = it }
                }
                world.verify(held = held.mapValues { WireCodec.open(it.value, sealer) })
                assertTrue(fake.calls.none { it.status == 400 })
            } catch (failure: Throwable) {
                throw AssertionError("seed $seed: $failure\n${world.log.joinToString("\n")}", failure)
            }
        }
    }
}
