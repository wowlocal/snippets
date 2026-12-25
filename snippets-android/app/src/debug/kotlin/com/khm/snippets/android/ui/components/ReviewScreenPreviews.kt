package com.khm.snippets.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.ReviewUi

private val PreviewReview = ReviewUi(
    title = "Sync Stopped",
    heading = "Apply These Deletions?",
    happened = "Stopped because an unusually large deletion arrived: sync reported a batch that would remove 96 of 128 snippets.",
    explanation = "These deletions did not include proof of intent. Applying them removes the snippets from this device.",
    onDevice = "128 snippets. Nothing has been changed on this device yet.",
    code = "mass_deletion",
    confirmTitle = "Apply Deletions",
    isDestructive = true,
)

@Preview(name = "Review screen, light", widthDp = 375, heightDp = 720)
@Composable
private fun ReviewScreenPreviewLight() = PreviewSurface(darkTheme = false, padded = false) {
    ReviewScreen(PreviewReview, onConfirm = {}, onDismiss = {}, onCopyCode = {}, compact = true)
}

@Preview(name = "Review screen, dark", widthDp = 375, heightDp = 720)
@Composable
private fun ReviewScreenPreviewDark() = PreviewSurface(darkTheme = true, padded = false) {
    ReviewScreen(PreviewReview, onConfirm = {}, onDismiss = {}, onCopyCode = {}, compact = true)
}
