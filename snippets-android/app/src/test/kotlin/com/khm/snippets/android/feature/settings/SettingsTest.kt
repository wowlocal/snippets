package com.khm.snippets.android.feature.settings

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.DiagnosticsError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AppInfo
import com.khm.snippets.android.platform.SCANNER_PARTS
import com.khm.snippets.android.testing.FakeDocuments
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.core.diagnostics.DiagnosticsSummary
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsTest {
    @get:Rule val main = MainDispatcherRule()

    private val catalog = AndroidSettingsCatalog.create(hasDynamicColor = true, SyncOffer(hasICloud = false, hasSnippetsCloud = false), SourceStrings::get)
    private fun titles(query: String) = catalog.search(query).map { it.title }

    private fun TestScope.fakes() = FakeBackends(backgroundScope, testScheduler.monotonicClock())

    private fun home(fakes: FakeBackends, saved: SavedStateHandle = SavedStateHandle()) = SettingsHomeViewModel(
        saved, catalog, fakes.sync, fakes.vault, fakes.settings, fakes.diagnostics, AppInfo("2.0.0", 210, "pkg", "15", 35), FakeTimeFormatter(),
    )

    @Test
    fun theCatalogIsTheDesignsAndFindsRowsByTitlePaneAndKeyword() {
        assertEquals(24, catalog.entries.size)
        assertEquals("Lock Now", titles("lock now").first())
        assertEquals(listOf("Theme"), titles("dark"))
        assertEquals(listOf("Import Library"), titles("raycast"))
        assertEquals(listOf("Git Repository"), titles("deploy key"))
        assertEquals("Export Logs", titles("diagnostics export").first())
        assertTrue(titles("backup").containsAll(listOf("Export Encrypted Backup", "Import Library", "Add Recovery Key")))
        // Every token has to match.
        assertTrue(titles("lock raycast").isEmpty())
        assertTrue(titles("  ").isEmpty())
    }

    @Test
    fun theWallpaperRowIsFoundOnlyWhereItExists() {
        assertEquals(listOf("Use Wallpaper Colors"), titles("material you"))
        assertTrue(AndroidSettingsCatalog.create(hasDynamicColor = false, SyncOffer(false, false), SourceStrings::get).search("material you").isEmpty())
        // A provider the build does not have is not found either.
        assertTrue(catalog.search("icloud").isEmpty())
        assertTrue(catalog.search("snippets cloud").isEmpty())
        assertTrue(catalog.search("recovery kit").isEmpty())
        assertTrue(AndroidSettingsCatalog.create(true, SyncOffer(false, true), SourceStrings::get).search("recovery kit").isNotEmpty())
        assertEquals("Sync Provider", AndroidSettingsCatalog.create(true, SyncOffer(true, false), SourceStrings::get).search("icloud").single().title)
    }

    @Test
    fun rowsShowLiveState() = runTest {
        val fakes = fakes()
        val viewModel = home(fakes)
        fun detail(pane: SettingsPane) = viewModel.uiState.value.rows.getValue(pane).detail
        assertEquals(uiText(R.string.settings_secure_not_set_up), detail(SettingsPane.Secure))
        assertEquals(uiText(R.string.about_version, "2.0.0", 210L), detail(SettingsPane.About))
        fakes.vault.setVault(exists = true)
        fakes.settings.setTheme(ThemePreference.Dark)
        fakes.diagnostics.setSummary(DiagnosticsSummary(1, 1_250_000, isAvailable = true))
        fakes.sync.setStatus(SyncStatus(true, SyncProvider.Git("h/p", "main"), SyncState.NeedsAttention(SyncFailureCode("forbidden"))))
        advanceUntilIdle()
        assertEquals(uiText(R.string.settings_secure_locked), detail(SettingsPane.Secure))
        assertEquals(
            uiText(R.string.settings_appearance_detail, uiText(R.string.appearance_theme_dark), uiText(R.string.settings_colors_snippets)),
            detail(SettingsPane.Appearance),
        )
        assertEquals(UiText.Plural(R.plurals.diagnostics_files, 1, listOf(1, uiText(R.string.size_megabytes, "1.2"))), detail(SettingsPane.Diagnostics))
        assertTrue(viewModel.uiState.value.rows.getValue(SettingsPane.Sync).needsAttention)
        fakes.diagnostics.setSummary(DiagnosticsSummary(0, 0, isAvailable = false))
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.rows.getValue(SettingsPane.Diagnostics).isError)
    }

    @Test
    fun theQuerySurvivesProcessDeathAndResultsKeepTheirTags() = runTest {
        val saved = SavedStateHandle()
        home(fakes(), saved).onQueryChange("recovery key")
        val restored = home(fakes(), saved)
        assertEquals("recovery key", restored.query)
        // The Git row matches through its keywords (deploy key, recovery code), after the titles.
        assertEquals(listOf("add-recovery-key", "restore-with-recovery-key", "git-repository"), restored.results.map { it.key })
        assertEquals(SettingsRowTarget(SettingsRows.ADD_RECOVERY_KEY, SettingsRows.VAULT_STATUS), restored.results.first().target)
    }

    @Test
    fun theSearchOpensEmptyStaysOpenAfterProcessDeathAndForgetsItsQueryWhenClosed() = runTest {
        val saved = SavedStateHandle()
        val viewModel = home(fakes(), saved)
        assertFalse(viewModel.isSearching)
        viewModel.onSearchOpen()
        assertTrue(home(fakes(), saved).isSearching)
        viewModel.onQueryChange("theme")
        assertEquals("theme", home(fakes(), saved).query)
        viewModel.onSearchClose()
        val restored = home(fakes(), saved)
        assertFalse(restored.isSearching)
        assertEquals("", restored.query)
    }

    /** The headings are gone from the screen, and with them nothing from the search. */
    @Test
    fun everyPaneIsInAGroupAndEveryEntryIsFoundByItsTitle() {
        assertEquals(SettingsPane.entries, SettingsSection.entries.flatMap { it.panes })
        for (entry in catalog.entries) assertTrue(entry.title, entry.title in titles(entry.title))
    }

    @Test
    fun exportingLogsIsConfirmedWrittenAndCanBeShared() = runTest {
        val fakes = fakes()
        val documents = FakeDocuments()
        val viewModel = DiagnosticsViewModel(fakes.diagnostics, documents, Overlays())
        viewModel.onExport()
        assertTrue(viewModel.uiState.value.confirmsExport)
        viewModel.onConfirmExport()
        assertFalse(viewModel.uiState.value.confirmsExport)
        assertEquals(DiagnosticsEffect.CreateDocument, viewModel.effects.first())
        viewModel.onDocumentCreated(null)
        viewModel.onDocumentCreated("logs")
        advanceUntilIdle()
        assertTrue("logs" in documents.files)
        val shown = viewModel.effects.first() as DiagnosticsEffect.ShowSnackbar
        assertEquals(SnackbarAction.ShareDocument("logs", "application/x-ndjson"), shown.request.action)
    }

    @Test
    fun aRefusedExportLeavesNoDocumentAndSaysWhy() = runTest {
        val fakes = fakes()
        val documents = FakeDocuments()
        val viewModel = DiagnosticsViewModel(fakes.diagnostics, documents, Overlays())
        fakes.diagnostics.error = DiagnosticsError.InvalidLog
        viewModel.onDocumentCreated("logs")
        advanceUntilIdle()
        assertEquals(listOf("logs"), documents.discarded)
        assertEquals(uiText(R.string.diagnostics_error_invalid), (viewModel.uiState.value.dialog as AppDialog.Error).message)
    }

    @Test
    fun deletingLogsEmptiesTheArchive() = runTest {
        val fakes = fakes()
        val viewModel = DiagnosticsViewModel(fakes.diagnostics, FakeDocuments(), Overlays())
        viewModel.onDelete()
        viewModel.onConfirmDeletion()
        advanceUntilIdle()
        assertEquals(DiagnosticsSummary.Empty, viewModel.summary.value)
    }

    /** Everything the app ships must be named in Open-Source Notices. */
    @Test
    fun everyShippedLibraryHasANotice() {
        // What only a build with the scanner contains needs its notice there.
        val condition = if (SCANNER_PARTS != null) """(?:if \(hasCodeScanner\("\w+"\)\) debug|if \(hasCodeScanner\("\w+"\)\) release)?""" else ""
        val aliases = listOf(File("build.gradle.kts"), File("../core/build.gradle.kts")).flatMap { file ->
            Regex("""^\s*$condition(?:[iI]mplementation|api|runtimeOnly)\((?:platform\()?libs\.([\w.]+)\)""", RegexOption.MULTILINE).findAll(file.readText()).map { it.groupValues[1] }
        }
        val groups = Regex("""^([\w-]+) = \{ group = "([^"]+)"""", RegexOption.MULTILINE).findAll(File("../gradle/libs.versions.toml").readText())
            .associate { it.groupValues[1].replace('-', '.') to it.groupValues[2] }
        val covered = OpenSourceNotices.flatMap { it.groups }
        assertTrue(aliases.size > 10)
        for (alias in aliases) {
            val group = groups.getValue(alias)
            assertTrue("no notice covers $group", covered.any { group == it || group.startsWith("$it.") })
        }
        assertEquals(OpenSourceNotices.size, OpenSourceNotices.map { it.id }.toSet().size)
    }

    /** The debug copy exists for its package name only. */
    @Test
    fun theLauncherShortcutsOfBothBuildTypesAreTheSame() {
        fun shortcuts(sourceSet: String) = File("src/$sourceSet/res/xml/shortcuts.xml").readText().substringAfter("<shortcuts")
        assertEquals(shortcuts("main"), shortcuts("debug").replace("com.khm.snippets.android.debug\"", "com.khm.snippets.android\""))
        assertTrue("targetPackage=\"com.khm.snippets.android\"" in shortcuts("main"))
    }
}
