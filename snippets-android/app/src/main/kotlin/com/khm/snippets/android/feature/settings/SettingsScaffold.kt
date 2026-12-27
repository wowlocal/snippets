package com.khm.snippets.android.feature.settings

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.nav.WidthClass
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.SnippetsIconButton
import com.khm.snippets.android.ui.components.SnippetsSnackbarHost
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay

/**
 * The row a search result points at. Lives as long as the navigation host: the pane that owns
 * the row picks it up when it appears, flashes the row and clears it.
 */
@Stable
class SettingsHighlight {
    var target by mutableStateOf<Pair<SettingsPane, SettingsRowTarget>?>(null)
}

/**
 * The key of the row [pane] has to flash now, or null (screens-settings-data.md §2).
 *
 * @param visibleKeys The rows that are shown; a target that is not among them falls back.
 */
@Composable
fun rememberFlashedRow(highlight: SettingsHighlight, pane: SettingsPane, visibleKeys: Set<String>): String? {
    var flashed by remember { mutableStateOf<String?>(null) }
    val target = highlight.target?.takeIf { it.first == pane }?.second
    LaunchedEffect(target) {
        if (target == null) return@LaunchedEffect
        // The rows must be laid out before one can be scrolled to.
        awaitFrame()
        flashed = target.rowKey.takeIf(visibleKeys::contains) ?: target.fallbackKey
        delay((Motion.HIGHLIGHT_HOLD + Motion.HIGHLIGHT_FADE).toLong())
        flashed = null
        highlight.target = null
    }
    return flashed
}

/** Places a row and scrolls it into view when it is the one to flash. */
@Composable
fun FlashableRow(key: String, flashedKey: String?, content: @Composable (highlighted: Boolean) -> Unit) {
    val requester = remember { BringIntoViewRequester() }
    val highlighted = key == flashedKey
    LaunchedEffect(highlighted) { if (highlighted) requester.bringIntoView() }
    Box(modifier = Modifier.bringIntoViewRequester(requester)) { content(highlighted) }
}

/**
 * A pane of Settings: top bar, content column of at most 640 dp, snackbars. In two panes only a
 * pane pushed inside the detail pane has an Up arrow, and the list pane hosts the snackbars.
 *
 * @param backBlockedReason Why the pane cannot be left now; the Up arrow is disabled and says so.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsPaneScaffold(
    title: String,
    screenTag: String,
    layout: WindowLayout,
    onBack: () -> Unit,
    nested: Boolean = false,
    backBlockedReason: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val snackbars = LocalAppSnackbars.current
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .semantics { paneTitle = title }
            .testTag(screenTag),
        topBar = {
            TopAppBar(
                title = { BarTitle(title) },
                modifier = Modifier.lineWhenScrolled(scroll),
                navigationIcon = { if (nested || !layout.isTwoPane) UpButton(onBack, backBlockedReason) },
                colors = settingsBarColors(),
            )
        },
        snackbarHost = {
            if (!layout.isTwoPane) {
                Box(modifier = Modifier.imePadding()) {
                    SnippetsSnackbarHost(snackbars.controller.hostState, compact = layout.widthClass == WidthClass.Compact)
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing.exclude(WindowInsets.ime),
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                // The viewport ends at the bar and at the keyboard: what is scrolled into view is then seen.
                .padding(top = padding.calculateTopPadding())
                .imePadding()
                .verticalScroll(scroll)
                .padding(
                    start = padding.calculateStartPadding(LocalLayoutDirection.current),
                    end = padding.calculateEndPadding(LocalLayoutDirection.current),
                    bottom = padding.calculateBottomPadding(),
                ),
            // In a detail pane the rows start under the pane's title.
            contentAlignment = if (layout.isTwoPane) Alignment.TopStart else Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = Dimens.contentMaxWidthMedium)
                    .fillMaxWidth()
                    .padding(horizontal = if (layout.isTwoPane || layout.widthClass == WidthClass.Compact) Spacing.none else Spacing.s)
                    .padding(bottom = Dimens.listBottomPadding),
                verticalArrangement = Arrangement.Top,
                content = content,
            )
        }
    }
}

@Composable
internal fun UpButton(onBack: () -> Unit, blockedReason: String? = null) {
    SnippetsIconButton(
        icon = SnippetsIcon.ArrowBack,
        contentDescription = stringResource(R.string.action_back),
        onClick = onBack,
        tag = TestTags.TOPBAR_BACK,
        enabled = blockedReason == null,
        stateDescription = blockedReason,
    )
}

@Composable
internal fun BarTitle(title: String) = Text(
    text = title,
    modifier = Modifier
        .testTag(TestTags.TOPBAR_TITLE)
        .semantics { heading() },
    style = SnippetsPageStyles.title,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun settingsBarColors() = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)

/** The bar keeps its colour; a hairline under it says that something has gone under it. */
@Composable
internal fun Modifier.lineWhenScrolled(scroll: ScrollState): Modifier {
    val color = MaterialTheme.colorScheme.outlineVariant
    return drawWithContent {
        drawContent()
        if (scroll.value > 0) {
            val line = Dimens.borderThin.toPx()
            drawRect(color, Offset(0f, size.height - line), Size(size.width, line))
        }
    }
}
