package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.testing.ICloudFixture
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The library in iCloud is gone. Only an Apple device can put it back: this one stops, and looks for
 * it again when the user says so (`docs/spec/05-icloud.md` §5.5). The app calls that Check Again.
 */
class ICloudResetTest {
    private val phoneName = "aaaaaaa1"
    private val apple = "bbbbbbb2"

    private fun edit(id: UUID, content: String, ms: Long, device: String) = MergeFixtures.plainEnvelope(id, ms, device, content, name = content)

    private fun EngineTestScope.appleSends(fixture: ICloudFixture, vararg envelopes: SyncEnvelope) =
        fixture.writeAsAppleDevice(*envelopes.map(::seal).toTypedArray())

    private fun inICloud(fixture: ICloudFixture): Set<UUID> = fixture.fake.recordNames().mapTo(HashSet(), UUID::fromString)

    @Test fun aLibraryThatIsGoneIsLookedForAgainAndMergedOnceAnAppleDeviceHasRestoredIt() = ICloudFixture().use { fixture ->
        engineTest {
            val device = valueDevice(phoneName, fixture.phone().transport(sealer))
            val engine = device.engine()
            val shared = UUID.randomUUID()
            val onlyHere = UUID.randomUUID()
            val fromApple = UUID.randomUUID()
            appleSends(fixture, edit(shared, "shared", 1_000, apple))
            device.library.put(edit(onlyHere, "sent from here", 1_000, phoneName))
            assertIdle(engine.sync())
            assertEquals(setOf(shared, onlyHere), inICloud(fixture))

            fixture.fake.deleteZone(CloudKitSchema.LIBRARY_ZONE)
            val unsent = UUID.randomUUID()
            device.library.put(edit(unsent, "written meanwhile", 2_000, phoneName))
            assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET)

            // Looking changes nothing while it is gone.
            repeat(2) {
                assertIdle(engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE))
                assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET)
                assertEquals(setOf(shared, onlyHere, unsent), device.library.envelopes.keys)
                assertEquals(emptySet(), fixture.fake.zoneNames())
            }

            // The Apple device never got what was sent from here last. It is no deletion.
            fixture.fake.createZone(CloudKitSchema.LIBRARY_ZONE)
            appleSends(fixture, edit(shared, "shared", 1_000, apple), edit(fromApple, "new", 3_000, apple))
            assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET)
            engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
            repeat(3) { assertIdle(engine.sync()) }
            val everything = setOf(shared, onlyHere, unsent, fromApple)
            assertEquals(everything, device.library.envelopes.keys)
            assertEquals(everything, inICloud(fixture))
        }
    }

    /** Nothing says any more which text came from which, so both are kept. */
    @Test fun aSnippetEditedOnTheAppleDeviceMeanwhileKeepsBothTexts() = ICloudFixture().use { fixture ->
        engineTest {
            val device = valueDevice(phoneName, fixture.phone().transport(sealer))
            val engine = device.engine()
            val id = UUID.randomUUID()
            appleSends(fixture, edit(id, "before", 1_000, apple))
            assertIdle(engine.sync())
            fixture.fake.deleteZone(CloudKitSchema.LIBRARY_ZONE)
            assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET)
            fixture.fake.createZone(CloudKitSchema.LIBRARY_ZONE)
            appleSends(fixture, edit(id, "after", 3_000, apple))
            engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
            repeat(3) { assertIdle(engine.sync()) }
            assertEquals("after", contentOf(device.library.envelopes[id]))
            assertEquals(setOf("after", "before"), device.library.envelopes.values.mapTo(HashSet()) { contentOf(it)!! })
            assertEquals(device.library.envelopes.keys, inICloud(fixture))
        }
    }

    /** The process dies while it looks: the user is asked once more, and nothing is lost. */
    @Test fun aRestartWhileLookingLosesNothing() = ICloudFixture().use { fixture ->
        engineTest {
            val transport = HookedTransport(fixture.phone().transport(sealer))
            val device = valueDevice(phoneName, transport)
            val id = UUID.randomUUID()
            device.library.put(edit(id, "sent", 1_000, phoneName))
            assertIdle(device.engine().sync())
            fixture.fake.deleteZone(CloudKitSchema.LIBRARY_ZONE)
            val engine = device.relaunched()
            assertHalted(engine.sync(), HaltReason.REMOTE_DATA_RESET)
            fixture.fake.createZone(CloudKitSchema.LIBRARY_ZONE)
            engine.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
            transport.loseNextReply()
            assertFailsWith<ProcessDeath> { engine.sync() }

            val restarted = device.relaunched()
            if (restarted.state.value.isHalted) {
                assertEquals(SyncRecoveryAction.RECLAIM_RECOVERY, restarted.recoveryAction)
                restarted.performRecovery(SyncRecoveryAction.RECLAIM_RECOVERY)
                restarted.performRecovery(SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE)
            }
            repeat(2) { assertIdle(restarted.sync()) }
            assertEquals(setOf(id), inICloud(fixture))
            assertEquals(setOf(id), device.library.envelopes.keys)
        }
    }
}
