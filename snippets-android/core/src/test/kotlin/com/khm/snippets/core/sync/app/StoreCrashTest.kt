package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.sync.engine.CrashHistories
import com.khm.snippets.core.sync.engine.TestDevice

/**
 * The process dies at every durable step of a round over the real store and vault: before
 * and after each write of the library, the vault, the sidecar, the journal and the base.
 */
class StoreCrashTest : CrashHistories({ name, transport, vault ->
    var time = 1_790_000_000_000L
    TestDevice(name, transport, sealer, dispatcher) { disk, storage ->
        StoreLibrary(
            disk, storage, name, vault, dispatcher, storage.protocolLocations("0123456789abcdef0123456789abcdef")!!,
        ) { AppleTime.fromUnixMillis(time++) }
    }
})
