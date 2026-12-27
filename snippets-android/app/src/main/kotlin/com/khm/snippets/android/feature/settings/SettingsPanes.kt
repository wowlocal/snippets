package com.khm.snippets.android.feature.settings

import com.khm.snippets.android.R
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.nav.SettingsAboutRoute
import com.khm.snippets.android.nav.SettingsAppearanceRoute
import com.khm.snippets.android.nav.SettingsBackupRoute
import com.khm.snippets.android.nav.SettingsDestination
import com.khm.snippets.android.nav.SettingsDiagnosticsRoute
import com.khm.snippets.android.nav.SettingsSecureRoute
import com.khm.snippets.android.nav.SettingsSyncRoute
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.core.settings.SettingsCatalog
import com.khm.snippets.core.settings.SettingsNavigationSection
import com.khm.snippets.core.settings.SettingsScreen
import com.khm.snippets.core.settings.SettingsSearchEntry

/** The panes of Settings, in the order of the list. [key] is the row's test tag. */
enum class SettingsPane(val titleRes: Int, val key: String, val icon: SnippetsIcon, val route: SettingsDestination) {
    Sync(R.string.settings_sync, "sync", SnippetsIcon.Sync, SettingsSyncRoute),
    Secure(R.string.settings_secure, "secure", SnippetsIcon.Lock, SettingsSecureRoute),
    Backup(R.string.settings_backup, "backup", SnippetsIcon.HardDrive, SettingsBackupRoute),
    Appearance(R.string.settings_appearance, "appearance", SnippetsIcon.Palette, SettingsAppearanceRoute),
    Diagnostics(R.string.settings_diagnostics, "diagnostics", SnippetsIcon.Troubleshoot, SettingsDiagnosticsRoute),
    About(R.string.settings_about, "about", SnippetsIcon.Info, SettingsAboutRoute),
}

/**
 * The groups of the Settings list (screens-settings-data.md §1.1). Space separates them on the
 * screen; their titles are what the search index calls them.
 */
enum class SettingsSection(val titleRes: Int, val panes: List<SettingsPane>) {
    Library(R.string.settings_section_library, listOf(SettingsPane.Sync, SettingsPane.Secure, SettingsPane.Backup)),
    General(R.string.settings_section_general, listOf(SettingsPane.Appearance)),
    Support(R.string.settings_section_support, listOf(SettingsPane.Diagnostics, SettingsPane.About)),
}

/** Row keys (`settings.row.<key>`): what a search result scrolls to and flashes. */
object SettingsRows {
    const val PROVIDER = "provider"
    const val SYNC_ENABLED = "sync-enabled"
    const val SYNC_STATUS = "status"
    const val SYNC_NOW = "sync-now"
    const val SYNC_RECOVERY = "recovery"
    const val BACKGROUND_SYNC = "background"
    const val HELD_SNIPPET = "held-snippet"
    const val VAULT_STATUS = "vault-status"
    const val KEY_STORAGE = "key-storage"
    const val GIT_SETUP = "git-setup"
    const val ICLOUD_SETUP = "icloud-setup"
    const val GIT_RECOVERY = "git-recovery"
    const val LOCK_NOW = "lock-now"
    const val ADD_RECOVERY_KEY = "add-recovery-key"
    const val RESTORE = "restore"
    const val REMOVE_VAULT = "remove-vault"
    const val FACT_LOCKING = "fact-locking"
    const val FACT_COPYING = "fact-copying"
    const val FACT_SCREEN = "fact-screen"
    const val IMPORT = "import"
    const val EXPORT = "export"
    const val ENCRYPTED_BACKUP = "encrypted-backup"
    const val THEME = "theme"
    const val DYNAMIC_COLOR = "dynamic-color"
    const val LOGS = "logs"
    const val EXPORT_LOGS = "export-logs"
    const val DELETE_LOGS = "delete-logs"
    const val VERSION = "version"
    const val GITHUB = "github"
    const val LICENSE = "license"
    const val NOTICES = "notices"
}

