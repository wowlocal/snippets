package com.khm.snippets.android.feature.shared

import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncSwitchPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The dialogs of a provider switch (screens-settings-data.md §5). */
sealed interface SwitchState {
    val provider: SyncProvider

    /** `dialog/switch`. @param from The provider sync leaves; null while sync is off. */
    data class Confirm(override val provider: SyncProvider, val from: SyncProvider?, val snippetCount: Int) : SwitchState

    /** `dialog/switch-progress`. @param phase Null until, or unless, the switch reports one. */
    data class Running(override val provider: SyncProvider, val phase: SyncSwitchPhase? = null) : SwitchState

    /** `dialog/switch-attention`: the switch did not end in sync. Nothing was deleted. */
    data class NeedsAttention(override val provider: SyncProvider, val error: SyncError) : SwitchState
}

/**
 * Asks for, runs and reports a switch of the sync provider. It lives as long as the process and
 * is drawn by the app shell, because several screens start one and none of them may take it along
 * when it closes.
 */
class ProviderSwitcher(
    private val sync: SyncController,
    private val library: LibraryRepository,
    private val overlays: Overlays,
    private val scope: CoroutineScope,
) {
    private val current = MutableStateFlow<SwitchState?>(null)
    private val completed = MutableSharedFlow<SyncProvider>(extraBufferCapacity = 1)

    val state: StateFlow<SwitchState?> = current.asStateFlow()

    /** A switch ended in sync: to be announced, nothing more. */
    val finished: SharedFlow<SyncProvider> = completed.asSharedFlow()

    init {
        scope.launch { overlays.dismissals.collect { dismiss() } }
    }

    /** Opens `dialog/switch` for a provider that is connected and not already syncing. */
    fun request(kind: SyncProviderKind) {
        val status = sync.status.value
        val provider = status.connections.of(kind) ?: status.provider?.takeIf { it.kind == kind } ?: return
        if (status.isActive(kind) || current.value is SwitchState.Running) return
        current.value = SwitchState.Confirm(
            provider = provider,
            from = status.provider.takeIf { status.isEnabled },
            snippetCount = library.snapshot.value.counts.total,
        )
    }

    fun confirm() {
        val provider = (current.value as? SwitchState.Confirm)?.provider ?: return
        current.value = SwitchState.Running(provider)
        scope.launch {
            val result = overlays.whileWorking {
                sync.switchTo(provider.kind) { phase ->
                    current.update { if (it is SwitchState.Running) it.copy(phase = phase) else it }
                }
            }
            when (result) {
                is Outcome.Success -> {
                    current.value = null
                    completed.tryEmit(provider)
                }
                is Outcome.Failure -> current.value = SwitchState.NeedsAttention(provider, result.error)
            }
        }
    }

    /** `Cancel` and `OK`. A running switch is not dismissed. */
    fun dismiss() = current.update { if (it is SwitchState.Running) it else null }
}
