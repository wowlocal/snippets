package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.projection.SecureConflict
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireRecord
import org.junit.Ignore
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Reproductions of defects found in a review of the sync core, ignored until they are fixed, and their controls. */
class EngineReviewTest {

    private val a = "aaaaaaa1"
    private val b = "bbbbbbb2"

    /** What the app has: a library that can file sealed losing versions, whether or not this device has a vault yet. */
    private class AppLibrary(private val files: FileLibrary) : SyncLibraryAccess by files {
        override val supportsSecureConflictMaterialization: Boolean get() = true
        override suspend fun prepareConflictCopyEvidence(envelopes: List<SyncEnvelope>) = files.prepareConflictCopyEvidence(envelopes)
        override suspend fun materializeConflictPrerequisites(recovery: SyncJournal.ConflictPrerequisiteRecovery) =
            files.materializeConflictPrerequisites(recovery)
        override suspend fun resolveConflictCarriers(resolutions: List<SyncJournal.ConflictCarrierResolution>) =
            files.resolveConflictCarriers(resolutions)
        override suspend fun retainConflictPrerequisiteInstallReceipts(ids: Set<UUID>) =
            files.retainConflictPrerequisiteInstallReceipts(ids)
    }

    /** The control: without a losing version, a device that has no vault waits, and goes on syncing. */
    @Test fun aDeviceWithoutAVaultWaitsForASecureRecord() = engineTest {
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(SecureConflict().ancestor)))
        val device = fileDevice(a, backend)
        val engine = device.engine(library = AppLibrary(device.library))
        repeat(3) { assertIs<SyncEngineState.WaitingForVault>(engine.sync()) }
    }

    @Ignore("Defect: the staged secure record counts as this library, which cannot be read without a vault.")
    @Test fun aDeviceWithoutAVaultWaitsForASecureRecordWithALosingVersion() = engineTest {
        val backend = InMemoryTransport()
        backend.seed(listOf(seal(SecureConflict().survivor)))
        val device = fileDevice(a, backend)
        val engine = device.engine(library = AppLibrary(device.library))
        repeat(3) { round -> assertIs<SyncEngineState.WaitingForVault>(engine.sync(), "round $round: ${engine.state.value}") }
    }

    private suspend fun EngineTestScope.healsFromAnotherVault(foreign: SecureConflict.() -> SyncEnvelope) {
        val backend = InMemoryTransport()
        val rival = SecureConflict(vault = TestVault.RIVAL)
        backend.seed(listOf(seal(rival.foreign())))
        val device = fileDevice(a, backend, TestVault.SHARED)
        val engine = device.engine(followUpRounds = 2)
        assertHalted(engine.sync(), HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT)
        // The other device has moved to the vault of this one and sealed the record again.
        backend.seed(listOf(seal(TestVault.SHARED.envelope(SecureConflict.SOURCE_ID, "sealed again", 9_000, b))))
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        repeat(2) { assertIdle(engine.sync()) }
        assertEquals("sealed again", device.library.body(SecureConflict.SOURCE_ID))
    }

    /** The control. */
    @Test fun aRecordOfAnotherVaultHealsWhenItIsSealedAgain() = engineTest { healsFromAnotherVault { ancestor } }

    @Ignore("Defect: the staged losing version of another vault stops every later round before its fetch.")
    @Test fun aRecordOfAnotherVaultWithALosingVersionHealsWhenItIsSealedAgain() = engineTest { healsFromAnotherVault { survivor } }

    private class AccountTransport(var account: Byte) : SyncTransport by InMemoryTransport() {
        val memory = InMemoryTransport()
        val resetsInto = ArrayList<Byte>()
        private val identity get() = SyncAccountIdentity(ByteArray(32) { account })

        override suspend fun preflightScope() = SyncScopePreflight(identity, null)
        override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) {
            if (expectedIdentity != identity) throw SyncTransportFailure.AccountChanged()
            resetsInto.add(account)
        }

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch = memory.fetchChanges(since).copy(accountIdentity = identity)
        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission =
            memory.submit(records, at).copy(accountIdentity = identity)
    }

    /**
     * The user agrees to use account 2. Before the round that this allows, the owner of the
     * engine stops it for another reason, and the account changes again.
     */
    @Ignore("Defect: SyncEngine.halt keeps an approved reset, which then runs for an account nobody reviewed.")
    @Test fun anotherStopEndsTheAgreementToUseAnAccount() = engineTest {
        val transport = AccountTransport(1)
        val device = valueDevice(a, transport)
        device.library.put(envelope(SecureConflict.SOURCE_ID, "mine"))
        val engine = device.engine()
        assertIdle(engine.sync())
        transport.account = 2
        assertHalted(engine.sync(), HaltReason.ACCOUNT_CHANGED)
        engine.performRecovery(SyncRecoveryAction.USE_CURRENT_ACCOUNT)
        assertHalted(engine.halt(HaltReason.VAULT_UNREADABLE, testDetail), HaltReason.VAULT_UNREADABLE)
        transport.account = 3
        engine.performRecovery(SyncRecoveryAction.CHECK_AGAIN)
        val state = engine.sync()
        assertTrue(transport.resetsInto.isEmpty(), "nobody agreed to account ${transport.resetsInto}; $state")
        assertHalted(state, HaltReason.ACCOUNT_CHANGED)
    }

    // The same through real devices

    /** A device with a clock of its own. */
    private fun EngineTestScope.phone(name: String, transport: SyncTransport, vault: TestVault?, time: () -> Long): SimpleFileDevice {
        lateinit var device: SimpleFileDevice
        device = TestDevice(name, transport, sealer, dispatcher) { disk, _ ->
            FileLibrary(disk, name, vault, { AppleTime.fromUnixMillis(time()) }) {
                if (device.hasBase) device.journal.projectionKnowledge(device.base).envelopes else emptyMap()
            }
        }
        return device
    }

    /**
     * Two devices have the same plain snippet. B moves it into its vault and A edits it, not
     * knowing of that. Then B takes it out of the vault again.
     */
    private inner class MovedMeanwhile(private val scope: EngineTestScope, vaultOfA: TestVault?, vaultOfB: TestVault, aIsLater: Boolean) {
        val backend = AccountTransport(1)
        private var time = 1_790_000_000_000L
        val deviceA = scope.phone(a, backend, vaultOfA) { time }
        private val deviceB = scope.phone(b, backend, vaultOfB) { time }
        lateinit var engineA: SyncEngine
        private val aMs = if (aIsLater) 20_000L else 10_000L

        suspend fun play(expected: (SyncEngineState) -> Unit) {
            engineA = deviceA.engine(followUpRounds = 2, library = AppLibrary(deviceA.library))
            val engineB = deviceB.engine(followUpRounds = 2, library = AppLibrary(deviceB.library))
            deviceA.library.add(SecureConflict.SOURCE_ID, "first", name = "Name")
            assertIdle(engineA.sync())
            assertIdle(engineB.sync())
            time += aMs
            deviceA.library.edit(SecureConflict.SOURCE_ID, body = "of A")
            time += 15_000L - aMs
            deviceB.library.promote(SecureConflict.SOURCE_ID)
            assertIdle(engineB.sync())
            expected(engineA.sync())
            time += 100_000
            deviceB.library.demote(SecureConflict.SOURCE_ID)
            repeat(2) { assertIdle(engineB.sync()) }
            // From here on nothing secure is on the backend or on A.
            assertTrue(held().values.none { it.secure && !it.deleted })
            deviceA.library.add(OTHER_ID, "written on A since", name = "Other")
        }

        fun held(): Map<UUID, SyncEnvelope> = with(scope) { backend.memory.held() }

        /** The user does whatever A asks for, for as long as anybody would. */
        suspend fun goOn(): List<SyncEngineState> = List(4) {
            engineA.recoveryAction?.let { engineA.performRecovery(it) }
            engineA.sync(bypassingBackoff = true)
        }

        fun assertPublished(states: List<SyncEngineState>) {
            val published = held().values.mapNotNull(::contentOf).toSet()
            assertTrue("written on A since" in published, "$states")
            assertTrue("of A" in published, "$states")
            assertIdle(states.last())
        }
    }

    /** The control: when A wrote first, its text becomes the conflict copy, and nothing is sealed inside a record. */
    @Test fun aStopForAnotherVaultEndsWhenTheRecordHasLeftIt() = engineTest {
        val world = MovedMeanwhile(this, TestVault.SHARED, TestVault.RIVAL, aIsLater = false)
        world.play { assertHalted(it, HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT) }
        world.assertPublished(world.goOn())
    }

    @Ignore("Defect: the staged losing version of another vault stops every later round before its fetch.")
    @Test fun aStopForAnotherVaultEndsWhenTheRecordHasLeftItAfterAnEditHere() = engineTest {
        val world = MovedMeanwhile(this, TestVault.SHARED, TestVault.RIVAL, aIsLater = true)
        world.play { assertHalted(it, HaltReason.VAULT_UNREADABLE, SyncHaltCode.OTHER_VAULT) }
        world.assertPublished(world.goOn())
    }

    /** The control. */
    @Test fun anEditWithoutAVaultIsPublishedWhenTheRecordHasLeftTheVault() = engineTest {
        val world = MovedMeanwhile(this, null, TestVault.SHARED, aIsLater = false)
        world.play { assertIs<SyncEngineState.WaitingForVault>(it) }
        world.assertPublished(world.goOn())
    }

    @Ignore("Defect: a sealed losing version staged without a vault holds the edit back for good.")
    @Test fun aLaterEditWithoutAVaultIsPublishedWhenTheRecordHasLeftTheVault() = engineTest {
        val world = MovedMeanwhile(this, null, TestVault.SHARED, aIsLater = true)
        world.play { assertIs<SyncEngineState.WaitingForVault>(it) }
        world.assertPublished(world.goOn())
    }

    @Ignore("Defect: a sealed losing version staged without a vault makes every reset impossible.")
    @Test fun aDeviceWithoutAVaultCanChangeItsAccountAfterThat() = engineTest {
        val world = MovedMeanwhile(this, null, TestVault.SHARED, aIsLater = true)
        world.play { assertIs<SyncEngineState.WaitingForVault>(it) }
        world.backend.account = 2
        assertHalted(world.engineA.sync(), HaltReason.ACCOUNT_CHANGED)
        val states = world.goOn()
        assertEquals(listOf<Byte>(2), world.backend.resetsInto, "$states")
    }

    // Large snippets

    /** A body can be pasted that no backend takes. It is one snippet; the others have nothing to do with it. */
    @Ignore("Defect, as in Swift: one snippet above the wire limit stops sync for the whole library.")
    @Test fun aSnippetTooLargeToSendDoesNotStopTheOthers() = engineTest {
        val backend = InMemoryTransport()
        val device = fileDevice(a, backend)
        val engine = device.engine(followUpRounds = 2)
        device.library.add(SecureConflict.SOURCE_ID, "x".repeat(700_000), name = "Large")
        device.library.add(OTHER_ID, "small", name = "Small")
        val states = List(3) { engine.sync(bypassingBackoff = true) }
        assertTrue("small" in backend.held().values.map(::contentOf), "$states")
    }

    /** Both versions can be sent. Only the conflict copy of the older one, with its longer name and its provenance, cannot. */
    @Ignore("Defect, as in Swift: a conflict copy above the wire limit stops sync for the whole library.")
    @Test fun aConflictOfTwoLargeBodiesDoesNotStopTheOthers() = engineTest {
        val backend = InMemoryTransport()
        val id = SecureConflict.SOURCE_ID
        fun large(letter: String, ms: Long, device: String): SyncEnvelope {
            val fixed = envelope(id, "Large", "", ms, device).canonicalBytes().size
            val body = letter.repeat(ConflictCopies.MAXIMUM_WIRE_CANONICAL_BYTES - fixed - 40)
            return envelope(id, "Large", body, ms, device).also {
                assertTrue(it.canonicalBytes().size in ConflictCopies.MAXIMUM_WIRE_CANONICAL_BYTES - 50..ConflictCopies.MAXIMUM_WIRE_CANONICAL_BYTES)
            }
        }
        val device = valueDevice(a, backend)
        val engine = device.engine(followUpRounds = 2)
        device.library.put(envelope(id, "Large", "first", 1_000))
        assertIdle(engine.sync())
        device.library.put(large("x", 2_000, a), envelope(OTHER_ID, "Small", "small", 2_000))
        backend.seed(listOf(seal(large("y", 3_000, b)), seal(envelope(THIRD_ID, "Third", "of B", 3_000, b))))
        val states = List(3) { engine.sync(bypassingBackoff = true) }
        assertTrue(THIRD_ID in device.library.envelopes, "$states")
        assertIdle(states.last())
    }

    private companion object {
        val OTHER_ID: UUID = UUID.fromString("20000000-0000-4000-8000-000000000007")
        val THIRD_ID: UUID = UUID.fromString("20000000-0000-4000-8000-000000000008")
    }
}