/** Test tags of the Settings screens that are not rows. */
object SettingsTags {
    const val SCREEN = "settings.screen"
    const val SEARCH = "settings.search"
    const val SEARCH_OPEN = "settings.search.open"
    const val SEARCH_CLOSE = "settings.search.close"
    const val SEARCH_CLEAR = "settings.search.clear"
    const val SEARCH_HEADER = "settings.search.header"
    const val SEARCH_EMPTY = "settings.search.empty"
    const val SECURE = "settings.secure"
    const val BACKUP = "settings.backup"
    const val BACKUP_FOOTER = "settings.backup.footer"
    const val APPEARANCE = "settings.appearance"
    const val DIAGNOSTICS = "settings.diagnostics"
    const val ABOUT = "settings.about"
    const val NOTICES = "settings.notices"
    const val ABOUT_ICON = "about.icon"
    const val ABOUT_NAME = "about.name"
    const val ABOUT_VERSION = "about.version"
    const val RESTORE_SCREEN = "secure.restore"
    const val RESTORE_FIELD = "secure.restore.field"
    const val RESTORE_SUBMIT = "secure.restore.submit"
    const val DIALOG_REMOVE_VAULT = "dialog.remove-vault"
    const val DIALOG_EXPORT_LOGS = "dialog.export-logs"
    const val DIALOG_DELETE_LOGS = "dialog.delete-logs"

    fun theme(name: String): String = "settings.theme.${name.lowercase()}"

    /** @param key The lower-case title with hyphens. */
    fun result(key: String): String = "settings.search.result.$key"
    fun notice(id: String): String = "notices.item.$id"
}

/** Where a search result leads: [rowKey], or [fallbackKey] when that row is not shown now. */
data class SettingsRowTarget(val rowKey: String, val fallbackKey: String? = null)

/** A pane as the search index sees it: its title is searched with every row of it. */
class SettingsPaneTitle(val pane: SettingsPane, override val title: String) : SettingsScreen

/**
 * The searchable vocabulary of Settings (screens-settings-data.md §2): fixed product terms, never
 * user content. The titles are the rows' own string resources.
 */
object AndroidSettingsCatalog {
    private class Row(val titleRes: Int, val pane: SettingsPane, val keywords: String, val target: SettingsRowTarget)

    /**
     * @param hasDynamicColor Android 12+: the wallpaper row exists.
     * @param offer A provider this build does not have is not found either.
     */
    fun create(hasDynamicColor: Boolean, offer: SyncOffer, title: (Int) -> String): SettingsCatalog<SettingsRowTarget, SettingsPaneTitle> {
        val screens = SettingsPane.entries.associateWith { SettingsPaneTitle(it, title(it.titleRes)) }
        val rows = ROWS.filter {
            (hasDynamicColor || it.target.rowKey != SettingsRows.DYNAMIC_COLOR) &&
                (SyncProviderKind.SnippetsCloud in offer || it.titleRes != R.string.settings_search_cloud)
        }
        return SettingsCatalog(
            navigationSections = SettingsSection.entries.map { section ->
                SettingsNavigationSection(title(section.titleRes), section.panes.map(screens::getValue))
            },
            entries = rows.map { row ->
                val screen = screens.getValue(row.pane)
                val providers = if (row.titleRes == R.string.settings_search_provider) providerKeywords(offer) else emptyList()
                SettingsSearchEntry(row.target, title(row.titleRes), screen.title, screen, row.keywords.split(", ") + providers)
            },
        )
    }

    private fun providerKeywords(offer: SyncOffer): List<String> = buildList {
        if (SyncProviderKind.ICloud in offer) addAll(listOf("icloud", "apple"))
        if (SyncProviderKind.SnippetsCloud in offer) add("snippets cloud")
    }

