package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.cloud.CloudAccess
import com.khm.snippets.core.cloud.testing.CloudPhone
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.merge.MergeFixtures.id
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Second review: more records than one message holds, when something goes wrong between two messages. */
class CloudBatchReviewTest {
    private val count = 127

    private class Setup(val fake: FakeCloudServer, val phone: CloudPhone, val device: TestDevice<ValueLibrary>, val engine: SyncEngine)

    private fun scenario(records: Int = count, test: suspend EngineTestScope.(Setup) -> Unit) = FakeCloudServer().use { fake ->
        engineTest {
            val phone = CloudPhone(fake)
            val device = valueDevice("aaaaaaa1", phone.transport())
            val engine = device.engine()
            device.library.put(*(1..records).map { envelope(id(it), "s$it", "first $it") }.toTypedArray())
            assertIdle(engine.sync())
            assertEquals(records, fake.changeCount(phone.library))
            test(Setup(fake, phone, device, engine))
        }
    }

    private suspend fun SyncEngine.untilIdle(times: Int) {
        repeat(times) { if (sync(bypassingBackoff = true) is SyncEngineState.Idle) return }
        assertIdle(state.value)
    }

    /** What somebody who joins now finds. */
    private suspend fun EngineTestScope.newcomer(phone: CloudPhone): Map<java.util.UUID, String?> {
        val device = valueDevice("ccccccc3", CloudPhone(phone.fake, phone.account, phone.library).transport())
        assertIdle(device.engine().sync())
        return device.library.envelopes.mapValues { contentOf(it.value) }
    }

    /** Edits carry the version they replace, and deletions are records: each arrives exactly once. */
    @Test fun editsAndDeletionsArriveOnceWhateverGoesWrongBetweenTheMessages() = scenario { s ->
        s.device.library.put(*(1..70).map { envelope(id(it), "s$it", "second $it", ms = 5_000) }.toTypedArray())
        s.device.library.remove(*(71..count).map(::id).toTypedArray())
        s.fake.plan(Fault.Before {}, "POST batch", 3)
        s.fake.plan(Fault.LostAnswer, "POST batch")
        s.fake.plan(Fault.Before {}, "POST batch", 2)
        s.fake.plan(Fault.Refuse(429, "rate_limited", 90), "POST batch")
        s.fake.plan(Fault.Before {}, "POST batch", 1)
        s.fake.plan(Fault.LostRequest, "POST batch")
        assertIs<SyncEngineState.Offline>(s.engine.sync())
        s.engine.untilIdle(4)
        assertEquals(count * 2, s.fake.changeCount(s.phone.library), "every change once")
        assertEquals(count, s.fake.recordCount(s.phone.library))
        assertEquals((1..70).associate { id(it) to "second $it" }, newcomer(s.phone))
        assertEquals(70, s.device.library.envelopes.size)
        assertTrue(s.device.journal.entries.isEmpty())
    }

    @Test fun aFeedThatRotatesBetweenTwoMessagesCostsNothing() = scenario { s ->
        s.device.library.put(*(1..count).map { envelope(id(it), "s$it", "second $it", ms = 5_000) }.toTypedArray())
        s.fake.plan(Fault.Before {}, "POST batch", 4)
        s.fake.plan(Fault.Before { s.fake.rotateFeed(s.phone.library) }, "POST batch")
        s.engine.untilIdle(2)
        assertEquals((1..count).associate { id(it) to "second $it" }, newcomer(s.phone))
    }

    /** The first messages went to a library that is another one by now. Sync stops, and this device has everything. */
    @Test fun anotherDataSetBetweenTwoMessagesStopsSync() = scenario { s ->
        s.device.library.put(*(1..count).map { envelope(id(it), "s$it", "second $it", ms = 5_000) }.toTypedArray())
        s.fake.plan(Fault.Before {}, "POST batch", 4)
        s.fake.plan(Fault.Before { s.fake.rotateDataset(s.phone.library) }, "POST batch")
        assertIs<SyncEngineState.Halted>(s.engine.sync())
        assertEquals((1..count).associate { id(it) to "second $it" }, s.device.library.envelopes.mapValues { contentOf(it.value) })
    }

    /** The process ends between two messages: nobody heard what the first ones came to. */
    @Test fun theProcessDiesBetweenTwoMessages() = scenario { s ->
        s.device.library.put(*(1..count).map { envelope(id(it), "s$it", "second $it", ms = 5_000) }.toTypedArray())
        val token = s.phone.access.token(null)
        var sent = 0
        val dying = CloudAccess { _ ->
            if (s.fake.count("POST batch") >= sent + 5) throw ProcessDeath()
            token
        }
        sent = s.fake.count("POST batch")
        assertFailsWith<ProcessDeath> { s.device.engine(transport = s.phone.transport(dying)).sync() }
        assertEquals(count + 50, s.fake.changeCount(s.phone.library))
        s.device.relaunched().untilIdle(3)
        assertEquals(count * 2, s.fake.changeCount(s.phone.library), "every change once")
        assertEquals((1..count).associate { id(it) to "second $it" }, newcomer(s.phone))
    }

    /** One record was changed elsewhere, and the message before its own got lost. */
    @Test fun aConflictBehindALostMessageIsOnlyThatConflict() = scenario(45) { s ->
        val other = valueDevice("bbbbbbb2", CloudPhone(s.fake, s.phone.account, s.phone.library).transport())
        val elsewhere = other.engine()
        assertIdle(elsewhere.sync())
        other.library.put(envelope(id(38), "s38", "elsewhere", ms = 7_000, device = "bbbbbbb2"))
        assertIdle(elsewhere.sync())
        s.device.library.put(*(1..45).map { envelope(id(it), "s$it", "second $it", ms = 5_000) }.toTypedArray())
        s.fake.plan(Fault.Before {}, "POST batch", 2)
        s.fake.plan(Fault.LostAnswer, "POST batch")
        s.engine.sync()
        s.engine.untilIdle(6)
        val found = newcomer(s.phone)
        assertEquals(46, found.size, "one conflict copy")
        assertEquals((1..45).filter { it != 38 }.associate { id(it) to "second $it" }, found.filterKeys { it in (1..45).map(::id) && it != id(38) })
        assertEquals(setOf("elsewhere", "second 38"), found.filterValues { it == "elsewhere" || it == "second 38" }.values.toSet())
    }
}
