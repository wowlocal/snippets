package com.khm.snippets.core.sync.app

import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.engine.SimulatedHistories

/**
 * The random histories of `EngineSimulationTest`, over the library the app has: the real
 * store, vault, bookkeeping and bridge ([StoreLibrary]). The same properties replay a seed or
 * run more of them.
 */
class StoreSimulationTest : SimulatedHistories({ device, storage ->
    StoreLibrary(
        device.disk, storage, device.name, if (options.secure) TestVault.SHARED else null, dispatcher,
        storage.protocolLocations("0123456789abcdef0123456789abcdef")!!, device::now,
    )
})
