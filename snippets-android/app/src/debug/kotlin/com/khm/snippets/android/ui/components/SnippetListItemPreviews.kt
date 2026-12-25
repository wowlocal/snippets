package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.RowPreviewUi
import com.khm.snippets.android.ui.model.SnippetRowLayout
import com.khm.snippets.android.ui.model.SnippetRowUi
import com.khm.snippets.android.ui.model.TagUi

@Preview(name = "Snippet list item, light", widthDp = 375)
@Composable
private fun SnippetListItemPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { SnippetListItemPreviewContent() }

@Preview(name = "Snippet list item, dark", widthDp = 375)
@Composable
private fun SnippetListItemPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { SnippetListItemPreviewContent() }

@Composable
private fun SnippetListItemPreviewContent() {
    val row = SnippetRowUi(
        id = "1",
        name = "Meeting notes",
        time = "9:04 PM",
        preview = RowPreviewUi.Text("Meeting notes — {date:yyyy-MM-dd}"),
        keyword = "notes",
        tags = listOf(TagUi("work", "work"), TagUi("notes", "notes"), TagUi("links", "links"), TagUi("a", "a")),
    )
    Column {
        SnippetListItem(row = row, onClick = {}, onAction = {})
        SnippetRowMenu(row = row, layout = SnippetRowLayout.SinglePane, expanded = false, onDismissRequest = {}, onAction = {})
    }
}
