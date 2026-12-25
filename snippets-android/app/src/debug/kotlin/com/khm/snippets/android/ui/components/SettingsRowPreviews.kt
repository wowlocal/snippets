package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.icons.SnippetsIcon

@Preview(name = "Settings rows, light", widthDp = 375)
@Composable
private fun SettingsRowPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { SettingsRowPreviewContent() }

@Preview(name = "Settings rows, dark", widthDp = 375)
@Composable
private fun SettingsRowPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { SettingsRowPreviewContent() }

@Composable
private fun SettingsRowPreviewContent() {
    Column {
        SettingsRow(key = "sync", title = "Sync", icon = SnippetsIcon.Sync, detail = "On. Last synced at 9:04 PM.")
        SettingsRow(key = "lock-now", title = "Lock Now", kind = SettingsRowKind.Action, working = true)
        SettingsRow(key = "repair", title = "Repair Sync", kind = SettingsRowKind.Attention, detail = "Rebuilds the sync state on this device.")
        SettingsRow(key = "remove-vault", title = "Remove Secure Snippets from This Device", kind = SettingsRowKind.Destructive, icon = SnippetsIcon.Delete)
        SettingsRow(key = "provider", title = "Sync Provider", kind = SettingsRowKind.Disabled, detail = "Turn off Sync This Library first.")
        SettingsRow(key = "github", title = "Snippets on GitHub", kind = SettingsRowKind.Link, icon = SnippetsIcon.Info)
        SettingsSwitchRow(key = "sync-library", title = "Sync This Library", checked = true, onCheckedChange = {})
    }
}
