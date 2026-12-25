package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview

@Preview(name = "Sections, light")
@Composable
private fun SectionsPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { SectionsPreviewContent() }

@Preview(name = "Sections, dark")
@Composable
private fun SectionsPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { SectionsPreviewContent() }

@Composable
private fun SectionsPreviewContent() {
    Column {
        PinnedHeader()
        GroupDivider()
        LibraryCountFooter(visibleCount = 42, totalCount = 42, filtered = false)
        LibraryCountFooter(visibleCount = 3, totalCount = 42, filtered = true)
    }
}
