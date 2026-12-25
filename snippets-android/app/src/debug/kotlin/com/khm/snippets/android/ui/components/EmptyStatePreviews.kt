package com.khm.snippets.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.icons.SnippetsIcon

@Preview(name = "Empty state, light")
@Composable
private fun EmptyStatePreviewLight() = PreviewSurface(darkTheme = false) { EmptyStatePreviewContent() }

@Preview(name = "Empty state, dark")
@Composable
private fun EmptyStatePreviewDark() = PreviewSurface(darkTheme = true) { EmptyStatePreviewContent() }

@Composable
private fun EmptyStatePreviewContent() {
    EmptyState(
        tagArea = "library",
        title = "Your Library Is Empty",
        message = "Create a snippet, import a library, or set up sync to fetch the library from your other devices.",
        icon = SnippetsIcon.Description,
        primaryAction = "New Snippet",
        textActions = listOf("Import…", "Set Up Sync"),
        note = "Sync is optional. Everything works on this device without an account.",
    )
}
