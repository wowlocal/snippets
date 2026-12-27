package com.khm.snippets.android.ui.components

import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Snackbar, light", widthDp = 375)
@Composable
private fun SnackbarPreviewLight() = PreviewSurface(darkTheme = false) { SnackbarPreviewContent() }

@Preview(name = "Snackbar, dark", widthDp = 375)
@Composable
private fun SnackbarPreviewDark() = PreviewSurface(darkTheme = true) { SnackbarPreviewContent() }

@Composable
private fun SnackbarPreviewContent() {
    Snackbar(
        action = {
            TextButton(
                onClick = {},
                colors = ButtonDefaults.textButtonColors(contentColor = SnackbarDefaults.actionColor),
            ) {
                Text("Undo")
            }
        },
    ) {
        Text("Deleted “Quick reply”.")
    }
}
