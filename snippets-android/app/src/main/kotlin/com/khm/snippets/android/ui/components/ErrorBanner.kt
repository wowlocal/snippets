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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.delay

/** A failure that stays until it is over (screens-library-editor.md §6.7): pinned under the top area, announced at once. */
@Composable
fun ErrorBanner(message: String, tag: String, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Banner(message, tag, SnippetsIcon.Error, colors.error, colors.errorContainer, colors.onErrorContainer, isAnnounced = true, modifier)
}

/**
 * Something the user has to know that is no failure: in the place of [ErrorBanner], in the colours
 * of a warning. It comes together with other content, which can take the focused field away.
 * TalkBack then goes to another element and reads that, which cut the banner short after its first
 * syllable; so it is announced a moment later.
 */
@Composable
fun WarningBanner(message: String, tag: String, modifier: Modifier = Modifier) {
    val colors = SnippetsTheme.colors
    var isAnnounced by remember(message) { mutableStateOf(false) }
    LaunchedEffect(message) {
        delay(FOCUS_SETTLES_MILLIS)
        isAnnounced = true
    }
    Banner(message, tag, SnippetsIcon.Warning, colors.onWarningContainer, colors.warningContainer, colors.onWarningContainer, isAnnounced, modifier)
}

private const val FOCUS_SETTLES_MILLIS = 1_000L

@Composable
private fun Banner(
    message: String,
    tag: String,
    icon: SnippetsIcon,
    tint: Color,
    container: Color,
    content: Color,
    isAnnounced: Boolean,
    modifier: Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            // One stop for a screen reader, which reads the text where the live region is, and once.
            .clearAndSetSemantics {
                testTag = tag
                text = AnnotatedString(message)
                if (isAnnounced) {
                    liveRegion = LiveRegionMode.Assertive
                    // The change that makes a banner speak which has been there without it.
                    contentDescription = message
                }
            },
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
