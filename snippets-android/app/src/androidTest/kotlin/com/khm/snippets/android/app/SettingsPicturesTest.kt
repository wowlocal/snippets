package com.khm.snippets.android.app

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogWindowProvider
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup
import com.khm.snippets.android.data.fake.FakeGitLibrarySetup.Branch
import com.khm.snippets.android.data.fake.FakeSnippetsCloud
import com.khm.snippets.android.feature.cloud.CloudTags
import com.khm.snippets.android.feature.git.GitTags
import com.khm.snippets.android.feature.icloud.ICloudTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.SettingsPane
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.sync.SyncTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.TagFilterSheetContent
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.setThemedContent
import com.khm.snippets.android.ui.model.TagFilterUi
import com.khm.snippets.android.ui.model.TagUi
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.git.GitCoordinates
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRepositoryLocation
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.Rule
import org.junit.Test

/**
 * Pictures of Settings and its sheets for a person to look at. Dark or light as the device is set.
 * They land in `screenshots/settings-…`.
 */
class SettingsPicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule).apply { hasKeyboard = false }
    private val iCloudOffer = SyncOffer(hasICloud = true, hasSnippetsCloud = false)
    private val git = SyncProvider.Git("github.com/me/library", "main")

    private val isNight: Boolean
        get() = app.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** The sheet or dialog in front if there is one: it is a window of its own. */
    private fun picture(name: String) {
        rule.waitForIdle()
        val window = rule.onAllNodes(isRoot()).fetchSemanticsNodes().mapNotNull { root ->
            generateSequence<Any>((root.root as ViewRootForTest).view) { (it as? View)?.parent }.filterIsInstance<DialogWindowProvider>().firstOrNull()
        }.lastOrNull()?.window
        val bitmap = if (window == null) {
            rule.onRoot().captureToImage().asAndroidBitmap()
        } else {
            Bitmap.createBitmap(window.decorView.width, window.decorView.height, Bitmap.Config.ARGB_8888).also {
                val result = CompletableFuture<Int>()
                PixelCopy.request(window, it, result::complete, Handler(Looper.getMainLooper()))
                result.get(10, TimeUnit.SECONDS)
            }
        }
        val look = if (isNight) "dark" else "light"
        val folder = File(app.context.getExternalFilesDir(null), "screenshots/settings-$look").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun openSettings() {
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.shortcuts.dispatch(AppShortcut.Settings) }
        app.waitFor(SettingsTags.SCREEN)
    }

    private fun tap(tag: String) {
        app.waitFor(tag)
        try {
            rule.onNodeWithTag(tag).performScrollTo()
        } catch (_: AssertionError) {
            // Not in a scrolling container.
        }
        rule.onNodeWithTag(tag).performClick()
    }

    private fun row(key: String) = TestTags.settingsRow(key)

    private fun back() = rule.runOnIdle { rule.activity.onBackPressedDispatcher.onBackPressed() }

    private fun openProvider(option: String? = null) {
        openSettings()
        tap(row("sync"))
        app.waitFor(SyncTags.SCREEN)
        tap(row("provider"))
        if (option != null) tap(SyncTags.option(option))
    }

    private fun search(query: String) {
        tap(SettingsTags.SEARCH_OPEN)
        app.waitFor(hasTestTag(SettingsTags.SEARCH) and hasSetTextAction())
        rule.onNodeWithTag(SettingsTags.SEARCH).performTextInput(query)
    }

    @Test
    fun homeSearchAndPanes() {
        app.start()
        openSettings()
        picture("home")
        tap(SettingsTags.SEARCH_OPEN)
        app.waitFor(SettingsTags.SEARCH)
        picture("search-open")
        rule.onNodeWithTag(SettingsTags.SEARCH).performTextInput("key")
        picture("search-results")
        back()
        app.waitUntilGone(SettingsTags.SEARCH)
        for (pane in SettingsPane.entries) {
            tap(row(pane.key))
            app.waitUntilGone(SettingsTags.SCREEN)
            picture("pane-${pane.key}")
            back()
            app.waitFor(SettingsTags.SCREEN)
        }
    }

    @Test
    fun tagSheet() {
        app.start()
        tap(TestTags.LIBRARY_FILTER)
        app.waitFor(TestTags.TAGS_SHEET)
        picture("tags")
        tap(TestTags.tagsRow("work"))
        app.waitFor(TestTags.TAGS_CLEAR)
        picture("tags-selected")
    }

    @Test
    fun providers() {
        app.start(offer = SyncOffer(hasICloud = true, hasSnippetsCloud = true)) {
            fakes.iCloud.setState(ICloudState.Linked(hasVault = true))
            fakes.sync.setStatus(
                SyncStatus(true, SyncProvider.ICloud, SyncState.Idle(null), hasFetchedLibrary = true, connections = SyncConnections(iCloud = SyncProvider.ICloud)),
            )
        }
        openProvider()
        app.waitFor(SyncTags.PROVIDER_SHEET)
        picture("providers")
    }

    private fun iCloud(name: String, state: ICloudState, sync: SyncStatus = SyncStatus()) {
        app.start(offer = iCloudOffer) {
            fakes.iCloud.setState(state)
            fakes.sync.setStatus(sync)
        }
        openProvider("icloud")
        app.waitFor(ICloudTags.SCREEN)
        picture(name)
    }

    @Test
    fun iCloudBeforeLinking() = iCloud("icloud-set-up", ICloudState.NotLinked())

    @Test
    fun iCloudLinked() =
        iCloud("icloud-linked", ICloudState.Linked(hasVault = true), SyncStatus(true, SyncProvider.ICloud, SyncState.Idle(null), hasFetchedLibrary = true))

    @Test
    fun iCloudLinkedWithoutItsVaultAndNotInUse() = iCloud("icloud-linked-other", ICloudState.Linked(hasVault = false))

    /** Also what the rows on the way there look like when they need attention. */
    @Test
    fun iCloudSignedOut() {
        app.start(offer = iCloudOffer) {
            fakes.iCloud.setState(ICloudState.Linked(hasVault = true, needsSignIn = true))
            fakes.sync.setStatus(
                SyncStatus(true, SyncProvider.ICloud, SyncState.NeedsAuthentication(SyncFailureCode("icloud_sign_in")), hasFetchedLibrary = true),
            )
        }
        openSettings()
        picture("home-attention")
        tap(row("sync"))
        app.waitFor(SyncTags.SCREEN)
        picture("pane-sync-attention")
        tap(row("provider"))
        tap(SyncTags.option("icloud"))
        app.waitFor(ICloudTags.SCREEN)
        picture("icloud-signed-out")
    }

    @Test
    fun gitForms() {
        app.start { fakes.git.saved = null }
        openProvider()
        app.waitFor(GitTags.SCREEN)
        picture("git-form")
        rule.onNodeWithTag(GitTags.REPOSITORY).performTextInput("git@github.com:me/library.git")
        app.waitFor(GitTags.SSH_COPY)
        rule.onNodeWithTag(GitTags.SSH_SHARE).performScrollTo()
        picture("git-ssh")
    }

    @Test
    fun gitConnected() {
        app.start {
            fakes.git.branches["main"] = Branch.Library(keyHere = true)
            fakes.git.saved = LIBRARY
            fakes.sync.setStatus(SyncStatus(true, git, SyncState.Idle(null), hasFetchedLibrary = true, connections = SyncConnections(git = git)))
        }
        openProvider()
        app.waitFor(GitTags.SUMMARY)
        picture("git-connected")
    }

    @Test
    fun gitThatNeedsTheRecoveryCode() {
        app.start {
            fakes.git.saved = LIBRARY
            fakes.git.hasKey = false
        }
        openProvider()
        app.waitFor(GitTags.ROW_RECONNECT)
        picture("git-reconnect")
    }

    @Test
    fun snippetsCloud() {
        app.start(offer = SyncOffer(hasICloud = false, hasSnippetsCloud = true)) { fakes.snippetsCloud.setState(FakeSnippetsCloud.ready(CloudKitStatus.VERIFIED)) }
        openProvider("cloud")
        app.waitFor(CloudTags.SCREEN)
        picture("cloud")
    }

    @Test
    fun smallPhoneWithTheLargestText() {
        app.size = DpSize(360.dp, 640.dp)
        app.fontScale = 2f
        app.start(offer = iCloudOffer) {
            fakes.iCloud.setState(ICloudState.Linked(hasVault = true))
            fakes.sync.setStatus(SyncStatus(true, SyncProvider.ICloud, SyncState.Idle(null), hasFetchedLibrary = true))
        }
        openSettings()
        picture("large-text-home")
        search("key")
        picture("large-text-search")
        back()
        app.waitUntilGone(SettingsTags.SEARCH)
        tap(row("backup"))
        app.waitFor(SettingsTags.BACKUP)
        picture("large-text-backup")
        back()
        app.waitFor(SettingsTags.SCREEN)
        tap(row("sync"))
        app.waitFor(SyncTags.SCREEN)
        picture("large-text-sync")
        tap(row("provider"))
        tap(SyncTags.option("icloud"))
        app.waitFor(ICloudTags.SCREEN)
        picture("large-text-icloud")
    }

    /** The content alone: a sheet is a window of its own and does not take the font scale of the harness. */
    @Test
    fun tagSheetWithTheLargestText() {
        rule.setThemedContent(fontScale = 2f, darkTheme = isNight) {
            TagFilterSheetContent(
                tags = listOf(
                    TagFilterUi(TagUi("links", "links"), 2, false), TagFilterUi(TagUi("infrastructure and hosting", "infrastructure"), 12, true),
                    TagFilterUi(TagUi("work", "work"), 5, false),
                ),
                libraryTagCount = 3, activeFilterCount = 1, query = "", onQueryChange = {}, onToggleTag = {}, onClear = {},
            )
        }
        picture("large-text-tags")
    }

    @Test
    fun tablet() {
        app.size = AppHarness.TABLET
        app.start()
        openSettings()
        app.waitFor(SyncTags.SCREEN)
        picture("tablet")
        tap(row("secure"))
        app.waitFor(SettingsTags.SECURE)
        search("key")
        picture("tablet-search")
    }

    private companion object {
        val LIBRARY = GitCoordinates(
            GitRepositoryLocation.parse("https://github.com/me/library"), "main", "x-access-token",
            FakeGitLibrarySetup.DATASET, GitLibraryMode.ENCRYPTED,
        )
    }
}
