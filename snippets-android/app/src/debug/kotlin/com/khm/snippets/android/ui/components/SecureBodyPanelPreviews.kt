package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.LockReason
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.android.ui.theme.Spacing

@Preview(name = "Secure panel, light", widthDp = 375)
@Composable
private fun SecureBodyPanelPreviewLight() = PreviewSurface(darkTheme = false) { SecureBodyPanelPreviewContent() }

@Preview(name = "Secure panel, dark", widthDp = 375)
@Composable
private fun SecureBodyPanelPreviewDark() = PreviewSurface(darkTheme = true) { SecureBodyPanelPreviewContent() }

@Composable
private fun SecureBodyPanelPreviewContent() {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.l)) {
        SecureBodyPanel(SecurePanelState.Locked(LockReason.IdleTimeout), onReveal = {}, onLock = {}, onBodyChange = {})
        SecureBodyPanel(SecurePanelState.Revealed("sk-live-9f3"), onReveal = {}, onLock = {}, onBodyChange = {})
    }
}
