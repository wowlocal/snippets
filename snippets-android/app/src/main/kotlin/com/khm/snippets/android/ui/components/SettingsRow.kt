package com.khm.snippets.android.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.delay

/** What a settings row is (components.md §12). Switch rows are [SettingsSwitchRow]. */
enum class SettingsRowKind {
    /** Opens a screen, sheet or dialog. */
    Navigation,

    /** Shows a live value or status; not clickable. */
    Value,

    /** Runs at once (`Sync Now`, `Lock Now`); headline in `primary`. */
    Action,

    /** A recovery action: `warning` headline and a leading warning icon. */
    Attention,

    /** Always opens a confirmation: `error` headline and icon. */
    Destructive,

    /** Unavailable: M3 disabled headline; the detail says why, at full opacity. */
    Disabled,

    /** Opens the browser: `primary` headline and a trailing `open_in_new`. */
    Link,
}

/**
 * A settings row (components.md §12): leading icon, headline, live supporting text. No chevrons.
 *
 * Test tags are `settings.row.<key>` with `.title` and `.detail`.
 *
 * @param detail The live state; it updates in place and wraps freely.
 * @param detailIsError Draws the detail in `error` with a leading error icon.
 * @param working An action row shows a 16 dp spinner and ignores taps while it runs.
 * @param highlighted Turning true flashes the container in `primaryContainer` (a settings
 *   search result): held 400 ms, faded over 300 ms.
 * @param tag For rows outside the Settings panes, which have an area of their own.
 * @param startInset How far the caller has inset the row from the pane's edges (a selected row).
 */
@Composable
fun SettingsRow(
    key: String,
    title: String,
    modifier: Modifier = Modifier,
    kind: SettingsRowKind = SettingsRowKind.Navigation,
    icon: SnippetsIcon? = null,
    detail: String? = null,
    detailIsError: Boolean = false,
    working: Boolean = false,
    highlighted: Boolean = false,
    startInset: Dp = 0.dp,
    tag: String = TestTags.settingsRow(key),
    onClick: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val warning = SnippetsTheme.colors.warning
    val headlineColor = when (kind) {
        SettingsRowKind.Navigation, SettingsRowKind.Value -> colors.onSurface
        SettingsRowKind.Action, SettingsRowKind.Link -> colors.primary
        SettingsRowKind.Attention -> warning
        SettingsRowKind.Destructive -> colors.error
        SettingsRowKind.Disabled -> colors.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    }
    val iconTint = when (kind) {
        SettingsRowKind.Attention -> warning
        SettingsRowKind.Destructive -> colors.error
        SettingsRowKind.Disabled -> colors.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
        else -> colors.onSurfaceVariant
    }
    val leadingIcon = if (kind == SettingsRowKind.Attention) SnippetsIcon.Warning else icon
    val clickable = kind != SettingsRowKind.Value && kind != SettingsRowKind.Disabled && !working

    ListItem(
        headlineContent = {
            Text(text = title, modifier = Modifier.testTag(tag + TestTags.Settings.TITLE), color = headlineColor)
        },
        modifier = modifier
            .settingsFlash(highlighted)
            // A selected row is inset from the pane's edges; its content keeps its place.
            .layoutInset(startInset)
            .then(if (clickable) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .testTag(tag),
        supportingContent = detail?.let {
            {
                Row(verticalAlignment = Alignment.Top) {
                    if (detailIsError) {
                        Glyph(SnippetsIcon.Error, contentDescription = null, tint = colors.error, size = Dimens.iconStatus)
                        Spacer(Modifier.width(Spacing.xs))
                    }
                    Text(
                        text = it,
                        modifier = Modifier.testTag(tag + TestTags.Settings.DETAIL),
                        color = if (detailIsError) colors.error else colors.onSurfaceVariant,
                    )
                }
            }
        },
        leadingContent = leadingIcon?.let { { Glyph(it, contentDescription = null, tint = iconTint) } },
        trailingContent = when {
            working -> {
                { CircularProgressIndicator(modifier = Modifier.size(Dimens.spinnerSmall), strokeWidth = Dimens.spinnerStroke) }
            }
            kind == SettingsRowKind.Link -> {
                { Glyph(SnippetsIcon.OpenInNew, contentDescription = null, tint = colors.primary, size = Dimens.iconSmall) }
            }
            else -> null
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

/** The flash of a search result: `primaryContainer`, held 400 ms, faded over 300 ms (components.md §12). */
@Composable
fun Modifier.settingsFlash(highlighted: Boolean): Modifier {
    val highlight = remember { Animatable(0f) }
    LaunchedEffect(highlighted) {
        if (highlighted) {
            highlight.snapTo(1f)
            delay(Motion.HIGHLIGHT_HOLD.toLong())
            highlight.animateTo(0f, tween(Motion.HIGHLIGHT_FADE, easing = Motion.EasingStandard))
        } else {
            highlight.snapTo(0f)
        }
    }
    return background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = highlight.value))
}

/** Lets the row reach [inset] beyond its container on both sides, so its text does not move. */
private fun Modifier.layoutInset(inset: Dp): Modifier = if (inset == 0.dp) {
    this
} else {
    layout { measurable, constraints ->
        val extra = inset.roundToPx()
        val placeable = measurable.measure(
            constraints.copy(minWidth = constraints.maxWidth + 2 * extra, maxWidth = constraints.maxWidth + 2 * extra),
        )
        layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
    }
}

/**
 * A settings row with a switch; the whole row toggles. Test tags are `settings.row.<key>` with
 * `.title`, `.detail` and `.switch`.
 */
@Composable
fun SettingsSwitchRow(
    key: String,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    icon: SnippetsIcon? = null,
    detail: String? = null,
    enabled: Boolean = true,
    highlighted: Boolean = false,
) {
    SwitchRow(
        title = title,
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier.settingsFlash(highlighted),
        tag = TestTags.settingsRow(key),
        supportingText = detail,
        enabled = enabled,
        icon = icon,
    )
}
