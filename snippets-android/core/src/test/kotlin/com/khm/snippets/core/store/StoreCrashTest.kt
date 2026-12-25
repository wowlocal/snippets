package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.entriesOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The process is killed before and after every write, and writes are slow or fail at
 * random. What a flush acknowledged is always there afterwards, and what the next process
 * finds is always a library that existed.
 */
class StoreCrashTest {

    /** Runs [script] once to the end, then once for a kill on each side of each write. */
    private fun everyKill(label: String, prepare: (StoreFixture) -> Unit, script: suspend (StoreFixture, ProcessIo) -> Unit, check: suspend (StoreFixture) -> Unit) {
        fun run(io: ProcessIo): Int {
            val f = StoreFixture(label, StoreFixture.PATIENT)
            try {
                prepare(f)
                runBlocking {
                    script(f, io)
                    // Whatever the dead process still does must not reach the disk.
                    io.isDead = true
                    check(f)
                }
                return io.count
            } finally {
                f.destroy()
            }
        }
        val writes = run(ProcessIo())
        assertTrue(writes > 0)
        for (index in 1..writes) {
            run(ProcessIo().also { it.killBefore = index })
            run(ProcessIo().also { it.killAfter = index })
        }
    }

    @Test fun aKillAtAnyWriteLosesNothingThatWasAcknowledged() {
        /** Everything the library has been since the last acknowledged flush, that one first. */
        val possible = ArrayList<List<Snippet>>()
        everyKill(
            "kill",
            prepare = { f ->
                f.seed(plain(1), plain(2), plain(3))
                possible.clear()
                possible.add(listOf(plain(1), plain(2), plain(3)))
            },
            script = { f, io ->
                val store = f.process(io)
                store.load()
                suspend fun step(action: suspend () -> StoreResult<*>) {
                    if (store.state.value.phase != LibraryPhase.READY) return
                    action()
                    possible.add(store.ordinary)
                    if (store.flush() is StoreResult.Success) {
                        possible.clear()
                        possible.add(store.ordinary)
                    }
                }
                step { store.update(plain(1).id, SnippetChanges(content = "edited")) }
                step { store.delete(plain(2).id) }
                step { store.importSnippets(listOf(plain(7), plain(8))) }
                step { store.undo() }
                step { store.create(name = "new") }
                step { store.setPinned(plain(3).id, true) }
            },
            check = { f ->
                val next = f.opened()
                assertEquals(LibraryPhase.READY, next.state.value.phase)
                assertTrue(next.ordinary in possible, "a library that never was")
                // Whatever could not be saved is offered, and taking it back gives the newest library.
                next.unsavedCopies().lastOrNull()?.let { copy ->
                    next.restoreUnsaved(copy).value()
                    assertTrue(next.ordinary in possible)
                }
                next.saved()
                assertEquals(next.ordinary, f.disk())
            },
        )
    }

    @Test fun aKillDuringTheLoadNeverTurnsADamagedLibraryIntoAnEmptyOne() = everyKill(
        "kill-load",
        prepare = { it.damage() },
        script = { f, io -> f.process(io).load() },
        check = { f ->
            assertEquals(LibraryPhase.QUARANTINED, f.opened().state.value.phase)
            val kept = entriesOf(f.sandbox.locations.root).filter { it.startsWith("snippets.json") }
            assertTrue(kept.any { File(f.sandbox.locations.root, it).readText() == "{not-a-library" }, "$kept")
        },
    )

    @Test fun aKillDuringARecoveryKeepsTheQuarantineAndTheBytes() = everyKill(
        "kill-recovery",
        prepare = { it.damage() },
        script = { f, io ->
            val store = f.process(io)
            store.load()
            store.replaceQuarantinedLibrary(listOf(plain(1)))
        },
        check = { f ->
            val next = f.opened()
            assertEquals(LibraryPhase.QUARANTINED, next.state.value.phase)
            assertTrue(next.ordinary == listOf(plain(1)) || next.ordinary.isEmpty())
            val kept = entriesOf(f.sandbox.locations.root).filter { it.startsWith("snippets.json") }
            assertTrue(kept.any { File(f.sandbox.locations.root, it).readText() == "{not-a-library" }, "$kept")
        },
    )

    @Test fun aKillWhileARecoveryFileIsTakenBackLeavesItInOnePlaceAtLeast() = everyKill(
        "kill-unsaved",
        prepare = { f ->
            f.seed(plain(1), plain(2))
            runBlocking {
                val io = ProcessIo()
                io.beforeWrite = { if (it.name == "snippets.json") throw IOException("full") }
                val store = f.opened(io)
                store.update(plain(1).id, SnippetChanges(content = "unsaved"))
                store.delete(plain(2).id)
                store.flush().reason()
                io.isDead = true
            }
        },
        script = { f, io ->
            val store = f.process(io)
            store.load()
            store.unsavedCopies().firstOrNull()?.let { store.restoreUnsaved(it) }
        },
        check = { f ->
            val next = f.opened()
            next.unsavedCopies().firstOrNull()?.let { next.restoreUnsaved(it).value() }
            assertEquals(listOf("unsaved"), next.ordinary.map { it.content })
            assertEquals(next.ordinary, f.disk())
            assertTrue(next.unsavedCopies().isEmpty())
        },
    )

