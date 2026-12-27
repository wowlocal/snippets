package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.TextHighlight
import com.khm.snippets.android.ui.theme.Spacing

@Preview(name = "Keyword token, light")
@Composable
private fun KeywordTokenPreviewLight() = PreviewSurface(darkTheme = false) { KeywordTokenPreviewContent() }

@Preview(name = "Keyword token, dark")
@Composable
private fun KeywordTokenPreviewDark() = PreviewSurface(darkTheme = true) { KeywordTokenPreviewContent() }

@Composable
private fun KeywordTokenPreviewContent() {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
        KeywordToken("notes")
        KeywordToken("notes", enabled = false)
        KeywordToken("notes", onSelectedRow = true)
        KeywordToken("atlas-token", highlights = listOf(TextHighlight(0, 2), TextHighlight(6, 7)))
    }
}
