package com.khm.snippets.android.feature.sync

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.HeldSnippet
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.LibrarySnapshot
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.feature.cloud.CloudFlow
import com.khm.snippets.android.feature.cloud.CloudMaintenance
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.nav.Route
import com.khm.snippets.android.nav.SettingsSyncCloudRoute
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.nav.SettingsSyncICloudRoute
import com.khm.snippets.android.nav.SyncReviewRoute
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.core.cloud.CloudAccountState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** SET-SYNC and SHEET-PROVIDER (screens-settings-data.md §3). */
class SyncSettingsViewModel(
    private val sync: SyncController,
    private val offer: SyncOffer,
    private val iCloud: StateFlow<ICloudState>?,
    private val library: LibraryRepository,
    private val switcher: ProviderSwitcher,
    private val time: TimeFormatter,
    overlays: Overlays,
    private val cloud: StateFlow<CloudAccountState>? = null,
    private val cloudFlow: CloudFlow? = null,
) : ViewModel() {
    private data class Local(val isWorking: Boolean = false, val isChoosing: Boolean = false)

    private val local = MutableStateFlow(Local())
    private val effectChannel = EffectChannel<SyncSettingsEffect>()

    val effects: Flow<SyncSettingsEffect> = effectChannel.flow

    val uiState: StateFlow<SyncSettingsUiState> = combine(sync.status, local, iCloud ?: flowOf(null), library.snapshot, cloud ?: flowOf(null), ::state)
        .stateIn(viewModelScope, SharingStarted.Eagerly, state(sync.status.value, local.value, iCloud?.value, library.snapshot.value, cloud?.value))

    init {
        viewModelScope.launch { overlays.dismissals.collect { onDismissChooser() } }
    }

    fun onProvider() = if (offer.hasChoice) choose() else open(SettingsSyncGitRoute)

    fun onEnabledChange(enabled: Boolean) {
        val provider = sync.status.value.provider
        when {
            !enabled -> viewModelScope.launch {
                effectChannel.send(
                    if (switcher.turnOff()) {
                        SyncSettingsEffect.Haptic(SnippetsHaptic.ToggledOff)
                    } else {
                        SyncSettingsEffect.ShowSnackbar(SnackbarRequest(uiText(R.string.sync_turn_off_failed)))
                    },
                )
            }
            // The switch moves when the switch-over has succeeded, not now.
            provider != null -> switcher.request(provider.kind)
            else -> onProvider()
        }
    }

    fun onAction() {
        when (val row = uiState.value.action) {
            SyncActionRow.SyncNow -> work { sync.syncNow() }
            is SyncActionRow.Recovery ->
                if (row.action.needsConfirmation) open(SyncReviewRoute) else work { recover(row.action) }
            SyncActionRow.None -> Unit
        }
    }

    fun onHeldSnippet(id: String) = effectChannel.send(SyncSettingsEffect.OpenSnippet(id))

    private suspend fun recover(action: SyncRecoveryAction) {
        val failed = sync.performRecovery(action) is Outcome.Failure
        if (failed && library.snapshot.value.availability == LibraryAvailability.Quarantined) {
            effectChannel.send(SyncSettingsEffect.ShowSnackbar(SnackbarRequest(uiText(R.string.snackbar_still_unreadable))))
        }
    }

    // region Provider chooser

    fun onDismissChooser() {
        local.value = local.value.copy(isChoosing = false)
    }

    fun onChoose(kind: SyncProviderKind) {
        onDismissChooser()
        val status = sync.status.value
        val isElsewhere = status.connections.of(kind) != null && status.provider?.kind != kind
        if (isElsewhere) switcher.request(kind) else open(routeOf(kind))
    }

    /** Its questions and what goes wrong are shown by the screen of the account. */
    fun onMaintenance(maintenance: CloudMaintenance) {
        onDismissChooser()
        when (maintenance) {
            CloudMaintenance.Reset -> cloudFlow?.resetUnreadable()
            CloudMaintenance.RetrySignOut -> cloudFlow?.retryCleanup()
            CloudMaintenance.SignOut -> cloudFlow?.disconnect()
        }
        open(SettingsSyncCloudRoute)
    }

    private fun choose() {
        local.value = local.value.copy(isChoosing = true)
    }

    // endregion

    private fun open(route: Route) = effectChannel.send(SyncSettingsEffect.Open(route))

    private fun work(block: suspend () -> Unit) {
        if (local.value.isWorking) return
        local.value = local.value.copy(isWorking = true)
        viewModelScope.launch {
            try {
                block()
            } finally {
                local.value = local.value.copy(isWorking = false)
            }
        }
    }

    private fun state(status: SyncStatus, local: Local, iCloud: ICloudState?, library: LibrarySnapshot, cloud: CloudAccountState?): SyncSettingsUiState {
        val recovery = status.recoveryAction
        return SyncSettingsUiState(
            provider = when (val provider = status.provider) {
                null -> uiText(R.string.sync_sheet_provider_none)
                is SyncProvider.Git -> uiText(R.string.sync_provider_git_location, provider.location)
                else -> SyncPresentation.providerName(provider)
            },
            providerIcon = SyncPresentation.providerIcon(status.provider),
            isEnabled = status.isEnabled,
            enabledDetail = uiText(enabledDetail(status.provider)),
            status = SyncPresentation.sentence(status, time),
            statusNeedsAttention = status.needsAttention,
            action = when {
                recovery != null -> SyncActionRow.Recovery(
                    recovery, uiText(SyncPresentation.recoveryTitle(recovery)),
                    SyncReviewContent.explanation(recovery, status.provider, (status.state as? SyncState.Halted)?.reason),
                )
                status.canSyncManually -> SyncActionRow.SyncNow
                else -> SyncActionRow.None
            },
            isWorking = local.isWorking || status.isEnabled && status.state == SyncState.Syncing,
            held = status.heldSnippets.map { held(it, library) },
            options = if (local.isChoosing) offer.kinds.map { option(it, status, iCloud) } else null,
            maintenance = CloudMaintenance.of(cloud),
        )
    }

    private fun held(held: HeldSnippet, library: LibrarySnapshot): HeldSnippetUi {
        val entry = library.entry(held.id)
        return HeldSnippetUi(
            key = held.id.toString(),
            name = entry?.let { UiText.Raw(it.displayName) } ?: uiText(R.string.sync_held_elsewhere),
            reason = uiText(SyncPresentation.holdReason(held.reason)),
            snippetId = entry?.id?.toString(),
        )
    }

    private fun enabledDetail(provider: SyncProvider?): Int = when {
        provider == null -> R.string.sync_enabled_none
        provider is SyncProvider.Git && provider.isPlainText -> R.string.sync_enabled_plain_text
        SyncProviderKind.SnippetsCloud in offer -> R.string.sync_enabled_several
        provider == SyncProvider.ICloud -> R.string.sync_enabled_icloud
        else -> R.string.sync_enabled_git
    }

    private fun option(kind: SyncProviderKind, status: SyncStatus, iCloud: ICloudState?): ProviderOptionUi {
        val connection = status.connections.of(kind)
        val isCurrent = status.provider?.kind == kind
        return when (kind) {
            SyncProviderKind.ICloud -> ProviderOptionUi(
                kind, uiText(R.string.sync_chooser_icloud),
                uiText(
                    when {
                        (iCloud as? ICloudState.Linked)?.needsSignIn == true -> R.string.sync_chooser_icloud_signed_out
                        connection != null -> R.string.sync_chooser_icloud_linked
                        else -> R.string.sync_chooser_icloud_detail
                    },
                ),
                SnippetsIcon.Cloud, isCurrent, SyncTags.option("icloud"),
            )
            SyncProviderKind.Git -> ProviderOptionUi(
                kind, uiText(R.string.sync_chooser_git),
                connection?.let(SyncPresentation::destination) ?: uiText(R.string.sync_chooser_not_connected),
                SnippetsIcon.Commit, isCurrent, SyncTags.option("git"),
            )
            SyncProviderKind.SnippetsCloud -> ProviderOptionUi(
                kind, uiText(R.string.sync_chooser_cloud),
                (connection as? SyncProvider.SnippetsCloud)?.libraryId?.let { uiText(R.string.sync_chooser_cloud_detail, it) }
                    ?: uiText(R.string.sync_chooser_not_connected),
                SnippetsIcon.Cloud, isCurrent, SyncTags.option("cloud"),
            )
        }
    }

    companion object {
        fun routeOf(kind: SyncProviderKind): Route = when (kind) {
            SyncProviderKind.ICloud -> SettingsSyncICloudRoute
            SyncProviderKind.Git -> SettingsSyncGitRoute
            SyncProviderKind.SnippetsCloud -> SettingsSyncCloudRoute
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SyncSettingsViewModel(
                    container.sync, container.offer, container.iCloud?.state, container.library, container.switcher,
                    container.timeFormatter, container.overlays, container.snippetsCloud?.state, container.cloudFlow,
                )
            }
        }
    }
}
