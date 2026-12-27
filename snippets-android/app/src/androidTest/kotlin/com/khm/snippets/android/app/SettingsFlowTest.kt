package com.khm.snippets.android.app

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.data.VaultDetails
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.OpenSourceNotices
import com.khm.snippets.android.feature.settings.SettingsPane
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.feature.transfer.TransferTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.crypto.RecoveryKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Settings on phone and tablet: panes, search, secure snippets, appearance, diagnostics, about. */
@RunWith(AndroidJUnit4::class)
class SettingsFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)

    private fun node(tag: String) = rule.onNodeWithTag(tag)
    private fun row(key: String) = node(TestTags.settingsRow(key))
    private fun detail(key: String) = rule.onNodeWithTag(TestTags.settingsRow(key) + TestTags.Settings.DETAIL, useUnmergedTree = true)

    private fun openSettings() {
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.shortcuts.dispatch(AppShortcut.Settings) }
        app.waitFor(SettingsTags.SCREEN)
    }

    private fun openPane(pane: SettingsPane) {
        openSettings()
        row(pane.key).performScrollTo().performClick()
    }

    private fun openSearch() {
        node(SettingsTags.SEARCH_OPEN).performClick()
        app.waitFor(SettingsTags.SEARCH)
    }

    private fun pressBack() = rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }

    private fun snackbar(text: String) = app.waitFor(androidx.compose.ui.test.hasTestTag(TestTags.SNACKBAR) and androidx.compose.ui.test.hasText(text))

    @Test
    fun thePhoneListOpensAPaneAndBackReturns() {
        app.start()
        openSettings()
        detail("sync").assertTextEquals("Off. Your snippets stay on this device.")
        detail("secure").assertTextEquals("Locked")
        detail("appearance").assertTextEquals("System theme · Snippets colors")
        detail("diagnostics").assertTextEquals("37 files, 1.3 MB")
        row("backup").performClick()
        app.waitFor(SettingsTags.BACKUP)
        node(TestTags.TOPBAR_TITLE).assertTextEquals("Backup")
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitFor(SettingsTags.SCREEN)
        rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
        app.waitFor(LibraryTags.SCREEN)
    }

    @Test
    fun twoPanesPreselectSyncAndReplaceTheDetail() {
        app.size = AppHarness.TABLET
        app.start()
        openSettings()
        app.waitFor(SyncTags.SCREEN)
        row("sync").assertIsSelected()
        row("about").performClick()
        app.waitFor(SettingsTags.ABOUT)
        row("about").assertIsSelected()
        rule.onAllNodesWithTag(SyncTags.SCREEN).assertCountEquals(0)
        row("notices").performClick()
        app.waitFor(SettingsTags.NOTICES)
        // The list still names the pane the notices belong to.
        row("about").assertIsSelected()
        node(SettingsTags.SCREEN).assertIsDisplayed()
        // Back leaves the pushed screen, then Settings as a whole.
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitFor(SettingsTags.ABOUT)
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitFor(LibraryTags.SCREEN)
        app.waitUntilGone(SettingsTags.SCREEN)
        rule.waitForIdle()
        rule.onAllNodesWithTag(SyncTags.SCREEN).assertCountEquals(0)
    }

    @Test
    fun aSearchResultOpensItsPaneAndTheQueryIsKept() {
        app.start()
        openSettings()
        openSearch()
        node(SettingsTags.SEARCH).performTextInput("raycast")
        app.waitFor(SettingsTags.result("import-library"))
        node(SettingsTags.SEARCH_HEADER).assertTextEquals("Search Results")
        node(SettingsTags.result("import-library")).performClick()
        app.waitFor(SettingsTags.BACKUP)
        rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
        app.waitFor(SettingsTags.result("import-library"))
        node(SettingsTags.SEARCH_CLEAR).performClick()
        node(SettingsTags.SEARCH).performTextInput("zzz")
        app.waitFor(SettingsTags.SEARCH_EMPTY)
        node(SettingsTags.SEARCH_EMPTY).assertTextEquals("No settings match “zzz”.")
    }

    @Test
    fun theSearchIsAnIconThatOpensTheFieldWithTheKeyboard() {
        app.start()
        openSettings()
        rule.onAllNodesWithTag(SettingsTags.SEARCH).assertCountEquals(0)
        node(TestTags.TOPBAR_TITLE).assertTextEquals("Settings")
        val open = node(SettingsTags.SEARCH_OPEN)
        open.assertContentDescriptionEquals("Search Settings").assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        openSearch()
        node(SettingsTags.SEARCH).assertIsFocused()
        // An empty query still shows every pane.
        row("about").assertExists()
        node(SettingsTags.SEARCH_CLOSE).assertContentDescriptionEquals("Close search")
        node(SettingsTags.SEARCH).performTextInput("theme")
        app.waitFor(SettingsTags.result("theme"))
        // Back closes the search with its query and stays in Settings.
        pressBack()
        app.waitUntilGone(SettingsTags.SEARCH)
        row("sync").assertIsDisplayed()
        openSearch()
        assertEquals("", node(SettingsTags.SEARCH).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        node(SettingsTags.SEARCH_CLOSE).performClick()
        app.waitUntilGone(SettingsTags.SEARCH)
        pressBack()
        app.waitFor(LibraryTags.SCREEN)
    }

    @Test
    fun aSearchThatIsShownAgainTakesNoFocus() {
        app.start()
        openSettings()
        openSearch()
        node(SettingsTags.SEARCH).performTextInput("theme")
        app.waitFor(SettingsTags.result("theme"))
        node(SettingsTags.result("theme")).performClick()
        app.waitFor(SettingsTags.APPEARANCE)
        pressBack()
        app.waitFor(SettingsTags.result("theme"))
        node(SettingsTags.SEARCH).assertIsNotFocused()
    }

    @Test
    fun inTwoPanesBackClosesTheSearchAfterWhatLiesOnThePane() {
        app.size = AppHarness.TABLET
        app.start()
        openSettings()
        app.waitFor(SyncTags.SCREEN)
        openSearch()
        node(SettingsTags.SEARCH).performTextInput("notices")
        app.waitFor(SettingsTags.result("open-source-notices"))
        node(SettingsTags.result("open-source-notices")).performClick()
        app.waitFor(SettingsTags.ABOUT)
        row("notices").performScrollTo().performClick()
        app.waitFor(SettingsTags.NOTICES)
        pressBack()
        app.waitFor(SettingsTags.ABOUT)
        node(SettingsTags.SEARCH).assertExists()
        pressBack()
        app.waitUntilGone(SettingsTags.SEARCH)
        node(SettingsTags.SCREEN).assertIsDisplayed()
        row("about").assertIsSelected()
        pressBack()
        app.waitUntilGone(SettingsTags.SCREEN)
    }

    /** Space separates the groups: 24 dp, and nothing between the rows of one. */
    @Test
    fun theGroupsAreSeparatedBySpaceAlone() {
        app.start()
        openSettings()
        fun top(key: String) = row(key).getUnclippedBoundsInRoot().top
        fun bottom(key: String) = row(key).getUnclippedBoundsInRoot().bottom
        assertEquals(0f, (top("secure") - bottom("sync")).value, 0.5f)
        assertEquals(24f, (top("appearance") - bottom("backup")).value, 0.5f)
        assertEquals(24f, (top("diagnostics") - bottom("appearance")).value, 0.5f)
        for (heading in listOf("Library", "General", "Support")) rule.onAllNodesWithText(heading).assertCountEquals(0)
    }

    @Test
    fun aRecoveryKeyIsAddedAfterItWasShownOnce() {
        app.start { fakes.vault.setVault(exists = true, details = VaultDetails(hasRecoveryKey = false)) }
        openPane(SettingsPane.Secure)
        row("lock-now").assertTextContains("Already locked.")
        row("add-recovery-key").performClick()
        app.waitFor("secure.recovery-key")
        assertEquals(listOf<AuthReason>(AuthReason.CreateRecoveryKey), app.container.fakes.authenticator.requests)
        node(TestTags.SECRET_CODE).assertTextEquals(RecoveryKey.grouped(app.container.fakes.vault.nextRecoveryKey))
        node(TestTags.SECRET_DONE).performClick()
        snackbar("Recovery key added.")
        rule.onAllNodesWithTag(TestTags.settingsRow("add-recovery-key")).assertCountEquals(0)
    }

    @Test
    fun aRestoreShowsItsErrorAtTheFieldAndClosesOnTheRightKey() {
        app.start { fakes.vault.setVault(exists = true, keyOnDevice = false) }
        openPane(SettingsPane.Secure)
        row("restore").performScrollTo().performClick()
        app.waitFor(SettingsTags.RESTORE_SCREEN)
        node(SettingsTags.RESTORE_SUBMIT).assertIsNotEnabled()
        node(SettingsTags.RESTORE_FIELD).performTextInput("7k2m-9qxd")
        rule.onNodeWithTag(SettingsTags.RESTORE_FIELD + TestTags.Field.COUNTER, useUnmergedTree = true).assertTextEquals("8 of 27 characters")
        node(SettingsTags.RESTORE_SUBMIT).assertIsEnabled().performClick()
        app.waitFor(androidx.compose.ui.test.hasText("A recovery key is 27 characters. This one has 8."))
        node(SettingsTags.RESTORE_FIELD).performTextReplacement(app.container.fakes.vault.nextRecoveryKey)
        node(SettingsTags.RESTORE_SUBMIT).performClick()
        app.waitUntilGone(SettingsTags.RESTORE_SCREEN)
        snackbar("Vault key restored.")
        assertTrue(app.container.vault.state.value is VaultState.Locked)
    }

    @Test
    fun removingSecureSnippetsIsConfirmed() {
        app.start()
        openPane(SettingsPane.Secure)
        row("remove-vault").performScrollTo().performClick()
        app.waitFor(SettingsTags.DIALOG_REMOVE_VAULT)
        node(TestTags.DIALOG_CONFIRM).performClick()
        snackbar("Secure snippets removed from this device.")
        assertEquals(VaultState.NoVault, app.container.vault.state.value)
        detail("vault-status").assertTextEquals("Not set up. Make any snippet secure to create your encrypted vault.")
    }

    @Test
    fun appearanceAppliesAtOnce() {
        app.start()
        openPane(SettingsPane.Appearance)
        app.waitFor(SettingsTags.APPEARANCE)
        node("settings.theme.dark").performClick()
        rule.runOnIdle { assertEquals(ThemePreference.Dark, app.container.settings.appearance.value.theme) }
        node("settings.theme.dark").assertIsSelected()
        // Wallpaper colours came with Android 12; before it there is no such row.
        if (app.container.platform.hasDynamicColor) {
            row("dynamic-color").performClick()
            row("dynamic-color").assertIsOn()
        } else {
            row("dynamic-color").assertDoesNotExist()
        }
    }

    @Test
    fun deletingLogsIsConfirmedAndExportNamesWhatIsInside() {
        app.start()
        openPane(SettingsPane.Diagnostics)
        app.waitFor(SettingsTags.DIAGNOSTICS)
        row("export-logs").performClick()
        app.waitFor(SettingsTags.DIALOG_EXPORT_LOGS)
        node(TestTags.DIALOG_MESSAGE).assertTextContains("Read the file before you send it to anyone.")
        node(TestTags.DIALOG_DISMISS).performClick()
        row("delete-logs").performScrollTo().performClick()
        app.waitFor(SettingsTags.DIALOG_DELETE_LOGS)
        node(TestTags.DIALOG_CONFIRM).performClick()
        snackbar("Diagnostic logs deleted.")
        detail("logs").assertTextEquals("0 files, 0 B. Kept for up to 14 days.")
    }

    @Test
    fun aboutCopiesTheVersionAndListsEveryNotice() {
        app.start()
        openPane(SettingsPane.About)
        app.waitFor(SettingsTags.ABOUT)
        node(SettingsTags.ABOUT_VERSION).performTouchInput { longClick() }
        rule.waitUntil(15_000) { app.clipboardText()?.startsWith("Snippets ") == true }
        row("notices").performScrollTo().performClick()
        app.waitFor(SettingsTags.NOTICES)
        for (notice in OpenSourceNotices) node(SettingsTags.notice(notice.id)).performScrollTo().assertIsDisplayed()
        node(SettingsTags.notice("jetbrains-mono")).performScrollTo().performClick()
        app.waitFor(androidx.compose.ui.test.hasText("SIL OPEN FONT LICENSE", substring = true))
    }

    @Test
    fun processDeathRestoresThePaneAndTheQueryButNoRecoveryKey() {
        val tester = StateRestorationTester(rule)
        app.prepare { fakes.vault.setVault(exists = true, keyOnDevice = false) }
        tester.setContent { RestorableOwner { app.App() } }
        openSettings()
        openSearch()
        node(SettingsTags.SEARCH).performTextInput("restore with")
        app.waitFor(SettingsTags.result("restore-with-recovery-key"))
        node(SettingsTags.result("restore-with-recovery-key")).performClick()
        app.waitFor(SettingsTags.SECURE)
        row("restore").performScrollTo().performClick()
        app.waitFor(SettingsTags.RESTORE_FIELD)
        node(SettingsTags.RESTORE_FIELD).performTextInput("7K2M")

        tester.emulateSavedInstanceStateRestore()

        app.waitFor(SettingsTags.RESTORE_FIELD)
        assertEquals("", node(SettingsTags.RESTORE_FIELD).fetchSemanticsNode().config.getOrNull(SemanticsProperties.EditableText)?.text)
        node(TestTags.TOPBAR_CLOSE).performClick()
        app.waitUntilGone(SettingsTags.RESTORE_SCREEN)
        node(TestTags.TOPBAR_BACK).performClick()
        app.waitFor(SettingsTags.result("restore-with-recovery-key"))
    }

    @Test
    fun rotationAndResizingKeepTheOpenPane() {
        app.start()
        openPane(SettingsPane.Diagnostics)
        app.waitFor(SettingsTags.DIAGNOSTICS)
        rule.runOnIdle { app.size = AppHarness.TABLET }
        app.waitFor(SettingsTags.SCREEN)
        node(SettingsTags.DIAGNOSTICS).assertIsDisplayed()
        row("diagnostics").assertIsSelected()
        rule.runOnIdle { app.size = AppHarness.PHONE_LANDSCAPE }
        app.waitUntilGone(SettingsTags.SCREEN)
        node(SettingsTags.DIAGNOSTICS).assertIsDisplayed()
    }

    @Test
    fun everyPaneFitsAtFontScaleTwo() {
        app.fontScale = 2f
        app.start()
        openSettings()
        assertNoTextCut("settings")
        for (pane in SettingsPane.entries) {
            row(pane.key).performScrollTo().performClick()
            app.waitUntilGone(SettingsTags.SCREEN)
            assertNoTextCut(pane.key)
            rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }
            app.waitFor(SettingsTags.SCREEN)
        }
    }

    @Test
    fun rowsAreSingleNodesWithARoleAndASelectedState() {
        app.size = AppHarness.TABLET
        app.start()
        openSettings()
        val config = row("secure").fetchSemanticsNode().config
        assertEquals(androidx.compose.ui.semantics.Role.Button, config.getOrNull(SemanticsProperties.Role))
        assertEquals(listOf("Secure Snippets", "Locked"), config.getOrNull(SemanticsProperties.Text)?.map { it.text })
        assertEquals(false, config.getOrNull(SemanticsProperties.Selected))
        assertTrue(rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Settings")).fetchSemanticsNodes().isNotEmpty())
    }


    private fun assertNoTextCut(where: String) {
        rule.waitForIdle()
        val cut = ArrayList<String>()
        fun visit(node: SemanticsNode) {
            val layouts = ArrayList<androidx.compose.ui.text.TextLayoutResult>()
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            if (layouts.any { layout -> (0 until layout.lineCount).any(layout::isLineEllipsized) || layout.multiParagraph.didExceedMaxLines }) {
                cut += node.config.getOrNull(SemanticsProperties.Text).toString()
            }
            node.children.forEach(::visit)
        }
        rule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach(::visit)
        assertTrue("cut on $where: $cut", cut.isEmpty())
    }

    @Test
    fun theBackupPaneStartsEveryTransferInPlace() {
        app.start()
        openPane(SettingsPane.Backup)
        app.waitFor(SettingsTags.BACKUP)
        node(SettingsTags.BACKUP_FOOTER).assertTextEquals("Exports for sharing are readable JSON. Use an encrypted backup for safekeeping.")
        IntentTrap().use { trap ->
            row("import").performClick()
            rule.waitUntil(15_000) { trap.intents.lastOrNull()?.action == Intent.ACTION_OPEN_DOCUMENT }
            row("export").performClick()
            rule.waitUntil(15_000) { trap.intents.lastOrNull()?.action == Intent.ACTION_CREATE_DOCUMENT }
        }
        row("encrypted-backup").performClick()
        app.waitFor(TransferTags.NEW_PASSWORD_SCREEN)
        node(SettingsTags.BACKUP).assertExists()
    }

    @Test
    fun lockNowLocksAndSaysSo() {
        app.start()
        kotlinx.coroutines.runBlocking { app.container.vault.reveal(DemoLibrary.id(Demo.ATLAS_TOKEN)) }
        assertTrue(app.container.vault.state.value is VaultState.Unlocked)
        openPane(SettingsPane.Secure)
        app.waitFor(TestTags.settingsRow("lock-now"))
        row("lock-now").performScrollTo().performClick()
        snackbar("Secure snippets locked.")
        assertTrue(app.container.vault.state.value is VaultState.Locked)
        app.waitFor(hasText("Already locked."))
        row("lock-now").assertHasNoClickAction()
    }
}
