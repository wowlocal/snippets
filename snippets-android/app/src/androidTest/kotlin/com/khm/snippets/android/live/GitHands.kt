package com.khm.snippets.android.live

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.feature.git.GitTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.platform.ShortcutRouter
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.git.GitSyncRecovery
import java.util.UUID

// What a user does on the Git screens, for the live tests.

internal fun LiveApp.openSyncPane() {
    waitUntil("the shortcut is heard") { container.shortcuts.dispatchOnMain(this) }
    waitFor(SettingsTags.SCREEN)
    tap(TestTags.settingsRow("sync"))
    waitFor(SyncTags.SCREEN)
}

internal fun LiveApp.openGit() {
    openSyncPane()
    tap(TestTags.settingsRow("provider"))
    // A build with iCloud asks which provider first.
    if (container.offer.hasChoice) tap(SyncTags.option("git"))
    waitFor(GitTags.SCREEN)
    waitUntil("the saved connection is read") {
        rule.onAllNodes(hasTestTag(GitTags.REPOSITORY), true).fetchSemanticsNodes().isNotEmpty() ||
            rule.onAllNodes(hasTestTag(GitTags.SUMMARY), true).fetchSemanticsNodes().isNotEmpty()
    }
}

private fun ShortcutRouter.dispatchOnMain(app: LiveApp): Boolean {
    var heard = false
    app.instrumentation.runOnMainSync { heard = dispatch(AppShortcut.Settings) }
    return heard
}

internal fun LiveApp.fill(tag: String, text: String) {
    waitFor(tag)
    rule.onNode(hasTestTag(tag)).performScrollTo().performTextReplacement(text)
}

/**
 * Presses the control itself, not a place on the screen: after typing, the keyboard comes when it
 * likes and moves the button away under a tap.
 */
internal fun LiveApp.press(tag: String) {
    waitFor(hasTestTag(tag) and isEnabled())
    val node = rule.onNode(hasTestTag(tag), useUnmergedTree = true)
    try {
        node.performScrollTo()
    } catch (_: AssertionError) {
        // Not in a scrolling container.
    }
    node.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}

internal fun LiveApp.connect(repository: GitHost.Repository, token: String = repository.token) {
    fill(GitTags.REPOSITORY, repository.url)
    fill(GitTags.USERNAME, repository.username)
    fill(GitTags.TOKEN, token)
    press(GitTags.CONNECT)
}

/** The code on the screen; says that it is saved. */
internal fun LiveApp.takeCode(): String {
    waitFor(GitTags.CODE_SHOW)
    waitFor(TestTags.SECRET_CODE)
    val code = shownCode()
    press(TestTags.SECRET_DONE)
    return code
}

/** The device's public key below it is a secret block, too. */
internal fun LiveApp.shownCode(): String = rule.onNode(
    hasTestTag(TestTags.SECRET_CODE) and hasAnyAncestor(hasTestTag(GitTags.CODE_SHOW)), useUnmergedTree = true,
).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.single().text

internal fun LiveApp.textOf(tag: String): String =
    rule.onNode(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsProperties.Text)!!.joinToString { it.text }

internal fun LiveApp.enterCode(code: String) {
    fill(GitTags.CODE_ENTRY_FIELD, code)
    press(GitTags.CODE_ENTRY_SUBMIT)
}

internal fun LiveApp.create(repository: GitHost.Repository): String {
    connect(repository)
    waitFor(GitTags.DIALOG_MODE)
    press(TestTags.DIALOG_CONFIRM)
    return takeCode()
}

internal fun LiveApp.switchNow() {
    waitFor(SyncTags.DIALOG_SWITCH)
    press(TestTags.DIALOG_CONFIRM)
    waitUntil("Git syncs") { container.sync.status.value.isActive(SyncProviderKind.Git) }
    waitFor(GitTags.ROW_SYNC)
}

internal fun LiveApp.status(text: String) = waitFor(hasTestTag(GitTags.STATUS) and hasText(text))

internal fun LiveApp.problem(code: String) = waitFor(TestTags.problem(GitTags.AREA, code))

/** The code opens the library's envelope: what a new device would do with it. */
internal fun opens(repository: GitHost.Repository, code: String): Boolean {
    val dataset = Regex("\"datasetID\"\\s*:\\s*\"([^\"]+)\"").find(repository.git("show", "main:snippets-sync.json"))!!.groupValues[1]
    val envelope = repository.git("show", "main:keys/recovery.json").toByteArray()
    return try {
        GitSyncRecovery.Kit.fromCode(code, UUID.fromString(dataset)).use { GitSyncRecovery.open(envelope, it).isNotEmpty() }
    } catch (_: GitSyncRecovery.Failure) {
        false
    }
}

internal fun LiveApp.isShown(tag: String): Boolean = rule.onAllNodes(hasTestTag(tag), true).fetchSemanticsNodes().isNotEmpty()
