package com.khm.snippets.android.feature.git

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.SecretLeaveDialog
import com.khm.snippets.android.ui.components.SecretScreen
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.android.ui.model.SecretScreenUi

/**
 * GIT-CODE-SHOW (screens-git.md §7), drawn by the app shell over whatever is open while
 * [GitCodePresenter] holds a code. There is no way past it but saying that the code is saved.
 */
@Composable
fun GitCodeHost(presenter: GitCodePresenter, clipboard: ClipboardService) {
    val request by presenter.request.collectAsStateWithLifecycle()
    val current = request ?: return
    var copied by remember(current) { mutableStateOf(false) }
    var isLeaving by rememberSaveable { mutableStateOf(false) }
    val haptics = rememberSnippetsHaptics()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val done = {
        isLeaving = false
        current.acknowledge()
    }
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = { isLeaving = true }, secure = true) { compact ->
        SecretScreen(
            ui = SecretScreenUi(
                routeTag = GitTags.CODE_SHOW,
                title = stringResource(R.string.git_code_show_title),
                heading = stringResource(R.string.git_code_show_heading),
                body = stringResource(R.string.git_code_show_body),
                code = CodeFormat.sanitize(current.code.text),
                doneTitle = stringResource(R.string.git_code_show_done),
                copiedMessage = if (copied) stringResource(R.string.git_code_show_copied) else null,
                note = stringResource(R.string.git_code_show_note),
                warning = current.warning?.resolve(),
                isHidden = !lifecycle.isAtLeast(Lifecycle.State.RESUMED),
            ),
            onCopy = {
                clipboard.copySecret(current.code.text, CODE_CLIP_MILLIS)
                copied = true
                haptics.perform(SnippetsHaptic.SecretCopied)
            },
            onDone = done,
            onClose = {},
            compact = compact,
        )
    }
    if (isLeaving) {
        SecretLeaveDialog(
            message = stringResource(R.string.git_code_show_leave),
            leaveLabel = stringResource(R.string.git_code_show_done),
            onGoBack = { isLeaving = false },
            onLeave = done,
        )
    }
}

/** A copied Git recovery code is cleared after 2 minutes (DESIGN.md §11). */
private const val CODE_CLIP_MILLIS = 2 * 60_000L
