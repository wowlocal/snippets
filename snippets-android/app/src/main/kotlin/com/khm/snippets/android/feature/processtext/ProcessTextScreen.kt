package com.khm.snippets.android.feature.processtext

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.requestFocusIfAttached
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.EmptyState
import com.khm.snippets.android.ui.components.SearchField
import com.khm.snippets.android.ui.components.SnippetRow
import com.khm.snippets.android.ui.components.SnippetsIconButton
import com.khm.snippets.android.ui.components.SnippetsSnackbarHost
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.SnippetRowLayout
import com.khm.snippets.android.ui.model.SnippetRowUi
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.android.awaitFrame

/** Test tags of Insert Snippet (screens-system.md §1.4). */
object ProcessTextTags {
    const val SCREEN = "process-text.screen"
    const val TITLE = "process-text.title"
    const val CLOSE = "process-text.close"
    const val SEARCH = "process-text.search"
    const val SEARCH_CLEAR = "process-text.search.clear"
    const val NOTE = "process-text.note"
    const val LIST = "process-text.list"

    /** `process-text.empty` and its parts. */
    const val AREA = "process-text"

    fun row(id: String): String = "process-text.row.$id"
}

/**
 * The surface around the picker: a bottom sheet of 90 % of the window, or a centred dialog of
 * 560 × 640 dp on expanded windows. Scrim, swipe-down, back and `X` all close it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProcessTextSurface(layout: WindowLayout, secure: Boolean, onClose: () -> Unit, content: @Composable () -> Unit) {
    val policy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    val title = stringResource(R.string.process_text_title)
    val root = Modifier
        .semantics {
            paneTitle = title
            testTagsAsResourceId = true
        }
        .testTag(ProcessTextTags.SCREEN)
    if (layout.isTwoPane) {
        // The window reaches under the keyboard, so the surface can end above it.
        val properties = DialogProperties(securePolicy = policy, usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
        Dialog(onDismissRequest = onClose, properties = properties) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(onClose) { detectTapGestures { onClose() } }
                    .safeDrawingPadding()
                    .padding(vertical = Spacing.s),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    modifier = root
                        .width(Dimens.pickerDialogWidth)
                        .height(Dimens.pickerDialogHeight)
                        // Taps beside a control stay inside; only the scrim closes.
                        .pointerInput(Unit) { detectTapGestures { } },
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Box(modifier = Modifier.padding(top = Spacing.s)) { content() }
                }
            }
        }
        return
    }
    val windowHeight = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() }
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = Dimens.sheetMaxWidth,
        containerColor = MaterialTheme.colorScheme.surface,
        properties = ModalBottomSheetProperties(securePolicy = policy),
    ) {
        // The handle above takes its own share of the 90 %.
        Box(modifier = root.fillMaxWidth().height(windowHeight * Dimens.pickerSheetHeightFraction - Dimens.sheetHandleHeight)) { content() }
    }
}

/**
 * The picker itself: title, search, the note for a read-only selection, and every entry of the
 * library in its usual order (screens-system.md §1.2).
 *
 * @param focusSearch Focus the field on open: only when there was no selection to search for.
 */
@Composable
fun ProcessTextScreen(
    state: ProcessTextUiState,
    query: String,
    isReadOnly: Boolean,
    focusSearch: Boolean,
    snackbars: SnackbarHostState,
    onQueryChange: (String) -> Unit,
    onChoose: (String) -> Unit,
    onClose: () -> Unit,
) {
    val searchFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(focusSearch) {
        if (!focusSearch) return@LaunchedEffect
        awaitFrame()
        searchFocus.requestFocusIfAttached()
        keyboard?.show()
    }
    Box(modifier = Modifier.fillMaxSize().imePadding()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = Dimens.marginCompact, end = Spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.process_text_title),
                    modifier = Modifier
                        .weight(1f)
                        .testTag(ProcessTextTags.TITLE)
                        .semantics { heading() },
                    style = MaterialTheme.typography.titleLarge,
                )
                SnippetsIconButton(
                    icon = SnippetsIcon.Close,
                    contentDescription = stringResource(R.string.action_close),
                    onClick = onClose,
                    tag = ProcessTextTags.CLOSE,
                )
            }
            SearchField(
                query = query,
                onQueryChange = onQueryChange,
                placeholder = stringResource(R.string.process_text_search),
                modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
                fieldTag = ProcessTextTags.SEARCH,
                clearTag = ProcessTextTags.SEARCH_CLEAR,
                focusRequester = searchFocus,
            )
            if (isReadOnly) ReadOnlyNote()
            when (state.content) {
                ProcessTextContent.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(Dimens.spinnerEmptyState), strokeWidth = Dimens.spinnerStroke)
                }
                ProcessTextContent.Rows -> PickerList(state.rows, isReadOnly, onChoose)
                ProcessTextContent.EmptyLibrary -> PickerMessage(R.string.process_text_empty, null)
                ProcessTextContent.NoMatch -> PickerMessage(R.string.library_no_results_title, R.string.library_no_results_message)
                ProcessTextContent.Unreadable -> PickerMessage(R.string.library_quarantined_title, R.string.process_text_quarantined)
            }
        }
        SnippetsSnackbarHost(snackbars, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding())
    }
}

@Composable
private fun ReadOnlyNote() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
            .testTag(ProcessTextTags.NOTE)
            .semantics(mergeDescendants = true) { },
    ) {
        Glyph(SnippetsIcon.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, size = Dimens.iconSmall)
        Spacer(Modifier.width(Spacing.s))
        Text(
            text = stringResource(R.string.process_text_read_only),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun PickerList(rows: List<SnippetRowUi>, isReadOnly: Boolean, onChoose: (String) -> Unit) {
    LazyColumn(modifier = Modifier.fillMaxSize().testTag(ProcessTextTags.LIST)) {
        itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
            SnippetRow(
                row = row,
                onClick = { onChoose(row.id) },
                onAction = {},
                layout = SnippetRowLayout.Picker,
                showDivider = index < rows.lastIndex,
                clickLabel = stringResource(
                    when {
                        row.isSecure && isReadOnly -> R.string.library_row_click_authenticate
                        row.isSecure -> R.string.process_text_click_authenticate
                        isReadOnly -> R.string.library_row_click_copy
                        else -> R.string.process_text_click_insert
                    },
                ),
                rowTag = ProcessTextTags.row(row.id),
            )
        }
        item { Spacer(Modifier.navigationBarsPadding().height(Dimens.listBottomPadding)) }
    }
}

@Composable
private fun PickerMessage(title: Int, message: Int?) {
    EmptyState(
        tagArea = ProcessTextTags.AREA,
        title = stringResource(title),
        message = message?.let { stringResource(it) }.orEmpty(),
        modifier = Modifier.fillMaxSize().widthIn(max = Dimens.sheetMaxWidth),
    )
}
