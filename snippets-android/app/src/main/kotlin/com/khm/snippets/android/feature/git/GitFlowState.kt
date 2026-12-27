package com.khm.snippets.android.feature.git

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.core.git.GitSetupFailure

/** What the user asked of the Git screen. [failureTitle] is for a failure without a title of its own (screens-git.md §9). */
enum class GitOperation(@param:StringRes val failureTitle: Int) {
    Connect(R.string.git_error_title_connect),
    NewCode(R.string.git_error_title_new_code),
    ReplaceKeys(R.string.git_error_title_replace_keys),
    SecureSetup(R.string.git_error_title_secure_setup),
    Remove(R.string.git_error_title_remove),
}

/** The real steps of the operations (screens-git.md §4, §8), each with its running form. */
enum class GitStep(@param:StringRes val label: Int, @param:StringRes val running: Int) {
    CheckRepository(R.string.git_step_check, R.string.git_step_check_running),
    CheckPrivate(R.string.git_step_private, R.string.git_step_private_running),
    Create(R.string.git_step_create, R.string.git_step_create_running),
    Connect(R.string.git_step_connect, R.string.git_step_connect_running),
    Open(R.string.git_step_open, R.string.git_step_open_running),
    NewCode(R.string.git_step_new_code, R.string.git_step_new_code_running),
    ReplaceKeys(R.string.git_step_replace_keys, R.string.git_step_replace_keys_running),
    CheckLibrary(R.string.git_step_check_library, R.string.git_step_check_library_running),
    OpenSecure(R.string.git_step_open_secure, R.string.git_step_open_secure_running),
}

@Immutable
data class GitStepState(val step: GitStep, val state: StepState)

enum class HostKeyKind(val tag: String) { New("new"), Published("published"), Changed("changed") }

enum class CodePurpose { Connect, Secure }

/** What the user has to decide before an operation goes on (screens-git.md §4 to §8). */
@Immutable
sealed interface GitDecision {
    /**
     * @param previousFingerprint The key trusted so far; only for [HostKeyKind.Changed].
     * @param isListLost The list of trusted hosts was damaged: that this one is not on it says nothing.
     */
    @Immutable
    data class HostKey(
        val kind: HostKeyKind,
        val host: String,
        val keyType: String,
        val fingerprint: String,
        val publisher: String? = null,
        val previousFingerprint: String? = null,
        val isListLost: Boolean = false,
    ) : GitDecision

    data object ForeignBranch : GitDecision
    data object ChooseMode : GitDecision
    data object ConfirmPlainText : GitDecision
    data object PublicRepository : GitDecision
    data object VisibilityUnknown : GitDecision
    data object JoinPlainText : GitDecision
    data object ReplacedLibrary : GitDecision

    /**
     * @param problem What was wrong with the code before.
     * @param isChecking One is being checked.
     * @param refusals How many codes were refused. Typing takes the error away, and the next refusal may come before the
     *   screen has shown the checking: without this the same problem again would look like no change.
     */
    @Immutable
    data class CodeEntry(
        val purpose: CodePurpose,
        val problem: UiText? = null,
        val isChecking: Boolean = false,
        val refusals: Int = 0,
    ) : GitDecision

    @Immutable
    data class NewCode(val isActive: Boolean) : GitDecision
    data object ReplaceKeys : GitDecision

    /** @param hasLibraryKey Reconnecting later needs no recovery code. */
    @Immutable
    data class Remove(val hasLibraryKey: Boolean) : GitDecision
}

/** The answer to a [GitDecision]: the confirm, neutral or dismiss button, or a code. */
sealed interface GitAnswer {
    data object Confirm : GitAnswer

    /** `Plain Text Instead…`. */
    data object Alternative : GitAnswer
    data object Dismiss : GitAnswer

    class Code(val text: String) : GitAnswer {
        override fun toString(): String = "Code(<hidden>)"
    }
}

/**
 * A failure with the operation it ended, for the problem card or the field it is about.
 *
 * @param needsScreenLock The vault's key could not be kept because the device has no screen lock.
 *   `:core` only knows that a key is not there.
 */
@Immutable
class GitProblem(val failure: GitSetupFailure, val operation: GitOperation, val needsScreenLock: Boolean = false)

/** Everything the Git screen shows of the operation that runs or ran last. */
@Immutable
data class GitFlowState(
    val operation: GitOperation? = null,
    val steps: List<GitStepState> = emptyList(),
    val decision: GitDecision? = null,
    val outcome: UiText? = null,
    val problem: GitProblem? = null,
    /** A code was made that nobody has confirmed to have seen, because the process ended. */
    val isCodeUnseen: Boolean = false,
    /** Counts successful changes of the connection: the form folds and forgets what was typed. */
    val connections: Int = 0,
    /** The branch the user has gone over to (the suggested one), to be shown in its field. */
    val changedBranch: String? = null,
) {
    val isRunning: Boolean get() = operation != null

    /** The steps while there is something to follow or to put right; [outcome] says how it ended. */
    val visibleSteps: List<GitStepState> get() = if (isRunning || steps.any { it.state != StepState.Done }) steps else emptyList()
}
