package com.khm.snippets.android.feature.sync

/** Test tags of the Sync pane, the provider chooser and the switch dialogs. */
object SyncTags {
    const val SCREEN = "settings.sync"
    const val PROVIDER_SHEET = "provider.sheet"
    const val PROVIDER_TITLE = "provider.title"
    const val PROVIDER_MESSAGE = "provider.message"
    const val PROVIDER_MAINTENANCE = "provider.maintenance"
    const val DIALOG_SWITCH = "dialog.switch"
    const val DIALOG_SWITCH_PROGRESS = "dialog.switch-progress"
    const val DIALOG_SWITCH_ATTENTION = "dialog.switch-attention"
    const val SWITCH_NO_PHASES = "dialog.switch-progress.message"

    /** @param provider `icloud`, `git` or `cloud`. */
    fun option(provider: String): String = "provider.option.$provider"
}
