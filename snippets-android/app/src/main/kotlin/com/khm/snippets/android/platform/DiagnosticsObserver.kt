package com.khm.snippets.android.platform

import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticSyncState
import com.khm.snippets.core.diagnostics.DiagnosticVaultAction
import com.khm.snippets.core.diagnostics.Diagnostics
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Records transitions of the vault session and of sync once, at the one place that sees them all. */
class DiagnosticsObserver(private val diagnostics: Diagnostics) {
    suspend fun observe(vault: Flow<VaultState>, sync: Flow<SyncStatus>) = coroutineScope {
        launch {
            // The state at launch is not an action.
            vault.map(::vaultPhase).distinctUntilChanged().drop(1).collect { phase ->
                when (phase) {
                    true -> diagnostics.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.UNLOCKED))
                    false -> diagnostics.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
                    null -> Unit
                }
            }
        }
        launch {
            sync.map { eventOf(it.state) }.distinctUntilChanged().drop(1).collect(diagnostics::record)
        }
    }

    /** True unlocked, false locked, null for no usable vault. */
    private fun vaultPhase(state: VaultState): Boolean? = when (state) {
        is VaultState.Unlocked -> true
        is VaultState.Locked -> false
        VaultState.NoVault, is VaultState.KeyMissing, is VaultState.Unavailable -> null
    }

    private fun eventOf(state: SyncState): DiagnosticEvent.SyncState = when (state) {
        SyncState.Off -> DiagnosticEvent.SyncState(DiagnosticSyncState.DISABLED)
        SyncState.Starting, SyncState.Syncing -> DiagnosticEvent.SyncState(DiagnosticSyncState.SYNCING)
        is SyncState.Idle -> DiagnosticEvent.SyncState(DiagnosticSyncState.IDLE)
        is SyncState.Offline, is SyncState.WaitingForVault -> DiagnosticEvent.SyncState(DiagnosticSyncState.WAITING)
        is SyncState.CannotStart, is SyncState.NeedsAuthentication, is SyncState.NeedsAttention ->
            DiagnosticEvent.SyncState(DiagnosticSyncState.FAILED)
        is SyncState.Halted -> DiagnosticEvent.SyncState(DiagnosticSyncState.HALTED, state.reason.code)
    }
}
