package com.khm.snippets.android.feature.git

import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.ui.model.ProblemSeverity
import com.khm.snippets.core.git.GitRecoveryCode
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSshHost
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/** Every failure of the Git setup has words, a place and, where the design gives one, a way out. */
class GitFailureTextTest {
    /** One instance of every case, found through the sealed class itself: a new case cannot be forgotten. */
    private val failures: List<GitSetupFailure> = GitSetupFailure::class.java.permittedSubclasses.map { type ->
        val constructor = type.declaredConstructors.filterNot { it.isSynthetic }.maxBy { it.parameterCount }
        val arguments = constructor.parameterTypes.map { parameter ->
            when (parameter) {
                GitSshHost::class.java -> GitSshHost("git", "git.example.com", 2222)
                GitRecoveryCode::class.java -> GitRecoveryCode("AAAA")
                UUID::class.java -> UUID.randomUUID()
                String::class.java -> "github.com/me/library"
                Int::class.javaPrimitiveType -> 2
                Map::class.java -> mapOf(UUID.randomUUID() to SyncHoldReason.RECORD_TOO_LARGE)
                VaultAuthenticationResult::class.java -> VaultAuthenticationResult.FAILED
                else -> error("no value for $parameter of ${type.simpleName}")
            }
        }
        constructor.newInstance(*arguments.toTypedArray()) as GitSetupFailure
    }

    private fun card(failure: GitSetupFailure, operation: GitOperation = GitOperation.Connect) =
        (GitFailureText.place(GitProblem(failure, operation)) as? GitFailurePlace.Card)?.card

    @Test
    fun everyFailureHasItsOwnSentence() {
        assertEquals(50, failures.size)
        assertEquals(50, failures.map { it.code }.distinct().size)
        for (failure in failures) {
            for (hasOthers in listOf(false, true)) {
                val text = SourceStrings.resolve(GitFailureText.message(failure, hasOthers))
                assertTrue("${failure.code}: $text", text.length > 20)
                assertFalse("${failure.code} keeps a placeholder: $text", Regex("%\\d").containsMatchIn(text))
                assertFalse(failure.code, text.contains("AAAA"))
            }
        }
        assertEquals("two failures say the same", failures.size, failures.map { SourceStrings.resolve(GitFailureText.message(it)) }.distinct().size)
    }

    @Test
    fun everyFailureIsAtItsFieldOrInACardWithATitle() {
        for (failure in failures) {
            when (val place = GitFailureText.place(GitProblem(failure, GitOperation.Connect))) {
                is GitFailurePlace.Field -> assertTrue(failure.code, failure.code.startsWith("invalid_") || failure.code == "missing_token")
                is GitFailurePlace.Card -> {
                    assertEquals(failure.code, place.card.code)
                    assertTrue(failure.code, SourceStrings.resolve(place.card.title).isNotBlank())
                }
            }
        }
        assertEquals(4, failures.count { card(it) == null })
    }

    /** screens-git.md §9: which are warnings, and where each leads. */
    @Test
    fun severityAndActionsFollowTheDesign() {
        val byCode = failures.associateBy { it.code }
        fun actions(code: String) = card(byCode.getValue(code))!!.actions
        val warnings = failures.mapNotNull(::card).filter { it.severity == ProblemSeverity.Warning }.map { it.code }.toSet()
        assertEquals(
            setOf(
                "unreachable", "rate_limited", "library_exists", "library_changed", "recovery_code_required", "busy", "switch_in_progress",
                "ssh_host_key_unknown", "vault_authentication", "sync_before_secure_setup", "sync_before_rotation", "pending_secure_conflicts",
                "held_records",
            ),
            warnings,
        )
        assertEquals(listOf(GitCardAction.EnterToken, GitCardAction.OpenTokenPage), actions("authentication"))
        assertEquals(listOf(GitCardAction.CopyPublicKey, GitCardAction.OpenDeployKeyPage), actions("ssh_permission_denied"))
        assertEquals(listOf(GitCardAction.ReviewHostKey), actions("ssh_host_key_changed"))
        assertEquals(listOf(GitCardAction.Reconnect), actions("rotated_but_not_saved"))
        assertEquals(listOf(GitCardAction.SyncNow), actions("rotation_uncertain"))
        assertEquals(listOf(GitCardAction.SwitchAndSync), actions("sync_before_secure_setup"))
        assertEquals(listOf(GitCardAction.OpenSecureSnippets), actions("different_vault"))
        assertEquals(emptyList<GitCardAction>(), actions("vault_held_elsewhere"))
        // Without a title of its own a failure takes the operation's.
        assertEquals("Couldn’t Replace the Keys", SourceStrings.resolve(card(byCode.getValue("invalid_recovery_code"), GitOperation.ReplaceKeys)!!.title))
    }

    @Test
    fun hostsAndCountsAreNamed() {
        val host = GitSshHost("git", "git.example.com", 2222)
        assertEquals(
            "[git.example.com]:2222 accepted the SSH login but doesn’t run git for it. Check the address, or use the repository’s https:// address.",
            SourceStrings.resolve(GitFailureText.message(GitSetupFailure.SshNoGit(host))),
        )
        assertEquals("git_error_different_vault(3)", SourceStrings.resolve(GitFailureText.message(GitSetupFailure.DifferentVault(3))))
        assertTrue(SourceStrings.resolve(GitFailureText.message(GitSetupFailure.DifferentVault(0))).startsWith("This device has synced secure snippets"))
    }

    /** screens-git.md §10: every code the engine can report while Git syncs. */
    @Test
    fun everyRuntimeCodeHasACard() {
        val codes = listOf(
            "git_http_401", "git_http_403", "git_credential_required", "git_ssh_host_key_unknown", "git_ssh_host_key_changed",
            "git_ssh_permission_denied", "git_repository_not_found", "git_key_required", "git_configuration_required", "git_library_replaced",
            "git_repository_not_initialized", "git_branch_not_snippets_library", "git_sync_schema_unsupported", "git_push_rejected",
            "git_response_too_large", "git_library_mode_changed", "git_push_too_large", "git_unsupported_ssh_algorithms",
            "git_unsupported_ssh_handshake", "git_unsupported_ssh_no_git", "git_unsupported_ssh_exec", "git_unsupported_ssh_unavailable",
            "git_unsupported_ssh", "git_unsupported_not_smart_http", "git_unsupported_object_format", "git_unsupported_report_status",
            "git_unsupported_delete_refs", "record_too_large", "git_invalid_path", "git_record_malformed", "invalid_batch_size",
        )
        for (code in codes) {
            val card = GitFailureText.runtimeCard(SyncFailureCode(code), usesSsh = false)
            assertNotNull(code, card)
            val message = SourceStrings.resolve(card.message)
            assertTrue("$code: $message", message.length > 20 && message.endsWith(".") && !message.contains("%"))
        }
        fun actions(code: String, ssh: Boolean) = GitFailureText.runtimeCard(SyncFailureCode(code), ssh).actions
        assertEquals(listOf(GitCardAction.ChangeConnection), actions("git_http_401", false))
        assertEquals(listOf(GitCardAction.ChangeAddress), actions("git_repository_not_found", true))
        assertEquals(listOf(GitCardAction.Reconnect), actions("git_library_replaced", false))
        assertEquals("One snippet is larger than 900,000 bytes, the limit for one record.", SourceStrings.resolve(GitFailureText.runtimeCard(SyncFailureCode("record_too_large"), false).message))
    }
}
