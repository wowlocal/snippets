package com.khm.snippets.core.icloud

import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.icloud.testing.ICloudPhone
import com.khm.snippets.core.icloud.testing.sealed
import com.khm.snippets.core.icloud.testing.sealerOf
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.projection.InteropCases
import com.khm.snippets.core.projection.InteropCases.snippets
import com.khm.snippets.core.projection.InteropCases.text
import com.khm.snippets.core.projection.SharedBackend
import com.khm.snippets.core.projection.SharedLibrary
import com.khm.snippets.core.projection.SwiftDeviceTool
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireRecord
import java.io.Closeable
import java.io.File
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A phone and an Apple device on one iCloud library: this transport and the shipping Swift
 * code meet in one zone of [FakeCloudKit]. Live only; `tools/swift-interop/checks/projection-interop/run.sh`
 * builds the Swift side and sets the environment.
 *
 * Swift runs its real engine, bridge, stores, vault and iCloud transport; only CKSyncEngine
 * is replaced (`CloudKit.swift` in the tool). On this side [SharedLibrary]'s Kotlin device
 * stands in for the engine; `SwiftEngineInteropTest` does the same with the real one.
 */
class ICloudInteropTest {

    private val material = ByteArray(SyncKeyMaterial.MATERIAL_BYTE_COUNT) { 0x5A }

    /** The zone both devices use, and the phone's side of it: deltas from a cursor, as the engine reads them. */
    private inner class ICloudBackend(folder: File, pageLimit: Int) : SharedBackend, Closeable {
        val fake = FakeCloudKit().also { it.pageLimit = pageLimit }
        val phone = ICloudPhone(fake, folder)
        private val transport = phone.transport(SyncKeyMaterial.sealer(material))
        private val held = LinkedHashMap<UUID, WireRecord>()
        private var cursor: SyncCursor? = null

        override val swiftDevice: List<Pair<String, Any?>>
            get() = listOf("iCloudOrigin" to fake.origin, "iCloudUser" to FakeCloudKit.DEVICE_USER)

        override fun fetch(): List<WireRecord> = runBlocking {
            do {
                val page = transport.fetchChanges(cursor)
                check(!page.isFullResync) { "every cursor is honoured here" }
                for (record in page.records) held[record.id] = record
                cursor = page.cursor
            } while (page.hasMore)
            transport.acknowledgeFetched(cursor)
            held.values.toList()
        }

        override fun push(records: List<WireRecord>): Set<UUID> = runBlocking {
            val submission = transport.submit(records, cursor)
            for (result in submission.results) {
                val refused = result.outcome as? SyncSubmitOutcome.Rejected ?: continue
                assertIs<SyncRejection.Conflict>(refused.rejection)
            }
            submission.acceptedIds.toSet()
        }

        /** The Apple device has no web token. */
        override val submittedBySwift: Int
            get() = fake.calls.filter { it.webToken == null && it.path.endsWith("records/modify") }
                .sumOf { it.body!!.getValue("operations").jsonArray.size }

        override fun close() {
            assertEquals(1, fake.mostAtOnce.get(), "the phone sends one request at a time")
            assertTrue(fake.calls.all { it.status == 200 }, "${fake.calls.map { it.status }.toSet()}")
            phone.close()
            fake.close()
        }
    }

    private fun work(): File {
        val directory = System.getenv("PROJECTION_INTEROP_DIR")
        assumeTrue("set PROJECTION_INTEROP_TOOL and PROJECTION_INTEROP_DIR", directory != null && System.getenv("PROJECTION_INTEROP_TOOL") != null)
        return File(directory!!, "icloud").apply { mkdirs() }
    }

    private fun <T> withTool(name: String, block: (SwiftDeviceTool, File) -> T): T {
        val folder = File(work(), name).apply { mkdirs() }
        return SwiftDeviceTool(File(System.getenv("PROJECTION_INTEROP_TOOL")), folder).use { block(it, folder) }
    }

    /** What must have happened, each at least once and on each side, before the run counts. */
    private val required: List<String> = listOf("kotlin", "swift").flatMap { side ->
        listOf(
            "adds secure", "adds ordinary", "secure body", "secure name", "secure delete", "secure demote",
            "ordinary promote", "ordinary body", "ordinary delete",
        ).map { "$side $it" }
    } + listOf(
        "secure on both sides: body and body", "secure on both sides: body and delete", "secure on both sides: body and demote",
        "ordinary on both sides: body and promote", "kotlin locked", "swift locked", "settled comparison",
    )

