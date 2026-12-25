package com.khm.snippets.core.git

import java.io.File
import java.io.IOException
import java.util.UUID

/** One commit's library, as the cache holds it. */
internal class GitSnapshot(
    val commit: GitObjectId,
    val tree: GitObjectId,
    val rootEntries: List<GitTreeEntry>,
    val manifest: GitSyncManifest,
    val recordsTree: GitObjectId?,
    /** Two-hex-digit directory name under `records/` to its tree. */
    val fanout: Map<String, GitObjectId>,
    /** `snippets/` in a plain-text library. */
    val snippetsTree: GitObjectId?,
)

/** One tree edit: slash-free path components to the blob to put there, or null to remove the path. */
internal typealias GitTreeEdits = Map<List<String>, GitObjectId?>

/**
 * Complete snapshots over a [GitObjectCache]: reading a library out of one, adding one
 * from a pack or from a commit made here, and building the trees of the next commit.
 *
 * Does blocking file I/O and hashing. The transport calls it from its I/O dispatcher, one
 * operation at a time; the cache is opened on first use, not in the constructor, so a
 * transport can be made on the main thread.
 */
internal class GitSnapshotStore(directory: File, scope: String) {
    private val cache by lazy(LazyThreadSafetyMode.NONE) { GitObjectCache(directory, scope) }

    // MARK: Snapshots

    /** Every commit whose complete snapshot is held, most recently used first. */
    val commits: List<GitObjectId> get() = cache.snapshotCommits

    fun retainedTree(commit: GitObjectId): GitObjectId? = cache.retainedTree(commit)

    /** Keeps these `(commit, tree)` snapshots until the next pin replaces them. */
    fun pin(snapshots: List<Pair<GitObjectId, GitObjectId>>) = cache.pin(snapshots)

    /** Forgets everything. What cannot be removed is re-hashed before it is ever used. */
    fun clear() {
        try {
            cache.removeAll()
        } catch (_: IOException) {
            // The next write reports a file system that stays unusable.
        }
    }

    /** The snapshot of `commit`, or null when it is not held or cannot be read. */
    fun snapshotOrNull(commit: GitObjectId): GitSnapshot? = try {
        snapshot(commit)
    } catch (_: GitSyncLayoutException) {
        null
    } catch (_: GitFormatException) {
        null
    }

    @Throws(GitSyncLayoutException::class, GitFormatException::class)
    fun snapshot(commit: GitObjectId): GitSnapshot {
        val tree = cache.retainedTree(commit) ?: missing()
        val rootEntries = entries(tree)
        val manifestEntry = rootEntries.firstOrNull { it.isNamed(GitSyncLayout.MANIFEST_NAME) && it.isRegularFile }
            ?: throw GitSyncLayoutException(GitSyncLayoutException.Kind.NOT_A_LIBRARY)
        val manifest = GitSyncManifest.decode(blob(manifestEntry.id).content)
        fun directory(name: String): GitObjectId? = rootEntries.firstOrNull { it.isNamed(name) && it.isTree }?.id
        val recordsTree = directory(GitSyncLayout.RECORDS_NAME)
        val fanout = LinkedHashMap<String, GitObjectId>()
        if (recordsTree != null) {
            for (entry in entries(recordsTree)) {
                val name = entry.nameString
                if (entry.isTree && name != null && GitSyncLayout.isFanoutName(name)) fanout[name] = entry.id
            }
        }
        return GitSnapshot(
            commit, tree, rootEntries, manifest, recordsTree, fanout, directory(GitPlainSnippetFile.DIRECTORY_NAME),
        )
    }

