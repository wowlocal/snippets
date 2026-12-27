package com.khm.snippets.core.store

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.StateSandbox
import com.khm.snippets.core.state.entriesOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs

// Shared by the store tests. Every root is a fresh temporary folder; all data is fictional.

/**
 * A disk that can be slow, fail, or belong to a process that was killed. Without the
 * fences of the real writer: these tests kill the process, not the power.
 *
 * Mutations are counted from 1. [killBefore] and [killAfter] end the process at that
 * mutation: from then on nothing it does reaches the disk.
 */
internal class ProcessIo : DurableFileIo {
    @Volatile var killBefore = Int.MAX_VALUE
    @Volatile var killAfter = Int.MAX_VALUE
    @Volatile var beforeRead: (File) -> Unit = {}
    @Volatile var beforeWrite: (File) -> Unit = {}
    @Volatile var afterWrite: (File) -> Unit = {}
    @Volatile var isDead = false
    private val mutations = AtomicInteger()
    val count: Int get() = mutations.get()

    /** How often `snippets.json` was written. */
    val libraryWrites = AtomicInteger()

    override fun read(file: File): FileRead {
        beforeRead(file)
        return if (isDead) FileRead.Unreadable(IOException("the process is dead")) else FileRead.read(file)
    }

    override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) {
        beforeWrite(destination)
        mutate {
            val temporary = Files.createTempFile(temporaryDirectory.toPath(), destination.name, "")
            Files.write(temporary, data)
            Files.move(temporary, destination.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            if (destination.name == "snippets.json") libraryWrites.incrementAndGet()
        }
        afterWrite(destination)
    }

    /** Changes nothing, so it is no mutation; [afterWrite] stands for the last force of a write here too. */
    override fun synchronize(file: File) {
        if (isDead) throw IOException("the process is dead")
        afterWrite(file)
    }

    override fun removeDurably(file: File) = mutate { Files.deleteIfExists(file.toPath()) }

    override fun moveAside(source: File, destination: File) = mutate { Files.move(source.toPath(), destination.toPath()) }

    override fun exists(file: File): Boolean = Files.exists(file.toPath())

    private fun mutate(action: () -> Unit) {
        val index = mutations.incrementAndGet()
        if (index >= killBefore) isDead = true
        if (isDead) throw IOException("the process is dead")
        action()
        if (index >= killAfter) {
            isDead = true
            throw IOException("the process is dead")
        }
    }
}

/** One storage root and the processes that use it, one after the other. */
internal class StoreFixture(label: String, val timing: StoreTiming = QUICK) {
    val sandbox = StateSandbox(label)
    private val scopes = ArrayList<CoroutineScope>()

    fun process(io: DurableFileIo = ProcessIo(), timing: StoreTiming = this.timing, now: () -> Double = TestClock()::next): LibraryStore {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes.add(scope)
        return LibraryStore(sandbox.locations, scope, io = io, timing = timing, now = now)
    }

    suspend fun opened(io: DurableFileIo = ProcessIo(), timing: StoreTiming = this.timing): LibraryStore =
        process(io, timing).also { it.load() }

    fun seed(vararg snippets: Snippet) = seed(snippets.toList())

    fun seed(snippets: List<Snippet>) {
        Files.write(sandbox.library.toPath(), SnippetLibraryCodec.encode(snippets))
    }

    fun damage() {
        Files.write(sandbox.library.toPath(), "{not-a-library".toByteArray())
    }

    fun disk(): List<Snippet> =
        if (sandbox.library.exists()) SnippetLibraryCodec.decode(Files.readAllBytes(sandbox.library.toPath())) else emptyList()

    fun backups(prefix: String): List<File> =
        entriesOf(sandbox.locations.backupsFolder).filter { it.startsWith(prefix) }.map { File(sandbox.locations.backupsFolder, it) }

    fun destroy() {
        scopes.forEach { it.cancel() }
        sandbox.destroy()
    }

    companion object {
        val QUICK = StoreTiming(
            saveDelayMillis = 1, maximumSaveDelayMillis = 5, retryDelayMillis = 1, maximumRetryDelayMillis = 2,
            lockTimeoutMillis = 250, flushLockTimeoutMillis = 1_000, flushPauseMillis = 0,
        )

        /** Nothing is saved but by a flush, or by an action that is not typing. */
        val PATIENT = StoreTiming(
            saveDelayMillis = 60_000, maximumSaveDelayMillis = 60_000, retryDelayMillis = 60_000,
            maximumRetryDelayMillis = 60_000, lockTimeoutMillis = 250, flushLockTimeoutMillis = 250, flushPauseMillis = 0,
        )
    }
}

/** Seconds since 2001, a different one at every call. */
internal class TestClock(start: Double = 810_000_000.0) {
    private var time = start

    @Synchronized
    fun next(): Double {
        time += 1.0
        return time
    }
}

internal fun storeTest(
    label: String,
    timing: StoreTiming = StoreFixture.QUICK,
    block: suspend CoroutineScope.(StoreFixture) -> Unit,
) {
    val fixture = StoreFixture(label, timing)
    try {
        runBlocking { withTimeout(60_000) { block(fixture) } }
    } finally {
        fixture.destroy()
    }
}

/** Every call the store makes, and what the store showed at that moment. */
internal class RecordingDelegate(private val store: LibraryStore? = null) : StoreSyncDelegate {
    val events: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    val deleted: MutableSet<UUID> = java.util.Collections.synchronizedSet(HashSet())
    val restored: MutableSet<UUID> = java.util.Collections.synchronizedSet(HashSet())
    val seen: MutableList<LibraryState> = java.util.Collections.synchronizedList(ArrayList())

    override fun libraryDidChange(origin: ChangeOrigin) {
        events.add("changed:$origin")
        store?.let { seen.add(it.state.value) }
    }

    override fun userDidDeleteSnippets(ids: Set<UUID>) {
        events.add("deleted:${ids.size}")
        deleted.addAll(ids)
    }

    override fun userDidRestoreSnippets(ids: Set<UUID>) {
        events.add("restored:${ids.size}")
        restored.addAll(ids)
    }
}

internal fun <T> StoreResult<T>.value(): T = assertIs<StoreResult.Success<T>>(this, "$this").value

internal fun StoreResult<*>.reason(): StoreFailure = assertIs<StoreResult.Failure>(this, "$this").reason

internal fun LibraryStore.snippet(id: UUID): Snippet? = state.value.ordinary.firstOrNull { it.id == id }

internal val LibraryStore.ordinary: List<Snippet> get() = state.value.ordinary

internal suspend fun LibraryStore.saved() = assertEquals(StoreResult.Success(Unit), flush())

internal suspend fun eventually(what: String, condition: () -> Boolean) {
    val deadline = System.nanoTime() + 10_000_000_000
    while (!condition()) {
        if (System.nanoTime() > deadline) error("never happened: $what")
        delay(1)
    }
}

internal fun plain(
    index: Int,
    name: String = "Snippet $index",
    keyword: String = "",
    content: String = "body $index",
    updatedAt: Double = 700_000_000.0 + index,
): Snippet = Snippet(
    id = UUID.fromString("00000000-0000-4000-8000-%012x".format(index)),
    name = name, keyword = keyword, content = content, createdAt = 700_000_000.0 + index, updatedAt = updatedAt,
)
