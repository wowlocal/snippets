package com.khm.snippets.android.feature.settings

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.AppearanceSettings
import com.khm.snippets.android.data.DiagnosticsArchive
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AppInfo
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.core.diagnostics.DiagnosticsSummary
import com.khm.snippets.core.settings.SettingsCatalog
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** One match of the Settings search. */
@Immutable
data class SettingsResultUi(val key: String, val title: String, val paneTitle: String, val pane: SettingsPane, val target: SettingsRowTarget)

/** The supporting text of one row of the Settings list. */
@Immutable
data class SettingsRowUi(val detail: UiText, val needsAttention: Boolean = false, val isError: Boolean = false)

@Immutable
data class SettingsHomeUiState(val rows: Map<SettingsPane, SettingsRowUi> = emptyMap())

/** SET and SET-SEARCH: the live state of every pane, and the search over the fixed vocabulary. */
class SettingsHomeViewModel(
    private val savedState: SavedStateHandle,
    private val catalog: SettingsCatalog<SettingsRowTarget, SettingsPaneTitle>,
    sync: SyncController,
    vault: SecureVault,
    settings: AppSettings,
    diagnostics: DiagnosticsArchive,
    private val app: AppInfo,
    private val time: TimeFormatter,
) : ViewModel() {
    /** Snapshot state, so typing never waits; kept while a result is open and after process death. */
    var query: String by mutableStateOf(savedState.get<String>(KEY_QUERY).orEmpty())
        private set

    /** The search field is open. Kept like the [query]. */
    var isSearching: Boolean by mutableStateOf(savedState.get<Boolean>(KEY_SEARCHING) ?: query.isNotEmpty())
        private set

    /** The matches of [query], best first. The vocabulary is small enough to search on every key. */
    val results: List<SettingsResultUi>
        get() = catalog.search(query).map { entry ->
            SettingsResultUi(resultKey(entry.title), entry.title, entry.destination.title, entry.destination.pane, entry.rowId)
        }

    val uiState: StateFlow<SettingsHomeUiState> =
        combine(sync.status, vault.state, settings.appearance, diagnostics.summary, ::state).stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            state(sync.status.value, vault.state.value, settings.appearance.value, diagnostics.summary.value),
        )

    fun onQueryChange(text: String) {
        query = text
        savedState[KEY_QUERY] = text
    }

    fun onSearchOpen() = setSearching(true)

    fun onSearchClose() {
        onQueryChange("")
        setSearching(false)
    }

    private fun setSearching(open: Boolean) {
        isSearching = open
        savedState[KEY_SEARCHING] = open
    }

    private fun state(sync: SyncStatus, vault: VaultState, appearance: AppearanceSettings, logs: DiagnosticsSummary) = SettingsHomeUiState(
        mapOf(
            SettingsPane.Sync to SettingsRowUi(SyncPresentation.sentence(sync, time), needsAttention = sync.needsAttention),
            SettingsPane.Secure to SettingsRowUi(
                uiText(
                    when (vault) {
                        VaultState.NoVault -> R.string.settings_secure_not_set_up
                        is VaultState.Unlocked -> R.string.settings_secure_unlocked
                        is VaultState.Locked, is VaultState.KeyMissing, is VaultState.Unavailable -> R.string.settings_secure_locked
                    },
                ),
            ),
            SettingsPane.Backup to SettingsRowUi(uiText(R.string.settings_backup_detail)),
            SettingsPane.Appearance to SettingsRowUi(
                uiText(
                    R.string.settings_appearance_detail,
                    uiText(themeName(appearance.theme)),
                    uiText(if (appearance.useDynamicColor) R.string.settings_colors_wallpaper else R.string.settings_colors_snippets),
                ),
            ),
            SettingsPane.Diagnostics to SettingsRowUi(logsText(logs), isError = !logs.isAvailable),
            SettingsPane.About to SettingsRowUi(uiText(R.string.about_version, app.versionName, app.versionCode)),
        ),
    )

    companion object {
        private const val KEY_QUERY = "settings.query"
        private const val KEY_SEARCHING = "settings.searching"

        /** `settings.search.result.<key>`: the lower-case title with hyphens. */
        fun resultKey(title: String): String = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

        fun factory(container: AppContainer, title: (Int) -> String): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsHomeViewModel(
                    savedState = createSavedStateHandle(),
                    catalog = AndroidSettingsCatalog.create(container.platform.hasDynamicColor, container.offer, title),
                    sync = container.sync,
                    vault = container.vault,
                    settings = container.settings,
                    diagnostics = container.diagnosticsArchive,
                    app = container.app,
                    time = container.timeFormatter,
                )
            }
        }
    }
}

internal fun themeName(theme: ThemePreference): Int = when (theme) {
    ThemePreference.System -> R.string.appearance_theme_system
    ThemePreference.Light -> R.string.appearance_theme_light
    ThemePreference.Dark -> R.string.appearance_theme_dark
}

/** `37 files, 1.2 MB`, or that the folder cannot be used. */
internal fun logsText(logs: DiagnosticsSummary): UiText =
    if (logs.isAvailable) {
        UiText.Plural(R.plurals.diagnostics_files, logs.fileCount, listOf(logs.fileCount, byteSize(logs.byteCount)))
    } else {
        uiText(R.string.diagnostics_unavailable)
    }

/** Decimal units with one digit, as the system's own storage settings show sizes. */
internal fun byteSize(bytes: Long): UiText {
    fun oneDigit(value: Double) = java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(value)
    return when {
        bytes < KILOBYTE -> uiText(R.string.size_bytes, bytes)
        bytes < MEGABYTE -> uiText(R.string.size_kilobytes, oneDigit(bytes / KILOBYTE.toDouble()))
        else -> uiText(R.string.size_megabytes, oneDigit(bytes / MEGABYTE.toDouble()))
    }
}

private const val KILOBYTE = 1_000L
private const val MEGABYTE = 1_000_000L
