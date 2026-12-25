package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.theme.Spacing

@Preview(name = "Search bar, light")
@Composable
private fun SearchBarPreviewLight() = PreviewSurface(darkTheme = false) { SearchBarPreviewContent() }

@Preview(name = "Search bar, dark")
@Composable
private fun SearchBarPreviewDark() = PreviewSurface(darkTheme = true) { SearchBarPreviewContent() }

@Composable
private fun SearchBarPreviewContent() {
    Column {
        LibrarySearchBar(query = "", onQueryChange = {}, onMoreClick = {}, modifier = Modifier.fillMaxWidth())
        LibrarySearchBar(
            query = "atlas",
            onQueryChange = {},
            onMoreClick = {},
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.s),
        )
    }
}
