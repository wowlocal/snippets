package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.SecretVariant
import com.khm.snippets.android.ui.theme.Spacing

@Preview(name = "Secret block, light", widthDp = 375)
@Composable
private fun SecretBlockPreviewLight() = PreviewSurface(darkTheme = false) { SecretBlockPreviewContent() }

@Preview(name = "Secret block, dark", widthDp = 375)
@Composable
private fun SecretBlockPreviewDark() = PreviewSurface(darkTheme = true) { SecretBlockPreviewContent() }

@Composable
private fun SecretBlockPreviewContent() {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
        SecretBlock("7K2M9QXD4FTRHV3NP8WC6YJAB5G")
        SecretCopyAction("Copy", onCopy = {}, copiedMessage = "Copied. It clears from the clipboard in 5 minutes.")
        SecretBlock("482 913", variant = SecretVariant.Comparison)
        SecretBlock("SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8", variant = SecretVariant.Fingerprint)
        SecretBlock("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl snippets", variant = SecretVariant.PublicKey)
    }
}
