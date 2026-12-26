package com.khm.snippets.core.sync.app

import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.saved
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.UUID
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Two phones on real threads. On each a user types, adds, deletes and moves snippets in and out
 * of the vault, while somebody else switches sync off and on and between two providers, asks for
 * rounds and leaves the app. Nobody edits what the other phone made.
 */
class CoordinatorStressTest {

    /** What the user of one phone has done. Only that user touches it. */
    private class User(private val app: Phone.App, private val random: Random, private val prefix: String) {
        val texts = HashMap<UUID, Pair<String, Boolean>>()
        val deleted = HashSet<UUID>()
        private var count = 0

        private fun nextText() = "$prefix ${count++}"

        suspend fun act() {
            val id = texts.keys.randomOrNull(random)
            val what = random.nextInt(100)
            when {
                id == null || what < 12 && texts.size < 25 -> nextText().let { texts[app.add(it)] = it to false }
                // Few enough that nobody has to confirm them.
                what < 14 && deleted.size < 3 && !texts.getValue(id).second -> {
                    app.store.delete(id).value()
                    texts.remove(id)
                    deleted.add(id)
                }
                what < 30 -> texts.getValue(id).let { (text, isSecure) ->
                    app.move(id, !isSecure)
                    texts[id] = text to !isSecure
                }
                else -> texts.getValue(id).let { (_, isSecure) ->
                    val text = nextText()
                    if (isSecure) app.vault.setContent(text, id) else app.store.update(id, SnippetChanges(content = text)).value()
                    texts[id] = text to isSecure
                }
            }
        }
    }

    private suspend fun control(app: Phone.App, random: Random, providers: List<SyncProviderId>) {
        when (random.nextInt(8)) {
            0 -> app.sync.setEnabled(false)
            1, 2 -> app.sync.setEnabled(true)
            3 -> app.sync.switchTo(providers.random(random))
            4 -> app.sync.connectionsChanged()
            5 -> {
                app.sync.setForeground(false)
                app.sync.pushWaitingChange()
                app.sync.setForeground(true)
            }
            else -> app.sync.syncByHand()
        }
    }

    /**
     * One phone changes the provider and the other stays, so every version has the one before it
     * for an ancestor. Nothing may conflict: everybody ends with exactly the last text of
     * everything that was not deleted, and with nothing else.
     */
    @Test fun nothingIsLostOrMadeUpWhateverMeets() = run(SEEDS, bothSwitch = false)

    /**
     * Both change it, so two versions of a snippet can meet that no library has seen follow each
     * other. The older one may then stay as a copy, but no last text is lost.
     */
    @Test fun nothingIsLostWhenBothPhonesChangeTheProvider() = run(SEEDS, bothSwitch = true)

    private fun run(seeds: IntRange, bothSwitch: Boolean) {
        for (seed in seeds) runBlocking(Dispatchers.Default) { withTimeout(LIMIT_MILLIS) { run(seed, bothSwitch) } }
    }

    private suspend fun run(seed: Int, bothSwitch: Boolean) {
        val began = System.nanoTime()
        val now = { Phone.START + (System.nanoTime() - began) / 1e9 }
        val scope = CoroutineScope(SupervisorJob())
        val confined = Dispatchers.Default.limitedParallelism(1)
        val clouds = mapOf(SyncProviderId.GIT to Cloud(1), SyncProviderId.ICLOUD to Cloud(2))
        val random = Random(seed)
        val phones = listOf("aaaaaaa1", "bbbbbbb2").map { name ->
            Phone(name, scope, confined, now, TestVault.SHARED, rest = Dispatchers.IO) { connections ->
                clouds.map { (id, cloud) ->
                    TestBackend(id, cloud, connections, SyncRoundPacing(0.02, 0.1, 0.0)).also { it.beforeCall = { delay(random.nextLong(4)) } }
                }
            }
        }
        try {
            val apps = phones.map { it.launch() }
            val users = apps.mapIndexed { index, app -> User(app, Random(seed * 10 + index), "phone $index text") }
            coroutineScope {
                fun repeatedly(random: Random, pause: Long, action: suspend () -> Unit) = launch {
                    while (now() < Phone.START + RUN_SECONDS) {
                        action()
                        delay(random.nextLong(pause))
                    }
                }
                for ((index, app) in apps.withIndex()) {
                    val providers = if (index == 0 || bothSwitch) clouds.keys.toList() else listOf(SyncProviderId.GIT)
                    repeatedly(Random(seed * 20 + index), 6) { users[index].act() }
                    Random(seed * 30 + index).let { chance -> repeatedly(chance, 40) { control(app, chance, providers) } }
                }
            }
            val expected = users.map { it.texts }.reduce { all, more -> HashMap(all + more) }
            val deleted = users.flatMapTo(HashSet()) { it.deleted }
            assertTrue(expected.size > 10 && expected.values.any { it.second }, "seed $seed: hardly anything happened")

            for ((id, cloud) in clouds) {
                // Each phone brings its own changes and then takes the other's.
                repeat(3) { apps.forEach { settle(it, id, "seed $seed") } }
                if (bothSwitch) {
                    val last = expected.values.mapTo(HashSet()) { it.first }
                    for (app in apps) assertEquals(emptySet(), last - app.texts.values.mapTo(HashSet()) { it.first }, "seed $seed on $id")
                    assertEquals(apps[0].texts, apps[1].texts, "seed $seed on $id")
                    continue
                }
                apps.forEachIndexed { index, app -> assertSame(expected, app.texts, "seed $seed phone $index on $id") }
                val held = cloud.held()
                assertEquals(expected.keys, held.filterValues { !it.deleted }.keys, "seed $seed $id")
                assertTrue(deleted.containsAll(held.filterValues { it.deleted }.keys), "seed $seed: a deletion nobody asked for on $id")
                assertEquals(expected.mapValues { it.value.second }, held.filterValues { !it.deleted }.mapValues { it.value.secure })
            }
            for (phone in phones) assertTrue(phone.connections.live <= 1 && phone.connections.mostLive <= 2, "seed $seed")
        } finally {
            phones.forEach(Phone::close)
            scope.cancel()
        }
    }

    private suspend fun settle(app: Phone.App, id: SyncProviderId, where: String) {
        app.store.saved()
        repeat(20) {
            val result = app.sync.switchTo(id)
            assertFalse(app.engineState is SyncEngineState.Halted, "$where: ${app.state}")
            if (result == SyncActionResult.Done && app.sync.pushWaitingChange()) return
            delay(50)
        }
        throw AssertionError("$where never came to rest: ${app.state}")
    }

    private fun assertSame(expected: Map<UUID, Pair<String, Boolean>>, actual: Map<UUID, Pair<String, Boolean>>, where: String) {
        val wrong = (expected.keys + actual.keys).filter { expected[it] != actual[it] }.map { "${expected[it]} -> ${actual[it]}" }
        assertEquals(emptyList(), wrong, where)
    }

    private companion object {
        val SEEDS = 1..2
        const val RUN_SECONDS = 2.5

        /** For one seed. Far more than it takes, also on a busy machine. */
        const val LIMIT_MILLIS = 60_000L
    }
}
