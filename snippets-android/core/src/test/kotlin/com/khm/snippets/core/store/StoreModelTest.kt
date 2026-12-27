package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import org.junit.Test
import java.io.IOException
import java.util.Random
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Random sequences of changes against a model that is a list and two stacks of lists,
 * with writes that fail at random and restarts in between.
 */
class StoreModelTest {

    /** What the store should hold, in the simplest form that says it. New ids and dates are the store's. */
    private class Model(var library: List<Snippet>) {
        val undo = ArrayList<List<Snippet>>()
        val redo = ArrayList<List<Snippet>>()
        val tokens = ArrayList<Triple<DeletionToken, Snippet, Int>>()

        fun act(next: List<Snippet>) {
            undo.add(library)
            if (undo.size > 50) undo.removeAt(0)
            redo.clear()
            library = next
        }

        fun restart(disk: List<Snippet>) {
            library = disk
            undo.clear()
            redo.clear()
            tokens.clear()
        }
    }

    /** Without the dates, which the model does not predict. */
    private fun picture(library: List<Snippet>) = library.map {
        listOf(it.id, it.name, it.keyword, it.content, it.tags, it.isEnabled, it.isPinned)
    }

    @Test fun randomChangesAgreeWithTheModel() {
        for (seed in 0L until 60L) storeTest("model") { f -> run(f, Random(seed), "seed $seed") }
    }

    private suspend fun run(f: StoreFixture, random: Random, seed: String) {
        val flaky = Random(random.nextLong())
        fun io() = ProcessIo().also { io ->
            io.beforeWrite = { if (it.name == "snippets.json" && synchronized(flaky) { flaky.nextInt(6) == 0 }) throw IOException("full") }
        }
        f.seed(plain(1), plain(2, keyword = "two"), plain(3).copy(tags = listOf("a")))
        var store = f.opened(io())
        val model = Model(f.disk())
        val words = listOf("", " x ", "sig", "Two", "\\back slash", "ünï", "a")

        repeat(150) { step ->
            val where = "$seed step $step"
            val word = words[random.nextInt(words.size)]
            val index = if (model.library.isEmpty()) -1 else random.nextInt(model.library.size)
            val target = model.library.getOrNull(index)
            val id = target?.id ?: UUID.randomUUID()

            fun edited(changed: Snippet) = if (changed == target) model.library else model.library.map { if (it.id == id) changed else it }
            fun acted(changed: Snippet) = edited(changed).let { if (it !== model.library) model.act(it) }

            when (random.nextInt(14)) {
                0 -> {
                    val created = store.create(name = "n$step", content = word, tags = listOf(word)).value()
                    val snippet = Snippet(created, "n$step", "", word, SnippetTagging.normalizedTags(listOf(word)))
                    model.act(listOf(snippet) + model.library)
                }
                1 -> if (target != null) {
                    store.update(id, SnippetChanges(name = word)).value()
                    acted(target.copy(name = word))
                }
                2 -> if (target != null) {
                    store.update(id, SnippetChanges(keyword = word, content = "c$word")).value()
                    acted(target.copy(keyword = Snippet.sanitizedKeyword(word), content = "c$word"))
                }
                3 -> if (target != null) {
                    val value = random.nextBoolean()
                    store.setPinned(id, value).value()
                    acted(target.copy(isPinned = value))
                }
                4 -> if (target != null) {
                    val value = random.nextBoolean()
                    store.setEnabled(id, value).value()
                    acted(target.copy(isEnabled = value))
                }
                5 -> if (target != null) {
                    store.toggleTag(id, word).value()
                    val key = SnippetTagging.filterKey(word)
                    val without = target.tags.filter { SnippetTagging.filterKey(it) != key }
                    acted(target.copy(tags = if (without.size < target.tags.size) without else SnippetTagging.normalizedTags(target.tags + word)))
                }
                6, 7 -> if (target != null) {
                    val token = store.delete(id).value().undo!!
                    model.tokens.removeAll { it.second.id == id }
                    model.tokens.add(Triple(token, target, index))
                    model.act(model.library - target)
                }
                8 -> if (model.tokens.isNotEmpty()) {
                    val (token, snippet, position) = model.tokens.removeAt(random.nextInt(model.tokens.size))
                    val isBack = model.library.any { it.id == snippet.id }
                    assertEquals(!isBack, store.restore(token).value(), where)
                    if (!isBack) model.act(ArrayList(model.library).apply { add(minOf(position, size), snippet) })
                }
                9 -> if (target != null) {
                    val copy = store.duplicate(id).value()
                    val name = target.name.trim()
                    val duplicate = target.copy(
                        id = copy, name = if (name.isEmpty()) "" else "$name Copy",
                        isEnabled = target.isEnabled && target.keyword.isEmpty(),
                    )
                    model.act(ArrayList(model.library).apply { add(index + 1, duplicate) })
                }
                10 -> {
                    val undone = model.undo.removeLastOrNull()
                    assertEquals(undone != null, store.undo().value(), where)
                    if (undone != null) {
                        model.redo.add(model.library)
                        model.library = undone
                    }
                }
                11 -> {
                    val redone = model.redo.removeLastOrNull()
                    assertEquals(redone != null, store.redo().value(), where)
                    if (redone != null) {
                        model.undo.add(model.library)
                        model.library = redone
                    }
                }
                12 -> {
                    val incoming = plain(500 + random.nextInt(5), name = "imported $step")
                    store.importSnippets(listOf(incoming)).value()
                    model.act(
                        if (model.library.any { it.id == incoming.id }) {
                            model.library.map { if (it.id == incoming.id) incoming else it }
                        } else {
                            listOf(incoming) + model.library
                        },
                    )
                }
                13 -> if (random.nextInt(3) == 0) {
                    while (store.flush() is StoreResult.Failure) Unit
                    assertEquals(store.ordinary, f.disk(), where)
                    store = f.opened(io())
                    model.restart(model.library)
                }
            }
            assertEquals(picture(model.library), picture(store.ordinary), where)
        }
        while (store.flush() is StoreResult.Failure) Unit
        assertEquals(store.ordinary, f.disk(), seed)
        assertTrue(f.backups("unsaved-").isEmpty(), "everything was saved in the end")
    }
}
