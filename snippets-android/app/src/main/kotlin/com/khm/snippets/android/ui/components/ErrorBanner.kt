package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing

/** A failure that stays until it is over (screens-library-editor.md §6.7): pinned under the top area, announced at once. */
@Composable
fun ErrorBanner(message: String, tag: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Banner(message, tag, SnippetsIcon.Error, colors.error, colors.errorContainer, colors.onErrorContainer, modifier)
}

/** Something the user has to know that is no failure: in the place of [ErrorBanner], in the colours of a warning. */
@Composable
fun WarningBanner(message: String, tag: String, modifier: Modifier = Modifier) {
    val colors = SnippetsTheme.colors
    Banner(message, tag, SnippetsIcon.Warning, colors.onWarningContainer, colors.warningContainer, colors.onWarningContainer, modifier)
}

@Composable
private fun Banner(message: String, tag: String, icon: SnippetsIcon, tint: Color, container: Color, content: Color, modifier: Modifier) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag(tag)
            // One stop for a screen reader, which reads the text where the live region is.
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Assertive },
        color = container,
        contentColor = content,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Dimens.marginCompact, vertical = Spacing.m),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Glyph(icon, contentDescription = null, tint = tint)
            Spacer(Modifier.width(Spacing.m))
            Text(text = message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
