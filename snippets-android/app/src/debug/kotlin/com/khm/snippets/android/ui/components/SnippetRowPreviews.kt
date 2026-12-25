package com.khm.snippets.android.ui.components

import com.khm.snippets.android.ui.model.RowPreviewUi
import com.khm.snippets.android.ui.model.SnippetRowUi
import com.khm.snippets.android.ui.model.TagUi
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.SnippetRowLayout

internal val PreviewRows = listOf(
    SnippetRowUi(
        id = "1",
        name = "Meeting room",
        time = "9:02 PM",
        preview = RowPreviewUi.Text("https://meet.example.com/design-review"),
        keyword = "meet",
        tags = listOf(TagUi("work", "work"), TagUi("links", "links")),
        isPinned = true,
    ),
    SnippetRowUi(
        id = "2",
        name = "Atlas API token",
        time = "Yesterday",
        preview = RowPreviewUi.Secure,
        keyword = "atlas-token",
        tags = listOf(TagUi("work", "work"), TagUi("tokens", "tokens")),
        isSecure = true,
    ),
    SnippetRowUi(
        id = "3",
        name = "Quick reply",
        time = "Mon",
        preview = RowPreviewUi.Text("Thanks for reaching out. I will take a look."),
        keyword = "reply",
        isEnabled = false,
    ),
)

@Preview(name = "Snippet row, light", widthDp = 375)
@Composable
private fun SnippetRowPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { SnippetRowPreviewContent() }

@Preview(name = "Snippet row, dark", widthDp = 375)
@Composable
private fun SnippetRowPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { SnippetRowPreviewContent() }

@Composable
private fun SnippetRowPreviewContent() {
    Column {
        PreviewRows.forEach { SnippetRow(row = it, onClick = {}, onAction = {}) }
        SnippetRow(row = PreviewRows[0], onClick = {}, onAction = {}, copied = true)
        SnippetRow(
            row = PreviewRows[1],
            onClick = {},
            onAction = {},
            layout = SnippetRowLayout.TwoPane,
            selected = true,
        )
    }
}
