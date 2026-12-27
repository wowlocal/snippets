package com.khm.snippets.android.testing

import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.sync.app.SyncBackend
import com.khm.snippets.core.sync.app.SyncConnection
import com.khm.snippets.core.sync.app.SyncProviderId
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.SyncKeyMaterial

/** A provider whose servers are in memory. Installations that share [cloud] share the library. */
class MemoryBackend(override val id: SyncProviderId, val cloud: InMemoryTransport = InMemoryTransport()) : SyncBackend {
    /** Null: not connected. */
    @Volatile var key: String? = "%032x".format(id.ordinal + 1)

    /** Runs before every fetch: a round can be held here. */
    @Volatile var beforeFetch: suspend () -> Unit = {}

    /** Throw to fail when the provider is asked who it is. */
    @Volatile var beforePreflight: suspend () -> Unit = {}

    /** Throw to fail at `open`. */
    @Volatile var beforeOpen: () -> Unit = {}
    private val material = ByteArray(64) { 7 }

    override suspend fun locationKey(): String? = key

    override suspend fun open(locations: ProtocolLocations): SyncConnection {
        beforeOpen()
        val transport = object : SyncTransport by cloud {
            override suspend fun preflightScope(): SyncScopePreflight {
                beforePreflight()
                return cloud.preflightScope()
            }

            override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
                beforeFetch()
                return cloud.fetchChanges(since)
            }
        }
        return SyncConnection(transport, SyncKeyMaterial.sealer(material), SyncConnection.fingerprintOf(material))
    }
}
