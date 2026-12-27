package com.khm.snippets.core.sync.app

import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.engine.EngineTestScope
import com.khm.snippets.core.sync.engine.HeldRecordHistories
import com.khm.snippets.core.sync.engine.MakeUserDevice
import com.khm.snippets.core.sync.engine.NestedCopyHistories
import com.khm.snippets.core.sync.engine.ReviewedHistories
import com.khm.snippets.core.sync.engine.TestDevice
import com.khm.snippets.core.sync.engine.UserDevice
import com.khm.snippets.core.sync.transport.SyncTransport

/** A device with the library the app has ([StoreLibrary]). */
private object OverTheStore : MakeUserDevice {
    override val libraryWrites = setOf("write:snippets.json", "write:vault.json")

    override fun EngineTestScope.make(name: String, transport: SyncTransport, vault: TestVault?, now: () -> Double): UserDevice =
        TestDevice(name, transport, sealer, dispatcher) { disk, storage ->
            StoreLibrary(disk, storage, name, vault, dispatcher, storage.protocolLocations("0123456789abcdef0123456789abcdef")!!, now)
        }
}

/** What a review of the engine found, over the real store and vault. */
class StoreReviewedHistoriesTest : ReviewedHistories(OverTheStore)

/** The records that cannot be sent, over the real store and vault. */
class StoreHeldRecordsTest : HeldRecordHistories(OverTheStore)

/** A conflict inside a conflict copy, over the real store and vault. */
class StoreNestedCopyTest : NestedCopyHistories(OverTheStore)
