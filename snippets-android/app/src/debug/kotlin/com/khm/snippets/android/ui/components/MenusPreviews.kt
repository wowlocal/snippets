package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.icons.SnippetsIcon

@Preview(name = "Menu items, light")
@Composable
private fun MenuItemsPreviewLight() = PreviewSurface(darkTheme = false) { MenuItemsPreviewContent() }

@Preview(name = "Menu items, dark")
@Composable
private fun MenuItemsPreviewDark() = PreviewSurface(darkTheme = true) { MenuItemsPreviewContent() }

@Composable
private fun MenuItemsPreviewContent() {
    Column {
        SnippetsMenuItem("Pin", SnippetsIcon.PushPin, action = "pin", onClick = {})
        SnippetsMenuItem("Duplicate", SnippetsIcon.FileCopy, action = "duplicate", onClick = {})
        SnippetsMenuDivider()
        SnippetsMenuItem("Delete", SnippetsIcon.Delete, action = "delete", onClick = {}, destructive = true)
    }
}
