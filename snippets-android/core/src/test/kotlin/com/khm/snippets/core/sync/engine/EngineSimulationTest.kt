package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.projection.TestVault
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor

/**
 * Random histories of one to three devices on the real engine, journal, projection and
 * merge; see [SimulatedWorld] for the faults and the oracle.
 *
 * `./gradlew :core:test --tests '*EngineSimulationTest*' -Pengine.simulations=20000
 * -Pengine.threads=8` runs that many histories of every kind instead of the short default.
 * A failure names its seed; `-Pengine.seed=17` replays that one alone and prints it, and
 * `-Pengine.first=18` begins after it.
 */
class EngineSimulationTest : SimulatedHistories(
    { device, _ -> fileLibrary(device) },
    // A deletion loses to every version that differs from the one that was deleted. That rule is
    // shared with Swift and Linux. In these histories the other version is no edit of anybody's.
    // They have to end like this; one that does not any more must leave the list.
    comesBack = mapOf(
        "two devices, brought back" to mapOf(
            // Another app attached a losing version again. The device that took it off gave the
            // record a new clock, as Swift does.
            61505L to "0001: deletion of b4 on aaaaaaa1",
            // Another app attached a losing version that had no copy on the backend yet
            // (`aLosingVersionNobodyHasSavedYetTakesBackTheDeletion`).
            184310L to "0001: deletion of a7 on aaaaaaa1",
        ),
        "different vaults" to mapOf(
            // Two devices made the same conflict copy. One pinned and deleted its own; the other had
            // not sent its one yet, and that is not the version that was deleted.
            212735L to "8271: deletion of a7 on bbbbbbb2",
        ),
        "different vaults, resets" to mapOf(
            // Merged without an ancestor after a library was recovered. The later of the two
            // `updatedAt` was this device's, so the result was a version of its own.
            47778L to "0003: deletion of a6 on aaaaaaa1",
        ),
    ),
)

