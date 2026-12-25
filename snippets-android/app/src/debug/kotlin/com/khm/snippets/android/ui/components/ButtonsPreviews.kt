package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens

@Preview(name = "Buttons, light")
@Composable
private fun ButtonsPreviewLight() = PreviewSurface(darkTheme = false) { ButtonsPreviewContent() }

@Preview(name = "Buttons, dark")
@Composable
private fun ButtonsPreviewDark() = PreviewSurface(darkTheme = true) { ButtonsPreviewContent() }

@Composable
private fun ButtonsPreviewContent() {
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.chipGap)) {
        SnippetsButton("Connect", onClick = {})
        SnippetsButton("Working…", onClick = {}, working = true)
        SnippetsButton("Copy", onClick = {}, level = ButtonLevel.Secondary, icon = SnippetsIcon.ContentCopy)
        SnippetsButton("Deny", onClick = {}, level = ButtonLevel.Peer)
        SnippetsButton("Apply Deletions", onClick = {}, destructive = true)
        SnippetsButton("Delete", onClick = {}, level = ButtonLevel.Tertiary, destructive = true)
        SnippetsIconButton(SnippetsIcon.MoreVert, contentDescription = "More", onClick = {})
        NewSnippetFab(onClick = {})
    }
}
