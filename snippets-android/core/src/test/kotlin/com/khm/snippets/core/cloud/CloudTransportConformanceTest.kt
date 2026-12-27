package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudPhone
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportConformanceTest
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.After
import kotlin.test.assertTrue

/** The transport contract over [FakeCloudServer], in pages of seven records. */
class CloudTransportConformanceTest : SyncTransportConformanceTest() {
    private val servers = ArrayList<FakeCloudServer>()
    private val phones = HashMap<SyncTransport, CloudPhone>()

    override fun newTransport(): SyncTransport {
        val fake = FakeCloudServer().also(servers::add)
        fake.pageLimit = 7
        val phone = CloudPhone(fake)
        return phone.transport().also { phones[it] = phone }
    }

    /** A second device of the account, with a session of its own. */
    override suspend fun writeFromAnotherDevice(transport: SyncTransport, records: List<WireRecord>) {
        val phone = phones.getValue(transport)
        submitAsPeer(CloudPhone(phone.fake, phone.account, phone.library).transport(), records)
    }

    override val emptyBatchFailure get() = permanent("invalid_batch_size")

    override fun runConformance(block: suspend CoroutineScope.() -> Unit) = runBlocking { block() }

    @After fun checkTheRequestsAndClose() {
        for (server in servers) {
            assertTrue(server.calls.none { it.status == 400 }, "the server understood every request: ${server.calls}")
            server.close()
        }
    }
}
