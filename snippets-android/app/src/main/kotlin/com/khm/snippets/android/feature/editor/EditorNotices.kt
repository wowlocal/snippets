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
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * What the banners of an editor say, until somebody has had the time to read it: the editor may be
 * left before its last save or right after it, and so may the app. Kept in the settings until a
 * snackbar has told it, also in a later run. Main thread.
 *
 * The settings do not say which snippet a notice is about, and hold [EditorNotice.SecureEditDropped]
 * once for all of them. During the run each snippet's counts for itself: one that was read leaves the
 * others to be told, and only the last one takes it out of the settings.
 */
class EditorNotices(private val settings: AppSettings, private val library: LibraryRepository, private val scope: CoroutineScope) {
    /**
     * Raised in this run and not read yet.
     *
     * @param snippet the one it is about. Null for what an earlier run left in the settings.
     * @param isHeld the snippet's editor is open and shows it when the user comes back to it.
     */
    private data class Raised(val notice: EditorNotice, val snippet: UUID?, val isHeld: Boolean)

    private val raised = MutableStateFlow(emptyList<Raised>())

    /**
     * @param isHeld the editor will show it itself, unless it is left before that: see [release].
     * @param snippet the one it is about.
     */
    fun raise(notice: EditorNotice, isHeld: Boolean, snippet: UUID? = null) {
        val isLeftOver = notice in settings.editorNotices.value && raised.value.none { it.notice == notice }
        raised.update { all ->
            all.filterNot { it.notice == notice && it.snippet == snippet } +
                listOfNotNull(Raised(notice, null, isHeld = false).takeIf { isLeftOver && snippet != null }) +
                Raised(notice, snippet, isHeld)
        }
        scope.launch { settings.addEditorNotice(notice) }
    }

    /** What nobody has read yet about [snippet]. Its editor holds it and shows it from now on. */
    fun adopt(snippet: UUID): List<EditorNotice> {
        fun isAdopted(it: Raised) =
            it.snippet == snippet && it.notice is EditorNotice.KeptAsOrdinary && library.snapshot.value.entry(it.notice.copyId)?.isSecure == false
        return raised.updateAndGet { all -> all.map { if (isAdopted(it)) it.copy(isHeld = true) else it } }.filter(::isAdopted).map { it.notice }
    }

    /** The editor of [snippet] has gone: what it had to say is told elsewhere. */
    fun release(snippet: UUID) = raised.update { all -> all.map { if (it.snippet == snippet) it.copy(isHeld = false) else it } }

    /**
     * The user has read it.
     *
     * @param snippet whose banner said it. Null for a snackbar, which tells one that no editor holds.
     */
    fun seen(notice: EditorNotice, snippet: UUID? = null): Job = scope.launch { forget(notice, snippet) }

    /** Released last: until it has been removed it must not look like one to tell. */
    private suspend fun forget(notice: EditorNotice, snippet: UUID?) {
        val same = raised.value.filter { it.notice == notice }
        val read = if (snippet != null) same.firstOrNull { it.snippet == snippet } else same.firstOrNull { !it.isHeld } ?: same.firstOrNull()
        if (same.all { it === read }) settings.removeEditorNotice(notice)
        if (read != null) raised.update { it - read }
    }

    /** Waits for one to tell. A copy that has been deleted or made secure since needs no word any more. */
    suspend fun next(): EditorNotice {
        while (true) {
            val (notice, snapshot) = combine(settings.editorNotices, raised, library.snapshot) { notices, raised, snapshot ->
                notices.firstOrNull { notice ->
                    val same = raised.filter { it.notice == notice }
                    (same.isEmpty() || same.any { !it.isHeld }) && canBeJudged(notice, snapshot)
                }?.let { it to snapshot }
            }.filterNotNull().first()
            if (notice !is EditorNotice.KeptAsOrdinary || snapshot.entry(notice.copyId)?.isSecure == false) return notice
            forget(notice, null)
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
