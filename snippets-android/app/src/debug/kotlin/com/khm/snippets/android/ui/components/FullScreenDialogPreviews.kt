package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.theme.Spacing

@Preview(name = "Full-screen dialog, compact", widthDp = 375, heightDp = 480)
@Composable
private fun FullScreenDialogPreviewCompact() = PreviewSurface(darkTheme = false, padded = false) {
    FullScreenDialogPreviewContent(compact = true)
}

@Preview(name = "Full-screen dialog, large, dark", widthDp = 700, heightDp = 480)
@Composable
private fun FullScreenDialogPreviewLarge() = PreviewSurface(darkTheme = true) {
    FullScreenDialogPreviewContent(compact = false)
}

@Composable
private fun FullScreenDialogPreviewContent(compact: Boolean) {
    FullScreenDialogScaffold(
        title = "Restore Vault Key",
        onClose = {},
        compact = compact,
        bottomBar = { SnippetsButton("Restore", onClick = {}, modifier = Modifier.fillMaxWidth()) },
    ) {
        Text(
            text = "Enter the recovery key created when Secure Snippets was set up.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.size(Spacing.xl))
    }
}
