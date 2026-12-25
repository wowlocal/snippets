package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.ImportConflict
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import java.util.UUID

/** The import rules of `SnippetStore.swift` (preflight, normalisation, merge) on in-memory lists. */
internal object ImportRules {
    fun conflicts(incoming: List<Snippet>, ordinary: List<Snippet>, secure: List<Snippet>): List<ImportConflict> {
        val inside = insideFile(incoming)
        return (inside.ifEmpty { withLibrary(incoming, ordinary, secure) }).take(ImportConflict.MAXIMUM_REPORTED)
    }

    private fun insideFile(incoming: List<Snippet>): List<ImportConflict> = buildList {
        val byId = HashMap<UUID, Snippet>()
        val byKeyword = HashMap<String, Snippet>()
        for (snippet in incoming) {
            byId.put(snippet.id, snippet)?.let { add(ImportConflict.DuplicateId(it.displayName, snippet.displayName)) }
            val key = foldedKeyword(snippet)
            if (key.isEmpty()) continue
            val first = byKeyword.putIfAbsent(key, snippet) ?: continue
            add(ImportConflict.DuplicateKeyword(snippet.normalizedKeyword, first.displayName, snippet.displayName))
        }
    }

    private fun withLibrary(incoming: List<Snippet>, ordinary: List<Snippet>, secure: List<Snippet>): List<ImportConflict> = buildList {
        for (snippet in incoming) {
            if (secure.any { it.id == snippet.id }) {
                add(ImportConflict.IdIsSecure(snippet.displayName))
                continue
            }
            val key = foldedKeyword(snippet)
            if (key.isEmpty()) continue
            val secureOwner = secure.firstOrNull { foldedKeyword(it) == key }
            if (secureOwner != null) {
                add(ImportConflict.KeywordIsSecure(snippet.displayName, snippet.normalizedKeyword, secureOwner.displayName))
                continue
            }
            val sameId = ordinary.firstOrNull { it.id == snippet.id } ?: continue
            val owner = ordinary.firstOrNull { it.id != snippet.id && foldedKeyword(it) == key } ?: continue
            add(ImportConflict.KeywordIsTaken(snippet.displayName, sameId.displayName, snippet.normalizedKeyword, owner.displayName))
        }
    }

    fun normalized(incoming: Snippet): Snippet = incoming.copy(
        keyword = incoming.normalizedKeyword,
        tags = SnippetTagging.normalizedTags(incoming.tags),
        updatedAt = maxOf(incoming.updatedAt, incoming.createdAt),
    )

    /** Merges by id, then by keyword, else adds at the top. Returns the id the entry ends up with. */
    fun upsert(incoming: Snippet, into: MutableList<Snippet>): UUID {
        val sameId = into.indexOfFirst { it.id == incoming.id }
        val key = foldedKeyword(incoming)
        val sameKeyword = if (key.isEmpty()) -1 else into.indexOfFirst { foldedKeyword(it) == key }
        val installed = when {
            sameId >= 0 -> incoming.also { into[sameId] = it }
            sameKeyword >= 0 -> incoming.copy(id = into[sameKeyword].id, createdAt = into[sameKeyword].createdAt).also { into[sameKeyword] = it }
            else -> incoming.also { into.add(0, it) }
        }
        return installed.id
    }

    fun foldedKeyword(snippet: Snippet): String = SnippetTagging.filterKey(snippet.normalizedKeyword)
}
