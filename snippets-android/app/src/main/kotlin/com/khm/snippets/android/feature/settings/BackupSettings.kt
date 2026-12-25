package com.khm.snippets.android.feature.settings

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing

/** SET-BACKUP (screens-settings-data.md §7). Each row starts the flow of the library's More menu, in place. */
@Composable
fun BackupSettingsScreen(layout: WindowLayout, highlight: SettingsHighlight, onStart: (TransferRequest) -> Unit, onBack: () -> Unit) {
    val flashed = rememberFlashedRow(highlight, SettingsPane.Backup, setOf(SettingsRows.IMPORT, SettingsRows.EXPORT, SettingsRows.ENCRYPTED_BACKUP))

    @Composable
    fun Row(key: String, title: Int, detail: Int, icon: SnippetsIcon, request: TransferRequest) = FlashableRow(key, flashed) { highlighted ->
        SettingsRow(key, stringResource(title), icon = icon, detail = stringResource(detail), highlighted = highlighted, onClick = { onStart(request) })
    }

    SettingsPaneScaffold(stringResource(R.string.settings_backup), SettingsTags.BACKUP, layout, onBack) {
        Row(SettingsRows.IMPORT, R.string.backup_import, R.string.backup_import_detail, SnippetsIcon.FileOpen, TransferRequest.Import)
        Row(SettingsRows.EXPORT, R.string.backup_export, R.string.backup_export_detail, SnippetsIcon.FileSave, TransferRequest.ExportForSharing)
        Row(
            SettingsRows.ENCRYPTED_BACKUP, R.string.backup_encrypted, R.string.backup_encrypted_detail,
            SnippetsIcon.EnhancedEncryption, TransferRequest.EncryptedBackup,
        )
        Text(
            text = stringResource(R.string.backup_footer),
            modifier = Modifier
                .padding(horizontal = Dimens.marginCompact, vertical = Spacing.l)
                .testTag(SettingsTags.BACKUP_FOOTER),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
