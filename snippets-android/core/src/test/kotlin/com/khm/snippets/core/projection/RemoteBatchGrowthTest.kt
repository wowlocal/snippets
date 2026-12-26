package com.khm.snippets.core.projection

import com.khm.snippets.core.merge.MergeFixtures.id
import com.khm.snippets.core.testing.Growth.assertLinear
import com.khm.snippets.core.wire.SyncEnvelope
import org.junit.Test
import kotlin.test.assertEquals

/** [RemoteApplication.apply] runs under the library guard. */
class RemoteBatchGrowthTest {

    private val vault = TestVault.SHARED

    /** Records from before the vault stamp are looked up in the vault one by one. */
    @Test fun aLargeBatchOfUnstampedEchoes() {
        val stamped = vault.envelope(id(1), "secret", 100, DEVICE_A)
        val records = List(20_000) { LibraryProjection.vaultRecord(stamped)!!.copy(id = id(it)) }
        val envelopes = List(20_000) { stamped.copy(id = id(it)).withExtension(SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY, null) }
        assertLinear("unstamped batch", 5_000) { count ->
            val library = LibrarySnapshot(emptyList(), vault.document(records.take(count)))
            val batch = envelopes.take(count)
            assertEquals(count, RemoteApplication.prepare(batch, library, vault.open).applicable.size)
            val applied = RemoteApplication.apply(batch, library, vault.open, expectedPrimary = emptyMap())
            assertEquals(count, applied.appliedEnvelopes.size)
        }
    }
}
