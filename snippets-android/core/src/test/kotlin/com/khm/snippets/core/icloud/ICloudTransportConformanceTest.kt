package com.khm.snippets.core.icloud

import com.khm.snippets.core.icloud.testing.ICloudFixture
import com.khm.snippets.core.icloud.testing.ICloudPhone
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportConformanceTest
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import kotlin.test.assertEquals

/** The transport contract over [com.khm.snippets.core.icloud.testing.FakeCloudKit], in pages of seven records. */
abstract class ICloudTransportConformanceTest(private val strictTokens: Boolean) : SyncTransportConformanceTest() {
    private val fixtures = ArrayList<ICloudFixture>()
    private val peers = HashMap<SyncTransport, ICloudPhone>()

    override fun newTransport(): SyncTransport {
        val fixture = ICloudFixture().also { fixtures.add(it) }
        fixture.fake.pageLimit = 7
        fixture.fake.strictTokens = strictTokens
        return fixture.phone().transport(sealer).also { peers[it] = fixture.phone() }
    }

    /** A second phone on the same account, with a web session of its own. */
    override suspend fun writeFromAnotherDevice(transport: SyncTransport, records: List<WireRecord>) =
        submitAsPeer(peers.getValue(transport).transport(sealer), records)

    override fun runConformance(block: suspend CoroutineScope.() -> Unit) = runBlocking { block() }

    @After fun checkTheServiceAndClose() {
        for (fixture in fixtures) {
            // Two phones, one request each.
            assertEquals(true, fixture.fake.mostAtOnce.get() <= 2)
            val operations = fixture.fake.calls.mapNotNull { it.body?.get("operations") }.joinToString()
            for (word in listOf("force", "\"delete\"", "replace")) assertEquals(false, word in operations, word)
            assertEquals(setOf(CloudKitSchema.LIBRARY_ZONE), fixture.fake.zoneNames())
            fixture.close()
        }
    }
}

class ICloudStrictTokenConformanceTest : ICloudTransportConformanceTest(strictTokens = true)

class ICloudLenientTokenConformanceTest : ICloudTransportConformanceTest(strictTokens = false)
