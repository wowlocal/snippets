package com.khm.snippets.android.feature.git

import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.core.git.GitRecoveryCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A recovery code on screen. @param warning Why it matters even more: the operation's result is uncertain. */
class GitCodeRequest internal constructor(
    val code: GitRecoveryCode,
    val warning: UiText?,
    private val answer: CompletableDeferred<Unit>,
) {
    /** `Done, I’ve Saved It`. */
    fun acknowledge() {
        answer.complete(Unit)
    }
}

/**
 * Shows a library's recovery code, exactly once (components.md §14). It is held here, for the
 * whole process and nowhere else, until the user says that it is saved: a rotation, a recreated
 * activity or a stay in the background cannot lose it, and nothing writes it down.
 */
class GitCodePresenter {
    private val current = MutableStateFlow<GitCodeRequest?>(null)

    val request: StateFlow<GitCodeRequest?> = current.asStateFlow()

    /** The code is held before the first suspension; returns when the user has acknowledged it. */
    suspend fun present(code: GitRecoveryCode, warning: UiText?) {
        val answer = CompletableDeferred<Unit>()
        val request = GitCodeRequest(code, warning, answer)
        current.value = request
        try {
            answer.await()
        } finally {
            current.compareAndSet(request, null)
        }
    }
}
