package com.khm.snippets.core.store

import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet
import java.util.UUID

/**
 * Undo and redo of whole-library snapshots, with the open edit transaction
 * (`SnippetStore`'s `undoStack`, `redoStack` and `editTransactionSnapshot`).
 *
 * A transaction groups the edits between focus and blur of a field into one step. A
 * discrete action in the middle of one splits it: the edits so far become a step of their
 * own, then the action, and the transaction goes on from there.
 *
 * Snapshots share their unchanged snippets, so a level costs one list. Not thread-safe:
 * [LibraryStore] calls it under its lock.
 */
internal class UndoHistory {

    private val undo = ArrayList<List<Snippet>>()
    private val redo = ArrayList<List<Snippet>>()
    private var transaction: List<Snippet>? = null
    private var restartsTransaction = false

    val depth: Int get() = undo.size
    val top: List<Snippet>? get() = undo.lastOrNull()

    fun beginTransaction(current: List<Snippet>) {
        if (transaction == null) transaction = current
    }

    fun commitTransaction(current: List<Snippet>) {
        val baseline = transaction ?: return
        transaction = null
        if (baseline != current) push(baseline)
    }

    /** Before a discrete action changes [current] (`pushUndo()`). Follow with [didChange]. */
    fun willAct(current: List<Snippet>) {
        transaction?.let { baseline ->
            transaction = null
            restartsTransaction = true
            if (baseline != current) append(baseline)
        }
        push(current)
    }

    /** Before a field edit changes [current]: a step of its own only outside a transaction. */
    fun willEdit(current: List<Snippet>) {
        if (transaction == null) push(current) else redo.clear()
    }

    /** After any change: a transaction that [willAct] split starts again from [current]. */
    fun didChange(current: List<Snippet>) {
        if (!restartsTransaction) return
        restartsTransaction = false
        transaction = current
    }

    fun undo(current: List<Snippet>): List<Snippet>? {
        val snapshot = undo.removeLastOrNull() ?: return null
        redo.add(current)
        return snapshot
    }

    fun redo(current: List<Snippet>): List<Snippet>? {
        val snapshot = redo.removeLastOrNull() ?: return null
        undo.add(current)
        return snapshot
    }

    fun clear() {
        undo.clear()
        redo.clear()
        transaction = null
        restartsTransaction = false
    }

    /**
     * Forgets a discarded blank draft. Its creation is dropped while that is provably the
     * step on top; the id then leaves every other level, and with it the levels that no
     * longer differ from the one they lead to. A row nobody typed into cannot come back.
     */
    fun eraseDraft(id: UUID, creationDepth: Int, creationTop: List<Snippet>?, current: List<Snippet>) {
        if (undo.size == creationDepth && undo.lastOrNull() == creationTop) undo.removeLastOrNull()
        erase(setOf(id), current)
        if (transaction?.any { it.id == id } == true) transaction = null
    }

    /**
     * Takes snippets that moved into the vault out of every level. Swift keeps them, and
     * an undo of an edit from before the move then puts the plaintext back beside the
     * secure record.
     */
    fun eraseSecured(ids: Set<UUID>, current: List<Snippet>) {
        erase(ids, current)
        transaction = transaction?.filter { it.id !in ids }
    }

    private fun erase(ids: Set<UUID>, current: List<Snippet>) {
        for (stack in listOf(undo, redo)) {
            val kept = ArrayDeque<List<Snippet>>()
            var successor = current
            for (level in stack.asReversed()) {
                val without = if (level.any { it.id in ids }) level.filter { it.id !in ids } else level
                if (without == successor) continue
                kept.addFirst(without)
                successor = without
            }
            stack.clear()
            stack.addAll(kept)
        }
    }

    /**
     * Restates every level against a library that changed underneath (`rebaseUndoHistory`),
     * so undo keeps meaning "take back my edit" and never removes what another device
     * added. Above [REBASE_BUDGET] the history is cleared instead: that loses undo, never data.
     */
    fun rebase(before: List<Snippet>, merged: List<Snippet>) {
        if ((undo.size + redo.size).toLong() * maxOf(merged.size, 1) > REBASE_BUDGET) {
            undo.clear()
            redo.clear()
            transaction = transaction?.let { merged }
            return
        }
        fun rebased(level: List<Snippet>) = LocalMerge.rebaseSnapshot(level, capturedAgainst = before, merged = merged)
        undo.replaceAll(::rebased)
        redo.replaceAll(::rebased)
        transaction = transaction?.let(::rebased)
    }

    private fun push(snapshot: List<Snippet>) {
        append(snapshot)
        redo.clear()
    }

    private fun append(snapshot: List<Snippet>) {
        undo.add(snapshot)
        if (undo.size > MAXIMUM_LEVELS) undo.removeAt(0)
    }

    companion object {
        const val MAXIMUM_LEVELS = 50
        const val REBASE_BUDGET = 20_000L
    }
}

/**
 * The deletions that can still be taken back one by one (`pendingDeletionUndos`). A token
 * works once, a newer deletion of the same snippet replaces it, and only the last
 * [MAXIMUM] are kept. Not thread-safe.
 */
internal class DeletionUndo {

    class Entry(val token: DeletionToken, val snippet: Snippet, val index: Int)

    private val entries = ArrayList<Entry>()
    private var serial = 0L

    fun remember(snippet: Snippet, index: Int): DeletionToken {
        forget(setOf(snippet.id))
        val token = DeletionToken(snippet.id, ++serial)
        entries.add(Entry(token, snippet, index))
        if (entries.size > MAXIMUM) entries.removeAt(0)
        return token
    }

    /** The deletion of [token], which is spent whatever happens next. */
    fun take(token: DeletionToken): Entry? {
        val position = entries.indexOfFirst { it.token == token }
        return if (position < 0) null else entries.removeAt(position)
    }

    fun forget(ids: Set<UUID>) {
        entries.removeAll { it.snippet.id in ids }
    }

    companion object {
        const val MAXIMUM = 50
    }
}
