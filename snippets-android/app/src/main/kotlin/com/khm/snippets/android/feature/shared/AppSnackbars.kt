package com.khm.snippets.android.feature.shared

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalResources
import com.khm.snippets.android.R
import com.khm.snippets.android.data.UndoToken
import com.khm.snippets.android.ui.components.SnackbarController
import com.khm.snippets.android.ui.components.SnackbarKind
import kotlinx.coroutines.Job
import java.util.UUID

/**
 * The one action a snackbar can offer. It names what to do instead of carrying a callback: the
 * app shell performs it, also after the screen that asked for the snackbar has gone.
 */
@Immutable
sealed interface SnackbarAction {
    val label: Int

    /** Puts back the entry of this deletion. */
    @Immutable
    data class Undo(val token: UndoToken) : SnackbarAction {
        override val label: Int get() = R.string.action_undo
    }

    /** Removes the entry that shared text has just created. */
    @Immutable
    data class DiscardCreated(val id: UUID) : SnackbarAction {
        override val label: Int get() = R.string.action_discard
    }

    /** Opens the ordinary copy that text typed into a snippet became. */
    @Immutable
    data class OpenCopy(val id: UUID) : SnackbarAction {
        override val label: Int get() = R.string.action_open_copy
    }

    /** Offers a document that was just written to other apps. */
    @Immutable
    data class ShareDocument(val uri: String, val mimeType: String) : SnackbarAction {
        override val label: Int get() = R.string.action_share
    }
}

/** A snackbar a ViewModel asks for, through its effects. The screen hands it to [AppSnackbars]. */
@Immutable
data class SnackbarRequest(
    val message: UiText,
    val kind: SnackbarKind = SnackbarKind.Result,
    val action: SnackbarAction? = null,
)

/**
 * The window's snackbars (components.md §17): one host for every screen, so a snackbar raised
 * by a screen that closes (delete in the editor) stays visible on the one that follows. Actions
 * are performed through [onAction], which is application-scoped, never through a ViewModel that
 * may already be gone.
 */
@Stable
class AppSnackbars internal constructor(
    val controller: SnackbarController,
    private val resources: Resources,
    private val onAction: (SnackbarAction) -> Unit,
) {
    private var shown: SnackbarRequest? = null

    /** @return as [SnackbarController.show]. */
    fun show(request: SnackbarRequest): Job {
        shown = request
        val action = request.action
        return controller.show(
            message = request.message.resolve(resources),
            actionLabel = action?.let { resources.getString(it.label) },
            kind = request.kind,
            onAction = action?.let { { onAction(it) } },
        )
    }

    suspend fun awaitQuiet() = controller.awaitQuiet()

    /** Removes the current snackbar if it is a [kind]: a progress note without a result, a tip whose screen has gone. */
    fun dismiss(kind: SnackbarKind) {
        if (shown?.kind != kind) return
        shown = null
        controller.dismiss()
    }

    /** Ctrl+Z with list focus: undoes the deletion whose `Undo` snackbar is showing. */
    fun undoIfShowing(): Boolean {
        val data = controller.hostState.currentSnackbarData ?: return false
        if (shown?.action !is SnackbarAction.Undo || data.visuals.actionLabel == null) return false
        data.performAction()
        return true
    }
}

@Composable
fun rememberAppSnackbars(controller: SnackbarController, onAction: (SnackbarAction) -> Unit): AppSnackbars {
    val resources = LocalResources.current
    return remember(controller, resources, onAction) { AppSnackbars(controller, resources, onAction) }
}

/** The window's [AppSnackbars]; provided by the app shell. */
val LocalAppSnackbars = staticCompositionLocalOf<AppSnackbars> { error("AppSnackbars are provided by the app shell") }
