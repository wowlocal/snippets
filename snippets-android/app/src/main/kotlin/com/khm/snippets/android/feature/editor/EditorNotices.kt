package com.khm.snippets.android.feature.editor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalWindowInfo
import com.khm.snippets.android.R
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.LibrarySnapshot
import com.khm.snippets.android.feature.shared.AppSnackbars
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * What the banners of an editor say, until somebody has had the time to read it: the editor may be
 * left before its last save or right after it, and so may the app. Kept in the settings until a snackbar has told it, also in a later
 * run. Main thread.
 */
class EditorNotices(private val settings: AppSettings, private val library: LibraryRepository, private val scope: CoroutineScope) {
    /** Their editor is still open and shows them when the user comes back to it. */
    private val held = MutableStateFlow(emptySet<EditorNotice>())

    /** Which snippet an ordinary copy was typed for. In memory only, for the next editor: see [adopt]. */
    private val typedFor = HashMap<EditorNotice, UUID>()

    /**
     * @param isHeld the editor will show it itself, unless it is left before that: see [release].
     * @param snippet the one it is about.
     */
    fun raise(notice: EditorNotice, isHeld: Boolean, snippet: UUID? = null) {
        if (snippet != null && notice is EditorNotice.KeptAsOrdinary) typedFor[notice] = snippet
        held.update { if (isHeld) it + notice else it - notice }
        scope.launch { settings.addEditorNotice(notice) }
    }

    /** What nobody has read yet about [snippet]. Its editor holds it and shows it from now on. */
    fun adopt(snippet: UUID): List<EditorNotice> = typedFor.filterValues { it == snippet }.keys
        .filter { it is EditorNotice.KeptAsOrdinary && library.snapshot.value.entry(it.copyId)?.isSecure == false }
        .also { notices -> held.update { it + notices } }

    fun release(notices: Collection<EditorNotice>) = held.update { it - notices.toSet() }

    /** The user has read it, on the banner or the snackbar. */
    fun seen(notice: EditorNotice): Job = scope.launch { forget(notice) }

    /** Released last: until it has been removed it must not look like one to tell. */
    private suspend fun forget(notice: EditorNotice) {
        typedFor -= notice
        settings.removeEditorNotice(notice)
        release(listOf(notice))
    }

    /** Waits for one to tell. A copy that has been deleted or made secure since needs no word any more. */
    suspend fun next(): EditorNotice {
        while (true) {
            val (notice, snapshot) = combine(settings.editorNotices, held, library.snapshot) { notices, held, snapshot ->
                notices.firstOrNull { it !in held && canBeJudged(it, snapshot) }?.let { it to snapshot }
            }.filterNotNull().first()
            if (notice !is EditorNotice.KeptAsOrdinary || snapshot.entry(notice.copyId)?.isSecure == false) return notice
            forget(notice)
        }
    }

    private fun canBeJudged(notice: EditorNotice, snapshot: LibrarySnapshot) =
        notice !is EditorNotice.KeptAsOrdinary || snapshot.availability == LibraryAvailability.Ready
}

/**
 * Tells what [EditorNotices] keeps, as a snackbar on whatever screen is open. Only while the window
 * has the focus: under a dialog, a system prompt or a secret screen nobody would read it. One that
 * another snackbar or a lost focus cut short is told again.
 */
@Composable
fun EditorNoticeHost(notices: EditorNotices) {
    val snackbars = LocalAppSnackbars.current
    val isFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(notices, snackbars, isFocused) {
        while (isFocused) {
            snackbars.awaitQuiet()
            val notice = notices.next()
            // Something may have come up during the wait.
            snackbars.awaitQuiet()
            if (snackbars.tell(notice)) notices.seen(notice).join()
        }
    }
}

/** @return whether it stayed for its whole time, or its action was taken. */
private suspend fun AppSnackbars.tell(notice: EditorNotice): Boolean {
    val showing = show(
        when (notice) {
            is EditorNotice.KeptAsOrdinary -> SnackbarRequest(uiText(R.string.snackbar_kept_as_ordinary), action = SnackbarAction.OpenCopy(notice.copyId))
            EditorNotice.SecureEditDropped -> SnackbarRequest(uiText(R.string.editor_secure_edit_dropped))
        },
    )
    try {
        showing.join()
    } finally {
        showing.cancel()
    }
    return !showing.isCancelled
}