/** The histories, over whatever library a device is given. */
abstract class SimulatedHistories internal constructor(
    private val makeLibrary: SimulatedWorld.(SimulatedWorld.Device, StorageLocations) -> UserLibrary,
    /** By kind and seed: the deletions that are known to be undone, as the failure names them. */
    private val comesBack: Map<String, Map<Long, String>> = emptyMap(),
) {

    private val count = System.getProperty("engine.simulations")?.toLong() ?: 60
    private val first = System.getProperty("engine.first")?.toLong() ?: 1
    private val threads = System.getProperty("engine.threads")?.toInt() ?: 1
    private val replayed = System.getProperty("engine.seed")?.toLong()

    private fun simulate(
        name: String,
        devices: Int,
        options: SimulatedWorld.Options,
        steps: IntRange = 10..34,
        converges: Boolean = true,
        /** One history of this kind takes as long as so many of the others. */
        cost: Int = 1,
        /** Seeds that found a defect once and are out of reach of the short default. */
        known: List<Long> = emptyList(),
    ) {
        val count = maxOf(count / cost, minOf(count, 5))
        if (replayed != null) return println(play(name, replayed, devices, options, steps, converges).joinToString("\n"))
        val undone = comesBack[name].orEmpty()
        val play = { seed: Long ->
            when (val deletion = undone[seed]) {
                null -> play(name, seed, devices, options, steps, converges)
                else -> assertComesBack(deletion) { play(name, seed, devices, options, steps, converges) }
            }
        }
        for (seed in known + undone.keys) if (seed !in first..count) play(seed)
        val next = AtomicLong(first)
        val failure = AtomicReference<Throwable>()
        val workers = List(threads) {
            thread(name = "$name $it") {
                while (failure.get() == null) {
                    val seed = next.getAndIncrement()
                    if (seed > count) break
                    try {
                        play(seed)
                    } catch (thrown: Throwable) {
                        failure.compareAndSet(null, thrown)
                    }
                }
            }
        }
        workers.forEach(Thread::join)
        failure.get()?.let { throw it }
    }

    private fun assertComesBack(deletion: String, play: () -> Unit) {
        val failure = runCatching(play).exceptionOrNull() ?: throw AssertionError("it stays now, take it off the list: $deletion")
        if (failure.cause?.message != "came back in $deletion") throw failure
    }

    /** One history, and its log. */
    private fun play(
        name: String,
        seed: Long,
        devices: Int,
        options: SimulatedWorld.Options,
        steps: IntRange,
        converges: Boolean,
    ): List<String> {
        val random = MergeRandom(seed * 0x5DEECE66DL + name.hashCode())
        var world: SimulatedWorld? = null
        try {
            runBlocking {
                withTimeout(60_000) {
                    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                    val played = SimulatedWorld(random, NAMES.take(devices), options, dispatcher, makeLibrary).also { world = it }
                    played.play(steps.first + random.int(steps.last - steps.first))
                    if (converges) played.settle() else played.runFor(rounds = 8)
                    played.verify(expectConvergence = converges)
                }
            }
        } catch (failure: Throwable) {
            throw AssertionError("$name, seed $seed: $failure\n${world?.log?.joinToString("\n")}", failure)
        }
        return world!!.log
    }

    @Test fun oneDevice() = simulate("one device", 1, SimulatedWorld.Options())

    @Test fun oneDeviceWithAVault() = simulate("one device with a vault", 1, SimulatedWorld.Options(secure = true))

    /** One user on several devices, everything synced before the next edit: exactly the last state, whatever happened to the rounds. */
    @Test fun takingTurns() = simulate("taking turns", 2, SimulatedWorld.Options(sequential = true), steps = 4..12)

    @Test fun takingTurnsWithAVault() = simulate("taking turns, vault", 2, SimulatedWorld.Options(secure = true, sequential = true), steps = 4..12)

    @Test fun twoDevicesWithoutFaults() = simulate("two devices, no faults", 2, SimulatedWorld.Options(faults = false))

    @Test fun twoDevices() = simulate("two devices", 2, SimulatedWorld.Options(), known = listOf(65541))

    @Test fun twoDevicesWithAVault() = simulate("two devices, vault", 2, SimulatedWorld.Options(secure = true), known = listOf(23785, 57896))

    @Test fun threeDevices() = simulate("three devices", 3, SimulatedWorld.Options(), steps = 20..60, known = listOf(11714))

    @Test fun threeDevicesWithAVault() =
        simulate("three devices, vault", 3, SimulatedWorld.Options(secure = true), steps = 20..60, known = listOf(214542, 408689))

    /** New accounts, replaced remote libraries, damaged checkpoints, new keys and lost library files. */
    @Test fun oneDeviceThroughResets() = simulate("one device, resets", 1, SimulatedWorld.Options(resets = true), steps = 15..40)

    @Test fun twoDevicesThroughResets() =
        simulate("two devices, resets", 2, SimulatedWorld.Options(secure = true, resets = true), steps = 15..40, known = listOf(339202, 406053, 719214))

    /** Library files that are lost at any moment, and older ones, parts or nothing in their place. */
    @Test fun twoDevicesWithOlderLibraries() =
        simulate("two devices, older libraries", 2, SimulatedWorld.Options(restores = true), steps = 15..45, known = listOf(548, 1260, 21985, 44382))

    @Test fun twoDevicesWithOlderLibrariesAndAVault() =
        simulate("two devices, older libraries, vault", 2, SimulatedWorld.Options(secure = true, restores = true), steps = 15..45, known = listOf(800, 4530, 26757))

    /** Beside an app that attaches losing versions again whose copies exist already. */
    @Test fun twoDevicesBesideAnAppThatBringsConflictsBack() =
        simulate("two devices, brought back", 2, SimulatedWorld.Options(secure = true, reattaches = true), steps = 15..45, known = listOf(6002, 44139, 81868))

    @Test fun besideADeviceWithoutAVault() =
        simulate("without a vault", 2, SimulatedWorld.Options(secure = true, vaults = listOf(TestVault.SHARED, null)), steps = 15..40, known = listOf(40909))

    @Test fun besideADeviceWithAnotherVault() =
        simulate("another vault", 2, SimulatedWorld.Options(secure = true, vaults = listOf(TestVault.SHARED, TestVault.RIVAL)), steps = 15..40, known = listOf(47548, 313612))

    @Test fun threeDevicesWithDifferentVaults() = simulate(
        "different vaults", 3, SimulatedWorld.Options(secure = true, vaults = listOf(null, TestVault.SHARED, TestVault.RIVAL)), steps = 20..60,
        known = listOf(45502),
    )

    @Test fun differentVaultsThroughResets() = simulate(
        "different vaults, resets", 2, SimulatedWorld.Options(secure = true, resets = true, vaults = listOf(null, TestVault.SHARED)),
        steps = 15..45, known = listOf(307600, 317844, 340974),
    )

    /** Records around the size limit: too large, just small enough while their conflict copies are not, and half as large. */
    @Test fun largeRecords() = simulate("large", 2, SimulatedWorld.Options(large = true, maximumRecords = 3), steps = 10..30, cost = 20, known = listOf(647))

    @Test fun largeRecordsWithAVault() =
        simulate("large, vault", 2, SimulatedWorld.Options(secure = true, large = true, maximumRecords = 3), steps = 10..30, cost = 20)

    @Test fun largeRecordsOnThreeDevices() =
        simulate("large, three devices", 3, SimulatedWorld.Options(large = true, maximumRecords = 3), steps = 15..40, cost = 20, known = listOf(34))

    @Test fun largeRecordsThroughResets() = simulate(
        "large, resets", 2, SimulatedWorld.Options(secure = true, resets = true, large = true, maximumRecords = 3), steps = 15..40, cost = 20,
        known = listOf(2316),
    )

    /**
     * Two devices that change the tags of one record at the same time may never agree on them,
     * in Swift as well (`docs/PLAN.md`). Every round must still end, and nothing be lost.
     */
    @Test fun tagEditsLoseNothing() = simulate("tags", 2, SimulatedWorld.Options(tags = true), converges = false)

    private companion object {
        val NAMES = listOf("aaaaaaa1", "bbbbbbb2", "ccccccc3")
    }
}
