package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitPlainCodec
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.editFile
import com.khm.snippets.core.git.testing.history
import com.khm.snippets.core.git.testing.show
import com.khm.snippets.core.git.testing.snippetFiles
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.WireCodec
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Whole devices over the real Git transport and a real `git http-backend`:
 * `GitSyncEndToEndTests` in `GitSyncTransportTests.swift`, and the simulation of
 * [EngineSimulationTest] in its two kinds of library.
 */
class GitSyncEndToEndTest {

    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"

    private fun edit(id: UUID, name: String, content: String, ms: Long, device: String) =
        MergeFixtures.plainEnvelope(id, ms, device, content, name = name, keyword = name)

    private fun gitTest(mode: GitLibraryMode = GitLibraryMode.ENCRYPTED, test: suspend EngineTestScope.(GitFixture) -> Unit) =
        GitFixture().use { fixture ->
            engineTest(seconds = 120) {
                fixture.transport("setup").initializeRepository(mode = mode)
                test(fixture)
            }
        }

    private fun EngineTestScope.gitDevice(fixture: GitFixture, name: String, mode: GitLibraryMode = GitLibraryMode.ENCRYPTED) =
        valueDevice(name, connect(fixture, name, mode))

    private fun EngineTestScope.connect(fixture: GitFixture, name: String, mode: GitLibraryMode) =
        fixture.transport(name, plainText = if (mode == GitLibraryMode.PLAIN_TEXT) GitPlainCodec(sealer) else null)

    @Test fun twoDevicesConvergeThroughOneRepository() = gitTest { fixture ->
        val mac = gitDevice(fixture, a)
        val phone = gitDevice(fixture, b)
        val macEngine = mac.engine()
        val phoneEngine = phone.engine()
        val shared = UUID.randomUUID()
        val marker = "plaintext-marker"
        mac.library.put(edit(shared, marker, "https://meet", 1_000, a))
        assertIdle(macEngine.sync())
        assertIdle(phoneEngine.sync())
        assertEquals("https://meet", contentOf(phone.library.envelopes[shared]))

        phone.library.put(edit(shared, marker, "https://meet/2", 2_000, b))
        assertIdle(phoneEngine.sync())
        assertIdle(macEngine.sync())
        assertEquals("https://meet/2", contentOf(mac.library.envelopes[shared]))

        val fromMac = UUID.randomUUID()
        val fromPhone = UUID.randomUUID()
        mac.library.put(edit(fromMac, "a", "mac", 3_000, a))
        phone.library.put(edit(fromPhone, "b", "phone", 3_000, b))
        assertIdle(macEngine.sync())
        assertIdle(phoneEngine.sync())
        assertIdle(macEngine.sync())
        assertEquals(setOf(shared, fromMac, fromPhone), mac.library.envelopes.keys)
        assertEquals(mac.library.envelopes, phone.library.envelopes)

        mac.library.remove(fromPhone)
        assertIdle(macEngine.sync())
        assertIdle(phoneEngine.sync())
        assertNull(phone.library.envelopes[fromPhone])

        val history = fixture.history()
        assertTrue("records/" in history)
        assertFalse(marker in history || "https://meet" in history, "the repository holds ciphertext only")
        fixture.assertStrictlyValid()
    }

    @Test fun aLibraryLargerThanOneBatchSyncs() = gitTest { fixture ->
        val mac = gitDevice(fixture, a)
        val phone = gitDevice(fixture, b)
        mac.library.put(*(1..60).map { edit(UUID.randomUUID(), "s$it", "c$it", 1_000, a) }.toTypedArray())
        assertIdle(mac.engine().sync())
        assertIdle(phone.engine().sync())
        assertEquals(mac.library.envelopes, phone.library.envelopes)
    }

    @Test fun plainTextLibrariesConvergeIncludingAnEditMadeInTheRepository() = gitTest(GitLibraryMode.PLAIN_TEXT) { fixture ->
        val mac = gitDevice(fixture, a, GitLibraryMode.PLAIN_TEXT)
        val phone = gitDevice(fixture, b, GitLibraryMode.PLAIN_TEXT)
        val macEngine = mac.engine()
        val phoneEngine = phone.engine()
        val id = UUID.randomUUID()
        mac.library.put(edit(id, "Signature", "Best regards", 1_000, a))
        assertIdle(macEngine.sync())
        assertIdle(phoneEngine.sync())
        assertEquals("Best regards", contentOf(phone.library.envelopes[id]))
        val path = fixture.snippetFiles().single { it.startsWith("snippets/signature-") }

        fixture.editFile(path) { it.replace("Best regards", "Kind regards") }
        assertIdle(phoneEngine.sync())
        assertIdle(macEngine.sync())
        assertEquals("Kind regards", contentOf(phone.library.envelopes[id]))
        assertEquals("Kind regards", contentOf(mac.library.envelopes[id]))

        mac.library.put(edit(id, "Signature", "Cheers", 1_900_000_000_000, a))
        assertIdle(macEngine.sync())
        assertIdle(phoneEngine.sync())
        assertEquals("Cheers", contentOf(phone.library.envelopes[id]))
        assertTrue("Cheers" in fixture.show(path))
    }

    /** The engine is developed against `InMemoryTransport`; Git has to lead it to the same result. */
    @Test fun concurrentEditsMatchTheReferenceTransport() = gitTest { fixture ->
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
        val reference = run { memory }
        assertEquals(reference, run { connect(fixture, "parity-$it", GitLibraryMode.ENCRYPTED) })
        assertEquals(listOf(listOf<String?>("mac edit", "phone edit"), listOf<String?>("mac edit", "phone edit")), reference)
    }

    private fun simulate(mode: GitLibraryMode, options: SimulatedWorld.Options) {
        val count = System.getProperty("engine.gitSimulations")?.toLong() ?: 4
        val seeds = System.getProperty("engine.seed")?.toLong()?.let { it..it } ?: 1..count
        for (seed in seeds) gitTest(mode) { fixture ->
            val world = SimulatedWorld(MergeRandom(seed * 0x5DEECE66DL + mode.ordinal), listOf(a, b), options, dispatcher) { world, name ->
                fixture.transport(name, plainText = if (mode == GitLibraryMode.PLAIN_TEXT) GitPlainCodec(world.sealer) else null)
            }
            try {
                world.play(12)
                world.settle()
                val held = connect(fixture, "reader", mode).fetchChanges(null).records
                world.verify(held = held.associate { it.id to WireCodec.open(it, sealer) })
                fixture.assertStrictlyValid()
            } catch (failure: Throwable) {
                throw AssertionError("$mode, seed $seed: $failure\n${world.log.joinToString("\n")}", failure)
            }
        }
    }

    @Test fun randomHistoriesOverAnEncryptedLibrary() = simulate(GitLibraryMode.ENCRYPTED, SimulatedWorld.Options(secure = true))

    @Test fun randomHistoriesOverAPlainTextLibrary() = simulate(GitLibraryMode.PLAIN_TEXT, SimulatedWorld.Options(secure = true))
}