    @Test fun liveSecureSnippetsInBothDirectionsThroughICloud() {
        work()
        val count = System.getenv("PROJECTION_INTEROP_LIBRARIES")?.toInt() ?: 300
        val seed = System.getenv("PROJECTION_INTEROP_SEED")?.toLong() ?: 0x1C10_0D5E
        val tally = TreeMap<String, Int>()
        val pool = Executors.newFixedThreadPool(TOOLS)
        val failures = try {
            (0 until TOOLS).map { part ->
                pool.submit<List<String>> {
                    withTool("sync-$part") { tool, folder ->
                        (part until count step TOOLS).mapNotNull { index ->
                            val events = ArrayList<String>()
                            val failure = try {
                                ICloudBackend(File(folder, "phone-$index"), pageLimit = 1 + index % 5).use { backend ->
                                    SharedLibrary(tool, backend, MergeRandom(seed + index * 7919L), events).live()
                                }
                                null
                            } catch (failure: Throwable) {
                                "library $index after $events: ${failure.message?.take(3_000)}"
                            }
                            synchronized(tally) { events.forEach { tally.merge(it, 1, Int::plus) } }
                            failure
                        }
                    }
                }
            }.flatMap { it.get() }
        } finally {
            pool.shutdown()
        }
        File(work().parentFile, "icloud-report.txt").writeText(
            "icloud\n" + tally.entries.joinToString("\n") { "${it.value.toString().padStart(6)}  ${it.key}" } +
                "\n$count libraries, ${failures.size} failures\n" + failures.joinToString("\n"),
        )
        assertEquals(0, failures.size, failures.take(3).joinToString("\n"))
        if (count >= 300) assertEquals(emptyList(), required.filterNot(tally::containsKey), "never happened")
    }

    /** What §1.1 and §1.2 of the specification say about shipped Apple versions, asked of the shipping code. */
    @Test fun liveAnAppleDeviceReactsToAStrangerInItsZoneAsTheDesignSays() = withTool("rules") { tool, folder ->
        val library = SyncKeyMaterial.sealer(material)
        fun state() = tool.call("sync", "device" to "mac").text("state")
        fun names() = tool.call("read", "device" to "mac").snippets().map { it.content }.toSet()
        fun FakeCloudKit.write(record: WireRecord) = put(record.id.toString(), FakeCloudKit.fields(record.rev, record.deleted, record.blob))
        fun onAMac(name: String, block: (FakeCloudKit) -> Unit) = FakeCloudKit().use { fake ->
            tool.call("backend", "key" to material.copyOf(32), "salt" to material.copyOfRange(32, 64))
            tool.call(
                "open", "device" to "mac", "deviceID" to "aabbccdd", "library" to InteropCases.library(emptyList()),
                "iCloudOrigin" to fake.origin, "iCloudUser" to FakeCloudKit.DEVICE_USER,
            )
            assertEquals("idle", state(), name)
            assertEquals(setOf(CloudKitSchema.LIBRARY_ZONE), fake.zoneNames(), "a Mac creates the zone")
            fake.write(sealed(1, sealer = library))
            assertEquals("idle", state(), name)
            assertEquals(setOf("record 1, revision 0"), names())
            block(fake)
        }
        onAMac("another record type") { fake ->
            fake.put("link", FakeCloudKit.fields("link-v1", false, byteArrayOf(1)))
            assertEquals("needsAttention", state())
        }
        onAMac("a physical deletion") { fake ->
            fake.removePhysically(sealed(1).id.toString())
            assertEquals("halted.remoteDataReset", state())
        }
        // The driver asks for the one zone, as `CloudKitSyncEngineDriver` does. That CKSyncEngine itself
        // stays quiet about another one is experiment E6.
        onAMac("another zone") { fake ->
            fake.createZone(CloudKitSchema.LINK_ZONE)
            fake.put("link", FakeCloudKit.fields("link-v1", false, byteArrayOf(1)), CloudKitSchema.LINK_ZONE)
            fake.write(sealed(2, sealer = library))
            assertEquals("idle", state())
            fake.deleteZone(CloudKitSchema.LINK_ZONE)
            assertEquals("idle", state())
            assertEquals(2, names().size)
        }
        // The reason for the key check before every write: the Mac says it is synced, for ever.
        onAMac("a record under another key") { fake ->
            fake.write(sealed(3, sealer = sealerOf(0x61)))
            repeat(3) { assertEquals("idle", state()) }
            assertEquals(1, names().size)
        }
        // And what the phone does about it.
        onAMac("a phone with an outdated key") { fake ->
            ICloudPhone(fake, File(folder, "phone")).use { phone ->
                val before = fake.recordNames()
                val failure = runCatching { runBlocking { phone.transport(sealerOf(0x61)).submit(listOf(sealed(4, sealer = sealerOf(0x61))), null) } }
                assertEquals(permanent("icloud_key_changed"), failure.exceptionOrNull())
                assertEquals(before, fake.recordNames())
            }
        }
    }

    private companion object {
        const val TOOLS = 4
    }
}
