package com.khm.snippets.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import com.khm.snippets.android.R
import com.khm.snippets.android.ui.model.TextHighlight
import com.khm.snippets.android.ui.model.highlightedString
import com.khm.snippets.android.ui.model.shiftHighlights
import com.khm.snippets.android.ui.theme.SnippetsRowStyles

/**
 * A keyword drawn as `\keyword` (components.md §2): quiet text in line with the preview after it.
 * Not a chip and not clickable; its semantics belong to the row that shows it.
 *
 * @param keyword Without the backslash, which is display only.
 * @param highlights Search matches inside [keyword].
 */
@Composable
fun KeywordToken(
    keyword: String,
    modifier: Modifier = Modifier,
    highlights: List<TextHighlight> = emptyList(),
) {
    val colors = MaterialTheme.colorScheme
    val display = stringResource(R.string.keyword_token, keyword)
    val highlightBackground = colors.tertiaryContainer
    val highlightForeground = colors.onTertiaryContainer
    val text = remember(display, keyword, highlights, highlightBackground, highlightForeground) {
        val prefixLength = (display.length - keyword.length).coerceAtLeast(0)
        highlightedString(
            text = display,
            ranges = shiftHighlights(highlights, prefixLength),
            background = highlightBackground,
            foreground = highlightForeground,
        )
    }
    Text(
        text = text,
        modifier = modifier,
        color = colors.onSurfaceVariant,
        style = SnippetsRowStyles.preview,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}