    /**
     * Stores every object reachable from `head` and retains it. Returns false, storing
     * nothing, if any reachable object is in neither `objects` nor the cache.
     */
    @Throws(IOException::class)
    fun install(head: GitObjectId, objects: Map<GitObjectId, GitObject>): Boolean {
        // Only objects that arrived in `objects` need writing; anything found in the cache
        // was just read back and re-hashed.
        val toStore = LinkedHashMap<GitObjectId, GitObject>()
        fun lookup(id: GitObjectId): GitObject? = objects[id]?.also { toStore[id] = it } ?: cache.get(id)

        val commitObject = lookup(head)?.takeIf { it.type == GitObjectType.COMMIT } ?: return false
        val tree = try {
            GitCommit.parse(commitObject.content).tree
        } catch (_: GitFormatException) {
            return false
        }
        val seen = HashSet<GitObjectId>()
        val stack = arrayListOf(tree)
        while (stack.isNotEmpty()) {
            val id = stack.removeAt(stack.lastIndex)
            if (!seen.add(id)) continue
            val found = lookup(id)?.takeIf { it.type == GitObjectType.TREE } ?: return false
            val entries = try {
                GitTree.parse(found.content)
            } catch (_: GitFormatException) {
                return false
            }
            for (entry in entries) {
                if (entry.isTree) {
                    stack.add(entry.id)
                } else if (entry.isRegularFile) {
                    val blob = objects[entry.id]
                    if (blob != null) {
                        if (blob.type != GitObjectType.BLOB) return false
                        toStore[entry.id] = blob
                    } else if (!cache.contains(entry.id)) {
                        return false
                    }
                }
            }
        }
        // Children before parents, so a crash can leave orphans but never a tree whose
        // children are missing.
        return cache.install(toStore.values.reversed(), head, tree)
    }

    // MARK: Objects

    fun objectOrNull(id: GitObjectId): GitObject? = cache.get(id)

    fun blobOrNull(id: GitObjectId): GitObject? = cache.get(id)?.takeIf { it.type == GitObjectType.BLOB }

    fun blob(id: GitObjectId): GitObject = blobOrNull(id) ?: missing()

    fun entries(tree: GitObjectId): List<GitTreeEntry> {
        val found = cache.get(tree)?.takeIf { it.type == GitObjectType.TREE } ?: missing()
        return GitTree.parse(found.content)
    }

    /** The record files in one fanout directory, by id. Other names are ignored. */
    fun recordEntries(tree: GitObjectId, prefix: String): Map<UUID, GitObjectId> {
        val result = LinkedHashMap<UUID, GitObjectId>()
        for (entry in entries(tree)) {
            if (!entry.isRegularFile) continue
            val id = entry.nameString?.let { GitSyncLayout.recordId(it, prefix) } ?: continue
            result[id] = entry.id
        }
        return result
    }

    private fun missing(): Nothing = throw GitSyncLayoutException(GitSyncLayoutException.Kind.MISSING_OBJECT)

    // MARK: Trees

    /**
     * The id of `tree` (null: empty) after `edits`, adding every new tree object to
     * `objects`. Entries no edit names are kept byte for byte. Setting a path replaces
     * every entry of that name, whatever its type; a directory left empty disappears, and
     * the result is null when nothing is left at all.
     */
    fun edit(tree: GitObjectId?, edits: GitTreeEdits, objects: MutableList<GitObject>): GitObjectId? {
        val entries = ArrayList(tree?.let(::entries).orEmpty())
        val nested = LinkedHashMap<String, LinkedHashMap<List<String>, GitObjectId?>>()
        // Whole names first: removing `records` and then adding a file below it starts it afresh.
        for ((path, blob) in edits) {
            if (path.size == 1) {
                entries.removeAll { it.isNamed(path[0]) }
                if (blob != null) entries.add(GitTreeEntry.blob(path[0], blob))
            } else {
                nested.getOrPut(path[0]) { LinkedHashMap() }[path.drop(1)] = blob
            }
        }
        for ((name, children) in nested) {
            val existing = entries.firstOrNull { it.isNamed(name) && it.isTree }?.id
            val subtree = edit(existing, children, objects)
            entries.removeAll { it.isNamed(name) }
            if (subtree != null) entries.add(GitTreeEntry.tree(name, subtree))
        }
        if (entries.isEmpty()) return null
        val edited = GitObject(GitObjectType.TREE, GitTree.serialize(entries))
        objects.add(edited)
        return edited.id
    }
}

/** Compared as bytes: git names need not be text, and equal-looking names in different forms are different files. */
internal fun GitTreeEntry.isNamed(text: String): Boolean = name.contentEquals(text.toByteArray(Charsets.UTF_8))
