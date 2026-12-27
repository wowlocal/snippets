package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.ProblemUi
import com.khm.snippets.android.ui.model.SyncGlyph
import com.khm.snippets.android.ui.model.SyncReviewKind
import com.khm.snippets.android.ui.model.SyncReviewUi
import com.khm.snippets.android.ui.model.SyncStatusUi
import com.khm.snippets.android.ui.theme.Dimens

@Preview(name = "Sync status, light", widthDp = 375)
@Composable
private fun SyncStatusPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { SyncStatusPreviewContent() }

@Preview(name = "Sync status, dark", widthDp = 375)
@Composable
private fun SyncStatusPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { SyncStatusPreviewContent() }

@Composable
private fun SyncStatusPreviewContent() {
    Column {
        SyncStatusRow(SyncStatusUi(SyncGlyph.Synced, "Synced at 9:04 PM"), onClick = {})
        SyncReviewCard(
            review = SyncReviewUi(
                kind = SyncReviewKind.HaltedDataAtRisk,
                glyph = SyncGlyph.HaltedDataAtRisk,
                text = "Stopped because an unusually large deletion arrived.",
                actionTitle = "Confirm Deletions",
            ),
            onClick = {},
            onAction = {},
        )
        ProblemCard(
            problem = ProblemUi(
                code = "git_http_401",
                title = "Access Token Refused",
                message = "The Git host didn’t accept the access token.",
                primaryAction = "Enter a New Token",
            ),
            tagArea = "git",
            onCopyCode = {},
            modifier = Modifier.padding(Dimens.marginCompact),
        )
    }
}
