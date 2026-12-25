package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.key
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.TagUi
import com.khm.snippets.android.ui.theme.Dimens

@Preview(name = "Fields, light", widthDp = 375)
@Composable
private fun FieldsPreviewLight() = PreviewSurface(darkTheme = false) { FieldsPreviewContent() }

@Preview(name = "Fields, dark", widthDp = 375)
@Composable
private fun FieldsPreviewDark() = PreviewSurface(darkTheme = true) { FieldsPreviewContent() }

@Composable
private fun FieldsPreviewContent() {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.fieldGap)) {
        LabeledField(value = "Meeting notes", onValueChange = {}, caption = "Name")
        LabeledField(value = "", onValueChange = {}, caption = "Repository", errorText = "Enter the repository address.")
        KeywordField(value = "notes", onValueChange = {}, caption = "Keyword", message = "\\notes is already used by Meeting room.", messageIsWarning = true)
        TagField(
            tags = listOf(TagUi("work", "work"), TagUi("notes", "notes")),
            input = "",
            onInputChange = {},
            onCommitInput = {},
            onRemoveTag = {},
            onRemoveLastTag = {},
            caption = "Tags",
        )
        PasswordField(value = "hunter2", onValueChange = {}, caption = "Backup password", passwordVisible = false, onPasswordVisibleChange = {})
        CodeField(value = "7K2M9QXD4FTRHV3NP8WC6Y", onValueChange = {}, caption = "Recovery key", expectedLength = 27, onPasteClick = {})
        SwitchRow(title = "Enabled", checked = true, onCheckedChange = {}, supportingText = "Allow this keyword to expand on Mac.")
    }
}
