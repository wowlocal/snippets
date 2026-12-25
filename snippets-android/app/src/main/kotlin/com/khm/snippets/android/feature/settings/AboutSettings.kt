package com.khm.snippets.android.feature.settings

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.AppInfo
import com.khm.snippets.android.platform.openWebPage
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.settingsFlash
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.withContext

private const val PROJECT_URL = "https://github.com/wowlocal/snippets"
private const val LICENSE_URL = "https://github.com/wowlocal/snippets/blob/main/LICENSE"

@Composable
fun AboutSettingsDestination(
    container: AppContainer,
    layout: WindowLayout,
    highlight: SettingsHighlight,
    onOpenNotices: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val snackbars = LocalAppSnackbars.current
    val versionLine = stringResource(R.string.about_version_copy, container.app.versionName, container.app.versionCode, container.app.androidVersion)
    AboutSettingsScreen(
        app = container.app,
        layout = layout,
        highlight = highlight,
        onCopyVersion = {
            container.clipboard.copyOrdinary(versionLine)
            if (!container.clipboard.showsSystemCopyConfirmation) snackbars.show(SnackbarRequest(uiText(R.string.about_version_copied)))
        },
        onOpenProject = { context.openWebPage(PROJECT_URL) },
        onOpenLicense = { context.openWebPage(LICENSE_URL) },
        onOpenNotices = onOpenNotices,
        onBack = onBack,
    )
}

/** SET-ABOUT (screens-settings-data.md §14). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AboutSettingsScreen(
    app: AppInfo,
    layout: WindowLayout,
    highlight: SettingsHighlight,
    onCopyVersion: () -> Unit,
    onOpenProject: () -> Unit,
    onOpenLicense: () -> Unit,
    onOpenNotices: () -> Unit,
    onBack: () -> Unit,
) {
    val rows = setOf(SettingsRows.VERSION, SettingsRows.GITHUB, SettingsRows.LICENSE, SettingsRows.NOTICES)
    val flashed = rememberFlashedRow(highlight, SettingsPane.About, rows)
    SettingsPaneScaffold(stringResource(R.string.settings_about), SettingsTags.ABOUT, layout, onBack) {
        FlashableRow(SettingsRows.VERSION, flashed) { highlighted ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .settingsFlash(highlighted)
                    .padding(vertical = Spacing.l),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AppIcon()
                Text(
                    text = stringResource(R.string.app_name),
                    modifier = Modifier
                        .padding(top = Spacing.m)
                        .testTag(SettingsTags.ABOUT_NAME),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = stringResource(R.string.about_version, app.versionName, app.versionCode),
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .combinedClickable(
                            onLongClickLabel = stringResource(R.string.about_version_copy_label),
                            onLongClick = onCopyVersion,
                            onClick = {},
                        )
                        .padding(horizontal = Spacing.m, vertical = Spacing.m)
                        .testTag(SettingsTags.ABOUT_VERSION),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        FlashableRow(SettingsRows.GITHUB, flashed) { highlighted ->
            SettingsRow(
                SettingsRows.GITHUB, stringResource(R.string.about_github), kind = SettingsRowKind.Link,
                detail = stringResource(R.string.about_github_detail), highlighted = highlighted, onClick = onOpenProject,
            )
        }
        FlashableRow(SettingsRows.LICENSE, flashed) { highlighted ->
            SettingsRow(
                SettingsRows.LICENSE, stringResource(R.string.about_license), kind = SettingsRowKind.Link,
                detail = stringResource(R.string.about_license_detail), highlighted = highlighted, onClick = onOpenLicense,
            )
        }
        FlashableRow(SettingsRows.NOTICES, flashed) { highlighted ->
            SettingsRow(
                SettingsRows.NOTICES, stringResource(R.string.about_notices),
                detail = stringResource(R.string.about_notices_detail), highlighted = highlighted, onClick = onOpenNotices,
            )
        }
    }
}

/** The launcher icon as the launcher draws it, in this device's icon shape. */
@Composable
private fun AppIcon() {
    val context = LocalContext.current
    val size = with(LocalDensity.current) { Dimens.aboutIcon.roundToPx() }
    val icon = remember(context, size) { ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.toBitmap(size, size)?.asImageBitmap() } ?: return
    Image(
        bitmap = icon,
        contentDescription = null,
        modifier = Modifier
            .size(Dimens.aboutIcon)
            .testTag(SettingsTags.ABOUT_ICON),
    )
}

/** `settings/about/notices`: each component expands to its licence text. */
@Composable
fun NoticesDestination(container: AppContainer, layout: WindowLayout, onBack: () -> Unit) {
    SettingsPaneScaffold(stringResource(R.string.about_notices), SettingsTags.NOTICES, layout, onBack, nested = true) {
        for (notice in OpenSourceNotices) NoticeItem(notice, container)
    }
}

@Composable
private fun NoticeItem(notice: OpenSourceNotice, container: AppContainer) {
    var expanded by rememberSaveable(notice.id) { mutableStateOf(false) }
    val state = stringResource(if (expanded) R.string.notices_expanded else R.string.notices_collapsed)
    ListItem(
        headlineContent = { Text(notice.name) },
        modifier = Modifier
            .clickable(role = Role.Button) { expanded = !expanded }
            .semantics { stateDescription = state }
            .testTag(SettingsTags.notice(notice.id)),
        supportingContent = { Text(stringResource(R.string.notices_license, notice.license.shortName, notice.copyright)) },
        trailingContent = {
            Glyph(
                if (expanded) SnippetsIcon.ExpandLess else SnippetsIcon.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
    AnimatedVisibility(visible = expanded) {
        val resources = LocalResources.current
        val text by produceState("", notice) {
            value = withContext(container.dispatchers.io) { resources.openRawResource(notice.license.textRes).bufferedReader().use { it.readText() } }
        }
        Text(
            text = text,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
