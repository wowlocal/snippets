package com.khm.snippets.android.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.android.ui.model.StepUi

@Preview(name = "Progress steps, light")
@Composable
private fun ProgressStepsPreviewLight() = PreviewSurface(darkTheme = false) { ProgressStepsPreviewContent() }

@Preview(name = "Progress steps, dark")
@Composable
private fun ProgressStepsPreviewDark() = PreviewSurface(darkTheme = true) { ProgressStepsPreviewContent() }

@Composable
private fun ProgressStepsPreviewContent() {
    ProgressSteps(
        steps = listOf(
            StepUi("Checking the repository", StepState.Done),
            StepUi("Creating the library…", StepState.Running),
            StepUi("Opening the library", StepState.Pending),
            StepUi("Connecting", StepState.Failed),
        ),
    )
}
