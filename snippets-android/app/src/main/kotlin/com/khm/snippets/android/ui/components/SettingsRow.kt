package com.khm.snippets.android.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.delay

/** What a settings row is (components.md §12). Switch rows are [SettingsSwitchRow]. */
enum class SettingsRowKind {
    /** Opens a screen, sheet or dialog, or does something that is not the point of the page. */
    Navigation,

    /** Shows a live value or status; not clickable. */
    Value,

    /** The main action of the page (`Sync Now`, `Lock Now`); name in `primary`. At most one per page. */
    Action,

    /** A recovery action: name in `warning` and a leading warning icon. */
    Attention,

    /** Always opens a confirmation: name and icon in `error`. */
    Destructive,

    /** Unavailable: M3 disabled name; the detail says why, at full opacity. */
    Disabled,

    /** Opens the browser: a trailing `open_in_new`. */
    Link,
}

/**
 * A settings row (components.md §12): name, live supporting text, and an icon where one tells the
 * row from its neighbours. No chevrons.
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
    val disabled = colors.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
    val clickable = kind != SettingsRowKind.Value && kind != SettingsRowKind.Disabled && !working

    PlainRow(
        title = title,
        modifier = modifier
            .settingsFlash(highlighted)
            // A selected row is inset from the pane's edges; its content keeps its place.
            .layoutInset(startInset)
            .then(if (clickable) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .testTag(tag),
        detail = detail,
        icon = if (kind == SettingsRowKind.Attention) SnippetsIcon.Warning else icon,
        tag = tag,
        titleColor = when (kind) {
            SettingsRowKind.Navigation, SettingsRowKind.Value, SettingsRowKind.Link -> colors.onSurface
            SettingsRowKind.Action -> colors.primary
            SettingsRowKind.Attention -> warning
            SettingsRowKind.Destructive -> colors.error
            SettingsRowKind.Disabled -> disabled
        },
        iconTint = when (kind) {
            SettingsRowKind.Attention -> warning
            SettingsRowKind.Destructive -> colors.error
            SettingsRowKind.Disabled -> disabled
            else -> colors.onSurfaceVariant
        },
        detailIsError = detailIsError,
        trailing = when {
            working -> {
                { CircularProgressIndicator(modifier = Modifier.size(Dimens.spinnerSmall), strokeWidth = Dimens.spinnerStroke) }
            }
            kind == SettingsRowKind.Link -> {
                { Glyph(SnippetsIcon.OpenInNew, contentDescription = null, tint = colors.onSurfaceVariant, size = Dimens.iconSmall) }
            }
            else -> null
        },
    )
}

/**
 * The look every row of a settings page and of a sheet shares: at least 64 dp, the name in 16 sp
 * and weight 500, what is under it in 14 sp. It has no behaviour; [modifier] brings that and the tag.
 *
 * @param tag Tags the two texts, `<tag>.title` and `<tag>.detail`.
 */
@Composable
fun PlainRow(
    title: String,
    modifier: Modifier = Modifier,
    detail: String? = null,
    icon: SnippetsIcon? = null,
    tag: String? = null,
    titleColor: Color = MaterialTheme.colorScheme.onSurface,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    detailIsError: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val besideText = besideText()
    Row(
        modifier = modifier
            .semantics(mergeDescendants = true) { }
            .fillMaxWidth()
            .heightIn(min = Dimens.settingsRowMinHeight)
            .padding(horizontal = Dimens.marginCompact, vertical = Dimens.settingsRowPaddingVertical),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Glyph(icon, contentDescription = null, modifier = Modifier.align(besideText), tint = iconTint, size = Dimens.settingsRowIcon)
            Spacer(Modifier.width(Dimens.settingsRowIconGap))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                modifier = if (tag != null) Modifier.testTag(tag + TestTags.Settings.TITLE) else Modifier,
                color = titleColor,
                style = SnippetsPageStyles.rowName,
            )
            if (detail != null) {
                Row(verticalAlignment = Alignment.Top) {
                    if (detailIsError) {
                        Glyph(
                            SnippetsIcon.Error, contentDescription = null, modifier = Modifier.padding(top = Spacing.xxs),
                            tint = colors.error, size = Dimens.iconStatus,
                        )
                        Spacer(Modifier.width(Spacing.xs))
                    }
                    Text(
                        text = detail,
                        modifier = if (tag != null) Modifier.testTag(tag + TestTags.Settings.DETAIL) else Modifier,
                        color = if (detailIsError) colors.error else colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(Spacing.l))
            Box(modifier = Modifier.align(besideText)) { trailing() }
        }
    }
}

/** In the middle of a row of two lines; beside the name when the text under it is longer. */
@Composable
private fun besideText(): Alignment.Vertical {
    val name = SnippetsPageStyles.rowName.lineHeight
    val detail = MaterialTheme.typography.bodyMedium.lineHeight
    return with(LocalDensity.current) {
        val nameHeight = name.roundToPx()
        // As much again as a rounding of either line can add.
        val twoLines = maxOf(nameHeight + detail.roundToPx(), (Dimens.settingsRowMinHeight - Dimens.settingsRowPaddingVertical * 2).roundToPx()) + 2
        Alignment.Vertical { size, space -> (((if (space > twoLines) nameHeight else space) - size) / 2).coerceAtLeast(0) }
    }
}

/** A quiet line under rows or a field that explains them. */
@Composable
fun Footnote(text: String, modifier: Modifier = Modifier) =
    Text(text = text, modifier = modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

/** The space between two groups of rows. There is no line and no heading: the rows say what they are. */
@Composable
fun SettingsGroupSpace() = Spacer(Modifier.height(Dimens.settingsGroupSpace))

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
    val tag = TestTags.settingsRow(key)
    PlainRow(
        title = title,
        modifier = modifier
            .settingsFlash(highlighted)
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange)
            .testTag(tag),
        detail = detail,
        icon = icon,
        tag = tag,
        titleColor = MaterialTheme.colorScheme.onSurface.let { if (enabled) it else it.copy(alpha = DISABLED_CONTENT_ALPHA) },
        trailing = {
            Switch(
                checked = checked,
                onCheckedChange = null,
                modifier = Modifier.clearAndSetSemantics { testTag = tag + TestTags.Settings.SWITCH },
                enabled = enabled,
            )
        },
    )
}
