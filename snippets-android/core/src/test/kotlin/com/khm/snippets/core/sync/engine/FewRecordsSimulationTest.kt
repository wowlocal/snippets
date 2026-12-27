package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.projection.TestVault
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Random histories in which everybody changes the same one or two snippets, so that conflict copies are
 * in conflicts themselves, several deep, while the online library, the account, the key or the checkpoint
 * changes and vaults are locked. [EngineSimulationTest] spreads its edits over five.
 *
 * `-Pengine.simulations`, `-Pengine.first`, `-Pengine.threads` and `-Pengine.seed` are those of
 * [EngineSimulationTest]. All failures of a kind are collected.
 */
class FewRecordsSimulationTest {
    private val count = System.getProperty("engine.simulations")?.toLong() ?: 20
    private val first = System.getProperty("engine.first")?.toLong() ?: 1
    private val threads = System.getProperty("engine.threads")?.toInt() ?: 1
    private val replayed = System.getProperty("engine.seed")?.toLong()

    private fun play(name: String, seed: Long, devices: Int, options: SimulatedWorld.Options, steps: IntRange): Pair<Throwable?, List<String>> {
        val random = MergeRandom(seed * 0x5DEECE66DL + name.hashCode())
        var world: SimulatedWorld? = null
        val failure = runCatching {
            runBlocking {
                withTimeout(60_000) {
                    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
                    val played = SimulatedWorld(random, listOf("aaaaaaa1", "bbbbbbb2", "ccccccc3").take(devices), options, dispatcher).also { world = it }
                    played.play(steps.first + random.int(steps.last - steps.first))
                    played.settle()
                    played.verify(expectConvergence = true)
                }
            }
        }.exceptionOrNull()
        return failure to world?.log.orEmpty()
    }

    private fun simulate(name: String, devices: Int, options: SimulatedWorld.Options, steps: IntRange = 25..70) {
        if (replayed != null) {
            val (failure, log) = play(name, replayed, devices, options, steps)
            println(log.joinToString("\n") + "\n$name: $failure")
            return
        }
        val failures = TreeMap<Long, String>()
        val next = AtomicLong(first)
        List(threads) {
            thread {
                while (true) {
                    val seed = next.getAndIncrement()
                    if (seed > count) break
                    play(name, seed, devices, options, steps).first?.let { synchronized(failures) { failures[seed] = "$it".lines().first().take(200) } }
                }
            }
        }.forEach(Thread::join)
        assertEquals("", failures.entries.joinToString("\n") { "$name, seed ${it.key}: ${it.value}" })
    }

    private fun few(records: Int, resets: Boolean = true, restores: Boolean = false, vaults: List<TestVault?>? = null) =
        SimulatedWorld.Options(secure = true, resets = resets, restores = restores, maximumRecords = records, vaults = vaults)

    @Test fun oneSnippetOnTwoDevices() = simulate("few: one, two devices", 2, few(1))

    @Test fun oneSnippetOnThreeDevices() = simulate("few: one, three devices", 3, few(1))

    @Test fun twoSnippetsOnThreeDevices() = simulate("few: two, three devices", 3, few(2))

    @Test fun oneSnippetOnThreeDevicesWithoutResets() = simulate("few: one, three devices, no resets", 3, few(1, resets = false))

    @Test fun oneSnippetAndOlderLibraries() = simulate("few: older libraries", 2, few(1, resets = false, restores = true))

    @Test fun besideAnotherVault() = simulate("few: another vault", 2, few(2, vaults = listOf(TestVault.SHARED, TestVault.RIVAL)))

    @Test fun twoDevicesBesideAnotherVault() =
        simulate("few: two and another vault", 3, few(2, vaults = listOf(TestVault.SHARED, TestVault.SHARED, TestVault.RIVAL)))

    @Test fun twoDevicesBesideOneWithoutAVault() =
        simulate("few: two and no vault", 3, few(2, vaults = listOf(TestVault.SHARED, TestVault.SHARED, null)))
}
