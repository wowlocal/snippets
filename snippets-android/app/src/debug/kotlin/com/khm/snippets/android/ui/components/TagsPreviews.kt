package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.TagFilterUi
import com.khm.snippets.android.ui.model.TagUi
import com.khm.snippets.android.ui.theme.Dimens

private val PreviewTags = listOf(
    TagFilterUi(TagUi("work", "work"), count = 12, selected = true),
    TagFilterUi(TagUi("links", "links"), count = 7, selected = false),
    TagFilterUi(TagUi("conflict", "conflict"), count = 2, selected = false),
    TagFilterUi(TagUi("personal", "personal"), count = 5, selected = false),
)

@Preview(name = "Tags, light")
@Composable
private fun TagsPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { TagsPreviewContent() }

@Preview(name = "Tags, dark")
@Composable
private fun TagsPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { TagsPreviewContent() }

@Composable
private fun TagsPreviewContent() {
    Column {
        Row(
            modifier = Modifier.padding(Dimens.marginCompact),
            horizontalArrangement = Arrangement.spacedBy(Dimens.rowPillGap),
        ) {
            PreviewTags.forEach { TagPill(it.tag) }
        }
        TagFilterRow(tags = PreviewTags, onToggleTag = {}, onOpenFilters = {})
        TagFilterSheetContent(
            tags = PreviewTags,
            libraryTagCount = PreviewTags.size,
            activeFilterCount = 1,
            query = "",
            onQueryChange = {},
            onToggleTag = {},
            onClear = {},
        )
    }
}
