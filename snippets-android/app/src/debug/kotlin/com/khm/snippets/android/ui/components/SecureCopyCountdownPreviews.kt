package com.khm.snippets.android.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.CountdownUi

@Preview(name = "Countdown, light", widthDp = 375)
@Composable
private fun SecureCopyCountdownPreviewLight() = PreviewSurface(darkTheme = false, padded = false) { CountdownPreviewContent() }

@Preview(name = "Countdown, dark", widthDp = 375)
@Composable
private fun SecureCopyCountdownPreviewDark() = PreviewSurface(darkTheme = true, padded = false) { CountdownPreviewContent() }

@Composable
private fun CountdownPreviewContent() {
    Column {
        SecureCopyCountdown(
            state = CountdownUi.Running(name = "Atlas API token", deadlineMillis = 42_000),
            onClearNow = {},
            nowMillis = { 0 },
            announce = false,
        )
        SecureCopyCountdown(state = CountdownUi.Cleared, onClearNow = {}, announce = false)
    }
}
