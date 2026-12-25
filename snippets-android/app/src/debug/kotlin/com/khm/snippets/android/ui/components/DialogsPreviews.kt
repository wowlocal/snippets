package com.khm.snippets.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Confirm dialog, light")
@Composable
private fun ConfirmDialogPreviewLight() = PreviewSurface(darkTheme = false) { ConfirmDialogPreviewContent() }

@Preview(name = "Confirm dialog, dark")
@Composable
private fun ConfirmDialogPreviewDark() = PreviewSurface(darkTheme = true) { ConfirmDialogPreviewContent() }

@Composable
private fun ConfirmDialogPreviewContent() {
    ConfirmDialog(
        tag = "dialog.delete-secure",
        title = "Delete “Atlas API token”?",
        paragraphs = listOf(
            "This permanently removes the encrypted snippet from this device and, when sync is on, from your other devices.",
        ),
        dismissLabel = "Cancel",
        onDismiss = {},
        confirmLabel = "Delete",
        destructive = true,
    )
}
