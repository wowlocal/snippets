package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.cloud.testing.CloudPhone
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.merge.MergeFixtures
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Findings of the review of the Snippets Cloud transport under the real engine. */
class CloudEngineReviewTest {
    private val a = "aaaaaaa1"

    private fun snippet(id: UUID, name: String) = MergeFixtures.plainEnvelope(id, 1_000, a, name, name = name, keyword = name)

    /** The engine submits everything that is pending in one call; the transport takes 50. */
    @Test fun aLibraryOfMoreThanFiftySnippetsIsUploaded() = FakeCloudServer().use { fake ->
        engineTest {
            val phone = CloudPhone(fake)
            val device = valueDevice(a, phone.transport())
            val engine = device.engine()
            device.library.put(*(1..51).map { snippet(UUID.randomUUID(), "s$it") }.toTypedArray())
            assertIdle(engine.sync())
            assertEquals(51, fake.recordCount(phone.library))
        }
    }

    /** A record the server asks to send later is neither stored nor held, so this is not "synced". */
    @Test fun aRecordRefusedForNowIsNotSynced() = FakeCloudServer().use { fake ->
        engineTest {
            val phone = CloudPhone(fake)
            val device = valueDevice(a, phone.transport())
            val engine = device.engine()
            val refused = MergeFixtures.id(1)
            device.library.put(snippet(refused, "x"), snippet(MergeFixtures.id(2), "y"))
            fake.plan(Fault.RefuseRecord(refused, "rate_limited", 40), "POST batch")
            val state = engine.sync()
            assertEquals(1, fake.recordCount(phone.library))
            assertEquals(emptyMap(), engine.heldRecords.value)
            assertIsNot<SyncEngineState.Idle>(state)
        }
    }

    /** The engine follows pages without a limit, and the contract leaves it to the transport to end them. */
    @Test fun aFeedWithoutAnEndEndsTheRound() = FakeCloudServer().use { fake ->
        engineTest {
            val phone = CloudPhone(fake)
            val device = valueDevice(a, phone.transport())
            val engine = device.engine()
            device.library.put(snippet(MergeFixtures.id(1), "x"))
            val pages = AtomicInteger()
            // Every page is empty, and every one names another place to go on from.
            fake.rewrite = { operation, answer ->
                if (operation != "GET changes") answer else JsonObject(
                    answer + ("hasMore" to JsonPrimitive(true)) + ("cursor" to JsonPrimitive("page-${pages.incrementAndGet()}")),
                )
            }
            assertNotNull(withTimeoutOrNull(5_000) { engine.sync() }, "still asking after ${pages.get()} pages")
        }
    }

    /** The first sync of a large library over a bad connection to a server that asks for patience. */
    @Test fun thousandsOfSnippetsArriveOnceOverABadConnection() = FakeCloudServer().use { fake ->
        engineTest(seconds = 240) {
            val phone = CloudPhone(fake)
            val device = valueDevice(a, phone.transport())
            val engine = device.engine()
            val count = 2_500
            device.library.put(*(1..count).map { snippet(MergeFixtures.id(it), "s$it") }.toTypedArray())
            fun goesWell(times: Int) = fake.plan(Fault.Before {}, "POST batch", times)
            goesWell(40)
            fake.plan(Fault.LostRequest, "POST batch")
            goesWell(50)
            fake.plan(Fault.LostAnswer, "POST batch")
            goesWell(30)
            fake.plan(Fault.Refuse(429, "rate_limited", 90), "POST batch")

            // One request went missing: the engine comes back for the rest by itself.
            assertIs<SyncEngineState.Offline>(engine.sync(bypassingBackoff = true))
            assertEquals(400, fake.recordCount(phone.library))
            // What the lost answer was about is stored, and found by the fetch.
            assertIs<SyncEngineState.Offline>(engine.sync(bypassingBackoff = true))
            assertEquals(910, fake.recordCount(phone.library))
            val now = device.clock.time
            val limited = assertIs<SyncEngineState.Offline>(engine.sync(bypassingBackoff = true))
            assertEquals(1_210, fake.recordCount(phone.library))
            assertTrue(limited.retryAfter >= now + 90, "the server knows best when to come back")
            assertIdle(engine.sync(bypassingBackoff = true))
            assertEquals(count, fake.recordCount(phone.library))
            assertEquals(count, fake.changeCount(phone.library), "nothing was stored twice")

            val other = valueDevice("bbbbbbb2", CloudPhone(fake, phone.account, phone.library).transport())
            assertIdle(other.engine().sync())
            assertEquals(count, other.library.envelopes.size)
        }
    }

    /** Refused before anything was stored: the pause the server asks for is the engine's. */
    @Test fun theServersPauseIsTheEngines() = FakeCloudServer().use { fake ->
        engineTest {
            val phone = CloudPhone(fake)
            val device = valueDevice(a, phone.transport())
            val engine = device.engine()
            device.library.put(snippet(MergeFixtures.id(1), "x"))
            for (operation in listOf("GET space", "POST batch", "GET changes")) {
                fake.plan(Fault.Refuse(429, "rate_limited", 700), operation)
                val now = device.clock.time
                val state = assertIs<SyncEngineState.Offline>(engine.sync(bypassingBackoff = true), operation)
                assertTrue(state.retryAfter >= now + 700, operation)
            }
            assertIdle(engine.sync(bypassingBackoff = true))
        }
    }
}