    private val ROWS = listOf(
        Row(
            R.string.settings_search_provider, SettingsPane.Sync,
            "backend, git, github, gitlab, gitea, gitverse, repository", SettingsRowTarget(SettingsRows.PROVIDER),
        ),
        Row(
            R.string.settings_search_git, SettingsPane.Sync,
            "token, access token, ssh, deploy key, branch, recovery code", SettingsRowTarget(SettingsRows.PROVIDER),
        ),
        Row(
            R.string.settings_search_cloud, SettingsPane.Sync,
            "snippets cloud, account key, sign in, recovery kit, device", SettingsRowTarget(SettingsRows.PROVIDER),
        ),
        Row(R.string.settings_search_sync_library, SettingsPane.Sync, "enable, turn on, local only", SettingsRowTarget(SettingsRows.SYNC_ENABLED)),
        Row(R.string.settings_search_sync_status, SettingsPane.Sync, "last sync, state, health", SettingsRowTarget(SettingsRows.SYNC_STATUS)),
        Row(
            R.string.settings_search_sync_now, SettingsPane.Sync, "refresh, upload, download",
            SettingsRowTarget(SettingsRows.SYNC_NOW, SettingsRows.SYNC_STATUS),
        ),
        Row(
            R.string.settings_search_sync_recovery, SettingsPane.Sync, "review, resume, reset, account",
            SettingsRowTarget(SettingsRows.SYNC_RECOVERY, SettingsRows.SYNC_STATUS),
        ),
        Row(R.string.vault_status_title, SettingsPane.Secure, "vault, protected, locked", SettingsRowTarget(SettingsRows.VAULT_STATUS)),
        Row(R.string.vault_key_storage_title, SettingsPane.Secure, "keystore, device, key", SettingsRowTarget(SettingsRows.KEY_STORAGE)),
        Row(
            R.string.settings_search_vault_setup, SettingsPane.Secure, "vault, create, password",
            SettingsRowTarget(SettingsRows.GIT_SETUP, SettingsRows.VAULT_STATUS),
        ),
        Row(R.string.vault_lock_now, SettingsPane.Secure, "vault, secure", SettingsRowTarget(SettingsRows.LOCK_NOW, SettingsRows.VAULT_STATUS)),
        Row(
            R.string.vault_add_recovery_key, SettingsPane.Secure, "backup, offline, vault",
            SettingsRowTarget(SettingsRows.ADD_RECOVERY_KEY, SettingsRows.VAULT_STATUS),
        ),
        Row(
            R.string.vault_restore, SettingsPane.Secure, "recover, vault, key",
            SettingsRowTarget(SettingsRows.RESTORE, SettingsRows.VAULT_STATUS),
        ),
        Row(
            R.string.vault_remove, SettingsPane.Secure, "forget, delete local, vault",
            SettingsRowTarget(SettingsRows.REMOVE_VAULT, SettingsRows.VAULT_STATUS),
        ),
        Row(R.string.backup_import, SettingsPane.Backup, "json, restore, file, raycast", SettingsRowTarget(SettingsRows.IMPORT)),
        Row(R.string.backup_export, SettingsPane.Backup, "json, plain text, file", SettingsRowTarget(SettingsRows.EXPORT)),
        Row(R.string.backup_encrypted, SettingsPane.Backup, "archive, password, restore", SettingsRowTarget(SettingsRows.ENCRYPTED_BACKUP)),
        Row(R.string.appearance_theme, SettingsPane.Appearance, "dark, light, system", SettingsRowTarget(SettingsRows.THEME)),
        Row(R.string.appearance_dynamic, SettingsPane.Appearance, "dynamic color, material you", SettingsRowTarget(SettingsRows.DYNAMIC_COLOR)),
        Row(R.string.diagnostics_logs, SettingsPane.Diagnostics, "diagnostics, storage, retention", SettingsRowTarget(SettingsRows.LOGS)),
        Row(R.string.settings_search_export_logs, SettingsPane.Diagnostics, "diagnostics, support, jsonl", SettingsRowTarget(SettingsRows.EXPORT_LOGS)),
        Row(R.string.settings_search_delete_logs, SettingsPane.Diagnostics, "clear, privacy, diagnostics", SettingsRowTarget(SettingsRows.DELETE_LOGS)),
        Row(R.string.settings_search_version, SettingsPane.About, "about, app, release", SettingsRowTarget(SettingsRows.VERSION)),
        Row(R.string.settings_search_project, SettingsPane.About, "github, source, mit", SettingsRowTarget(SettingsRows.GITHUB)),
        Row(R.string.about_notices, SettingsPane.About, "licenses, third party, fonts", SettingsRowTarget(SettingsRows.NOTICES)),
    )
}
