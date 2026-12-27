package com.khm.snippets.android.platform.sync

import com.khm.snippets.android.platform.DurableMapFile
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.git.GitRemoteConfigurationException
import com.khm.snippets.core.git.GitRepositoryLocation
import com.khm.snippets.core.git.GitSetupForm
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** What was typed into the connection form. Never the token. */
data class GitFormDraft(val repository: String, val branch: String, val username: String) {
    override fun toString(): String = "GitFormDraft(<hidden>)"
}

/**
 * The two things the Git screen has to remember when the process ends in the middle of it: the
 * form, and for which libraries a recovery code was being made that nobody has confirmed to have
 * seen. The code itself is never written anywhere, so after such an end the screen can only say
 * that it could not be shown.
 *
 * Blocks. A failure loses a convenience and stops nothing.
 */
class GitFlowStore(file: File) {
    private val map = DurableMapFile(file)

    /** An address is saved without what may be a password in it ([withoutSecrets]). */
    var draft: GitFormDraft?
        get() = values().let { values -> values[REPOSITORY]?.let { GitFormDraft(it, values[BRANCH].orEmpty(), values[USERNAME].orEmpty()) } }
        set(draft) = change { values ->
            values -= setOf(REPOSITORY, BRANCH, USERNAME)
            val repository = draft?.repository?.let(::withoutSecrets).orEmpty()
            if (draft != null && repository.isNotEmpty()) {
                values += mapOf(REPOSITORY to repository, BRANCH to draft.branch, USERNAME to draft.username)
            }
        }

    /** The recovery code of some library was never seen. */
    val isCodeUnseen: Boolean get() = values().keys.any { it.startsWith(CODE) }

    /** @param library From [libraryId]. */
    fun isCodeUnseen(library: String): Boolean = CODE + library in values()

    /** A recovery code of [library] was made, or is about to be, and nobody has said that it is saved. */
    fun setCodeUnseen(library: String, unseen: Boolean) = change { if (unseen) it[CODE + library] = "unseen" else it -= CODE + library }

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

    companion object {
        private const val REPOSITORY = "repository"
        private const val BRANCH = "branch"
        private const val USERNAME = "username"
        private const val CODE = "code."

        /**
         * Names the library at the form's repository and branch: the same for its HTTPS and SSH
         * addresses, and no address itself, because it stays after the repository was removed here.
         * Null for an address that is none.
         */
        fun libraryId(form: GitSetupForm, allowsLoopback: Boolean): String? = try {
            val name = GitRepositoryLocation.parse(form.repository, allowsLoopback).canonicalIdentity + "\n" + form.branch.trim()
            MessageDigest.getInstance("SHA-256").digest(Utf8.encode(name)).copyOf(16).joinToString("") { "%02x".format(it) }
        } catch (_: GitRemoteConfigurationException) {
            null
        }

        /**
         * [address] as it may be kept on the disk. Many hosts offer `https://user:token@host/…` for
         * `git clone`; a token can also be in the query. The user name of an SSH address is no secret.
         * Empty when it cannot be told where the secret ends.
         */
        internal fun withoutSecrets(address: String): String {
            val text = address.trim()
            val schemeEnd = text.indexOf("://")
            val scheme = if (schemeEnd < 0) "" else text.substring(0, schemeEnd + 3)
            val rest = text.substring(scheme.length).substringBefore('?').substringBefore('#')
            val authority = rest.substringBefore('/')
            val path = rest.substring(authority.length)
            val user = authority.substringBefore('@', "")
            val host = authority.substringAfterLast('@')
            val isSsh = scheme.lowercase().let { it == "ssh://" || it == "git+ssh://" }
            // No repository has one in its path; a password with a slash in it looks like this.
            if ('@' in path) return ""
            // `git@host:path`; with a colon before the `@` it is `user:token@host` instead.
            if (scheme.isEmpty() && ':' in host && ':' !in user) return rest
            // A colon that begins no port: a password whose `@` is still to come.
            if (host.substringAfterLast(']').substringAfter(':', "0").any { !it.isDigit() }) return ""
            return scheme + (if (isSsh && user.isNotEmpty()) user.substringBefore(':') + "@" else "") + host + path
        }
    }
}
