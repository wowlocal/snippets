package com.khm.snippets.core.store

import com.khm.snippets.core.vault.SecureSnippetProviding
import com.khm.snippets.core.vault.SecureSnippetStore
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * The secure half of the library as [LibraryStore] sees it: rows without bodies, and the
 * changes that need no key. No key, ciphertext or plaintext can be reached through it.
 *
 * Every function blocks on file I/O and throws [SecureSnippetStore.Failure].
 */
interface SecureRows : SecureSnippetProviding {
    /** Grows when the vault changed or was reloaded. */
    val revision: StateFlow<Long>

    /** Finishes a move between the two files that a crash cut short. Runs before `snippets.json` is read. */
    fun reconcileInterruptedMove()

    /** Changes metadata. The body is not reachable from here; [SnippetChanges.content] is `null`. */
    fun update(id: UUID, changes: SnippetChanges)

    fun delete(id: UUID)
}

/** [SecureRows] over the vault. */
class VaultRows(private val vault: SecureSnippetStore) : SecureRows, SecureSnippetProviding by vault {
    override val revision: StateFlow<Long> get() = vault.revision

    override fun reconcileInterruptedMove() {
        vault.reconcileInterruptedMove()
    }

    override fun update(id: UUID, changes: SnippetChanges) =
        vault.updateMetadata(id, changes.name, changes.keyword, changes.tags, changes.isEnabled, changes.isPinned)

    override fun delete(id: UUID) = vault.delete(id)
}
