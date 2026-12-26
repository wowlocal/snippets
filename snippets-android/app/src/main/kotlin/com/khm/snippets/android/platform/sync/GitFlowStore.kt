package com.khm.snippets.android.platform.sync

import com.khm.snippets.android.platform.DurableMapFile
import java.io.File
import java.io.IOException

/** What was typed into the connection form. Never the token. */
data class GitFormDraft(val repository: String, val branch: String, val username: String) {
    override fun toString(): String = "GitFormDraft(<hidden>)"
}

/**
 * The two things the Git screen has to remember when the process ends in the middle of it: the
 * form, and that a recovery code was being made. The code itself is never written anywhere, so
 * after such an end the screen can only say that it could not be shown.
 *
 * Blocks. A failure loses a convenience and stops nothing.
 */
class GitFlowStore(file: File) {
    private val map = DurableMapFile(file)

    var draft: GitFormDraft?
        get() = values().let { values -> values[REPOSITORY]?.let { GitFormDraft(it, values[BRANCH].orEmpty(), values[USERNAME].orEmpty()) } }
        set(draft) = change { values ->
            values -= setOf(REPOSITORY, BRANCH, USERNAME)
            if (draft != null) values += mapOf(REPOSITORY to draft.repository, BRANCH to draft.branch, USERNAME to draft.username)
        }

    /** A recovery code was made, or was about to be, and nobody has said that it is saved. */
    var isCodeUnseen: Boolean
        get() = CODE in values()
        set(unseen) = change { if (unseen) it[CODE] = "unseen" else it -= CODE }

    private fun values(): Map<String, String> = try {
        map.load()
    } catch (_: IOException) {
        emptyMap()
    }

    @Synchronized
    private fun change(edit: (MutableMap<String, String>) -> Unit) {
        val before = values()
        val after = before.toMutableMap().also(edit)
        if (after == before) return
        try {
            map.save(after)
        } catch (_: IOException) {
            // See above.
        }
    }

    private companion object {
        const val REPOSITORY = "repository"
        const val BRANCH = "branch"
        const val USERNAME = "username"
        const val CODE = "code"
    }
}
