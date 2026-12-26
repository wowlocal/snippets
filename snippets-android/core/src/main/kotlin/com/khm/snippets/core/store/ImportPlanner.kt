package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import java.util.TreeSet
import java.util.UUID

/** Why an imported record cannot be merged. The names are for the screen; [toString] has none. */
sealed class ImportConflict {

    /** Two records of the file have one id. */
    data class RepeatedId(val id: UUID, val firstName: String, val secondName: String) : ImportConflict() {
        override fun toString() = "RepeatedId"
    }

    /** Two records of the file have one keyword. */
    data class RepeatedKeyword(val keyword: String, val firstName: String, val secondName: String) : ImportConflict() {
        override fun toString() = "RepeatedKeyword"
    }

    /** The id is a secure snippet's: importing would put a plaintext copy beside it. */
    data class IdIsSecure(val name: String) : ImportConflict() {
        override fun toString() = "IdIsSecure"
    }

    data class KeywordIsSecure(val name: String, val keyword: String, val secureName: String) : ImportConflict() {
        override fun toString() = "KeywordIsSecure"
    }

    /** The id matches one snippet here and the keyword another. */
    data class KeywordIsTaken(val name: String, val idMatchName: String, val keyword: String, val ownerName: String) :
        ImportConflict() {
        override fun toString() = "KeywordIsTaken"
    }
}

/** What an import would do, for its confirmation. */
data class ImportPreview(val total: Int, val added: Int, val replaced: Int)

/** The rules of a JSON import (`preparedImport` and `upsertImportedSnippet` in `SnippetStore.swift`). Pure. */
object ImportPlanner {

    const val MAXIMUM_REPORTED_CONFLICTS: Int = 8

    internal class Refused(val failure: StoreFailure) : Exception(failure.toString())

    /**
     * [incoming] ready to be merged: keywords sanitized, tags normalized, `updatedAt` not
     * before `createdAt`.
     *
     * @param ordinary the library it will be merged into; empty for a recovery, which
     *   replaces it.
     * @throws Refused with every conflict found in the file, or else with the library.
     */
    internal fun prepare(incoming: List<Snippet>, ordinary: List<Snippet>, secureShells: List<Snippet>): List<Snippet> {
        val imported = check(incoming)
        checkAgainst(imported, ordinary, secureShells)
        return imported
    }

    /** The part of [prepare] that looks at the file alone, for a caller that does it before it takes a lock. */
    internal fun check(incoming: List<Snippet>): List<Snippet> {
        refuse(conflictsWithin(incoming))
        return incoming.map(::normalized)
    }

    /** The rest of [prepare]. */
    internal fun checkAgainst(imported: List<Snippet>, ordinary: List<Snippet>, secureShells: List<Snippet>) =
        refuse(conflictsWith(imported, ordinary, secureShells))

    private fun refuse(conflicts: List<ImportConflict>) {
        if (conflicts.isEmpty()) return
        throw Refused(StoreFailure.ImportConflicts(conflicts.take(MAXIMUM_REPORTED_CONFLICTS), conflicts.size))
    }

    private fun conflictsWithin(incoming: List<Snippet>): List<ImportConflict> {
        val conflicts = ArrayList<ImportConflict>()
        val byId = HashMap<UUID, Snippet>()
        val byKeyword = HashMap<String, Snippet>()
        for (snippet in incoming) {
            byId.putIfAbsent(snippet.id, snippet)?.let {
                conflicts.add(ImportConflict.RepeatedId(snippet.id, it.displayName, snippet.displayName))
            }
            val key = keywordKey(snippet)
            if (key.isEmpty()) continue
            val first = byKeyword.putIfAbsent(key, snippet) ?: continue
            conflicts.add(ImportConflict.RepeatedKeyword(snippet.normalizedKeyword, first.displayName, snippet.displayName))
        }
        return conflicts
    }

    private fun conflictsWith(
        imported: List<Snippet>,
        ordinary: List<Snippet>,
        secureShells: List<Snippet>,
    ): List<ImportConflict> {
        val secureIds = secureShells.mapTo(HashSet()) { it.id }
        val secureByKeyword = secureShells.groupBy(::keywordKey)
        val ordinaryById = HashMap<UUID, Snippet>()
        for (snippet in ordinary) ordinaryById.putIfAbsent(snippet.id, snippet)
        val ordinaryByKeyword = ordinary.groupBy(::keywordKey)

        return imported.mapNotNull { incoming ->
            if (incoming.id in secureIds) return@mapNotNull ImportConflict.IdIsSecure(incoming.displayName)
            val key = keywordKey(incoming)
            if (key.isEmpty()) return@mapNotNull null
            secureByKeyword[key]?.first()?.let {
                return@mapNotNull ImportConflict.KeywordIsSecure(incoming.displayName, incoming.keyword, it.displayName)
            }
            val idMatch = ordinaryById[incoming.id] ?: return@mapNotNull null
            val owner = ordinaryByKeyword[key]?.firstOrNull { it.id != incoming.id } ?: return@mapNotNull null
            ImportConflict.KeywordIsTaken(incoming.displayName, idMatch.displayName, incoming.keyword, owner.displayName)
        }
    }

    /**
     * Merges prepared records one after the other: the same id replaces the record; else
     * the same keyword replaces it and keeps its id and creation time; else the record
     * goes to the front.
     */
    internal fun merge(imported: List<Snippet>, library: List<Snippet>): List<Snippet> {
        // Positions: 0 and up in `library`, -1 and down for records put in front of it.
        val records = HashMap<Int, Snippet>()
        val byId = HashMap<UUID, Int>()
        val byKeyword = HashMap<String, TreeSet<Int>>()
        fun put(position: Int, snippet: Snippet) {
            records.put(position, snippet)?.let { byKeyword[keywordKey(it)]?.remove(position) }
            byKeyword.getOrPut(keywordKey(snippet)) { TreeSet() }.add(position)
        }
        for ((position, snippet) in library.withIndex()) {
            put(position, snippet)
            byId.putIfAbsent(snippet.id, position)
        }

        var front = 0
        for (snippet in imported) {
            val sameId = byId[snippet.id]
            val key = keywordKey(snippet)
            val sameKeyword = if (key.isEmpty()) null else byKeyword[key]?.firstOrNull()
            when {
                sameId != null -> put(sameId, snippet)
                sameKeyword != null -> {
                    val existing = records.getValue(sameKeyword)
                    put(sameKeyword, snippet.copy(id = existing.id, createdAt = existing.createdAt))
                }
                else -> {
                    front -= 1
                    put(front, snippet)
                    byId[snippet.id] = front
                }
            }
        }
        return (front until library.size).map { records.getValue(it) }
    }

    internal fun keywordKey(snippet: Snippet): String = SnippetTagging.filterKey(snippet.normalizedKeyword)

    private fun normalized(snippet: Snippet): Snippet = snippet.wellFormed().copy(
        updatedAt = if (snippet.updatedAt < snippet.createdAt) snippet.createdAt else snippet.updatedAt,
    )
}
