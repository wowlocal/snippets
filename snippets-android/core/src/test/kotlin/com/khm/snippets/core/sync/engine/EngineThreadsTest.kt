package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.sync.testing.InMemoryTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.Test
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The engine on real threads, as the app runs it: one confined dispatcher per device, file
 * and CPU work on a pool, and callers from anywhere. The other engine tests run on one
 * thread, where a missing hop back to the confined dispatcher could not be seen.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EngineThreadsTest {

    private class User(val device: TestDevice<ValueLibrary>, val confined: CoroutineDispatcher, var engine: SyncEngine)

    @Test fun manyCallersOnManyThreadsLoseNothing() = engineTest {
        val backend = InMemoryTransport(pageSize = 3)
        val clock = AtomicLong(2_000_000)
        val users = List(3) { index ->
            // Not the thread-confined dispatcher of the test: a slice of the pool, which changes threads.
            val confined = Dispatchers.Default.limitedParallelism(1)
            val device = valueDevice("aaaaaaa${index + 1}", backend)
            val dispatchers = SyncEngineDispatchers(confined, Dispatchers.IO)
            User(device, confined, device.engine(2, dispatchers = dispatchers))
        }
        coroutineScope {
            for ((index, user) in users.withIndex()) {
                val random = MergeRandom(41L + index)
                // Writes a record of its own again and again, on the thread of the library.
                launch(Dispatchers.Default) {
                    for (step in 0 until 60) {
                        withContext(user.confined) {
                            val id = UUID(index + 1L, (step % 5).toLong())
                            user.device.library.put(
                                MergeFixtures.plainEnvelope(id, clock.addAndGet(5), user.device.name, "$index-${step % 5}-$step"),
                            )
                        }
                        repeat(random.int(4)) { yield() }
                    }
                }
                repeat(3) {
                    launch(Dispatchers.IO) { repeat(25) { user.engine.sync(bypassingBackoff = true) } }
                }
                // Callers that lose patience.
                launch(Dispatchers.Default) {
                    repeat(25) {
                        val caller = launch { user.engine.sync(bypassingBackoff = true) }
                        repeat(random.int(30)) { yield() }
                        caller.cancel()
                    }
                }
            }
        }
        // Closing from another thread, while a round may be running, hands the files over.
        for (user in users) {
            coroutineScope {
                launch(Dispatchers.IO) { user.engine.sync(bypassingBackoff = true) }
                launch(Dispatchers.Default) { user.engine.close() }
            }
            user.engine = user.device.engine(2, dispatchers = SyncEngineDispatchers(user.confined, Dispatchers.IO))
        }
        repeat(6) { for (user in users) assertIdle(user.engine.sync(bypassingBackoff = true)) }

        val expected = (0 until 3).flatMap { index -> (0 until 5).map { "$index-$it-${55 + it}" } }.toSet()
        for (user in users) {
            assertEquals(expected, user.device.library.envelopes.values.mapNotNull(::contentOf).toSet(), user.device.name)
            assertEquals(15, user.device.library.envelopes.size, "nobody else wrote these records, so there is nothing to keep beside them")
            assertTrue(user.device.journal.isEmpty)
            assertEquals(emptyList(), user.device.events.unexpected)
        }
    }
}
