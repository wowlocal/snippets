package com.khm.snippets.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.SecretScreenUi

private fun previewSecret(copied: Boolean, hidden: Boolean = false) = SecretScreenUi(
    routeTag = "secure.recovery-key",
    title = "Recovery Key",
    heading = "Save Your Recovery Key",
    body = "Store this somewhere safe. It is the only way to recover secure snippets if the vault key on this device is lost. Snippets can’t show it again.",
    code = "7K2M9QXD4FTRHV3NP8WC6YJAB5G",
    doneTitle = "I’ve Saved It",
    copiedMessage = if (copied) "Copied. It clears from the clipboard in 5 minutes." else null,
    canClose = true,
    isHidden = hidden,
)

@Preview(name = "Secret screen, light", widthDp = 375, heightDp = 640)
@Composable
private fun SecretScreenPreviewLight() = PreviewSurface(darkTheme = false, padded = false) {
    SecretScreen(previewSecret(copied = true), onCopy = {}, onDone = {}, onClose = {}, compact = true)
}

@Preview(name = "Secret screen, dark", widthDp = 375, heightDp = 640)
@Composable
private fun SecretScreenPreviewDark() = PreviewSurface(darkTheme = true, padded = false) {
    SecretScreen(previewSecret(copied = false, hidden = true), onCopy = {}, onDone = {}, onClose = {}, compact = true)
}