    /**
     * Twelve coroutines count upwards, each in its own snippet, over a disk that is slow,
     * refuses some writes, and dies at a random one. A worker remembers the count it had
     * when a flush succeeded; the next process must know at least that one.
     */
    @Test fun noAcknowledgedFlushIsEverLost() {
        runBlocking(Dispatchers.IO.limitedParallelism(6)) {
            for (seed in 0L until 48L) launch {
                val f = StoreFixture("storm")
                try {
                    storm(f, seed)
                } finally {
                    f.destroy()
                }
            }
        }
    }

    private suspend fun storm(f: StoreFixture, seed: Long) {
        val workers = 12
        val random = Random(seed)
        f.seed((0 until workers).map { plain(it, content = "0") })
        val io = ProcessIo()
        val disk = Random(seed + 1_000)
        io.beforeWrite = { file ->
            val (pause, fails) = synchronized(disk) { disk.nextInt(4) to (disk.nextInt(5) == 0) }
            if (pause == 0) Thread.sleep(1)
            if (fails && file.name == "snippets.json") throw IOException("full")
        }
        if (seed % 4 != 0L) {
            if (random.nextBoolean()) io.killAfter = 3 + random.nextInt(40) else io.killBefore = 3 + random.nextInt(40)
        }
        val store = f.opened(io)
        val saved = AtomicIntegerArray(workers)
        val made = AtomicIntegerArray(workers)
        val created = java.util.Collections.synchronizedSet(HashSet<java.util.UUID>())
        val deleted = java.util.Collections.synchronizedSet(HashSet<java.util.UUID>())
        coroutineScope {
            (0 until workers).map { worker ->
                launch {
                    val choice = Random(seed * 100 + worker)
                    for (count in 1..20) {
                        store.update(plain(worker).id, SnippetChanges(content = "$count")).value()
                        made.set(worker, count)
                        when (choice.nextInt(6)) {
                            0, 1 -> if (store.flush() is StoreResult.Success) saved.set(worker, count)
                            2 -> {
                                val id = store.create(name = "extra").value()
                                if (store.flush() is StoreResult.Success) created.add(id)
                            }
                            3 -> {
                                val id = store.create(name = "short-lived").value()
                                store.delete(id).value()
                                if (store.flush() is StoreResult.Success) deleted.add(id)
                            }
                            4 -> store.readForSync { library -> check(library.snippets.size >= workers) }
                            else -> delay(1)
                        }
                    }
                }
            }.joinAll()
        }
        val finished = store.flush() is StoreResult.Success
        val last = store.ordinary
        if (finished) assertEquals(last, f.disk(), "seed $seed")
        io.isDead = true

        val next = f.opened()
        assertEquals(LibraryPhase.READY, next.state.value.phase, "seed $seed")
        val library = next.ordinary.associateBy { it.id }
        for (worker in 0 until workers) {
            val count = assertNotNull(library[plain(worker).id]).content.toInt()
            assertTrue(count >= saved.get(worker), "seed $seed: $count after ${saved.get(worker)} was acknowledged")
            assertTrue(count <= made.get(worker))
        }
        assertTrue(library.keys.containsAll(created), "seed $seed")
        assertTrue(library.keys.none { it in deleted }, "seed $seed")
        if (finished) assertEquals(last, next.ordinary)
        next.saved()
        assertEquals(next.ordinary, f.disk())
    }

    /** A cancelled caller changes nothing about what was accepted, and the store goes on. */
    @Test fun cancelledCallersNeitherLoseNorBlockAnything() = storeTest("cancelled") { f ->
        f.seed(plain(1, content = "0"))
        val store = f.opened()
        val stop = AtomicBoolean()
        val reader = launch(Dispatchers.Default) {
            while (!stop.get()) store.readForSync { library -> check(library.snippets == f.disk()) }.value()
        }
        repeat(200) { count ->
            val job = launch(Dispatchers.Default) {
                store.update(plain(1).id, SnippetChanges(content = "$count"))
                store.flush()
            }
            if (count % 2 == 0) delay(1)
            job.cancel()
            job.join()
        }
        stop.set(true)
        reader.join()
        store.saved()
        assertEquals(store.ordinary, f.disk())
        assertTrue(Files.exists(f.sandbox.library.toPath()))
    }
}
