package com.khm.snippets.android.feature.git

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.nav.Route
import com.khm.snippets.android.ui.components.SnippetsHaptic

/** The device's SSH key on the form. */
@Immutable
sealed interface PublicKeyUi {
    data object Loading : PublicKeyUi

    @Immutable
    data class Available(val line: String) : PublicKeyUi

    /** The Keystore does not answer. */
    data object Unavailable : PublicKeyUi
}

/** What the connected library is, and what is wrong with it (screens-git.md §8.1). */
@Immutable
data class GitSummaryUi(
    val title: UiText,
    val mode: UiText,
    val attention: List<UiText>,
    val status: UiText,
)

/** Which rows §8.2 shows. */
@Immutable
data class GitRowsUi(
    val reconnect: Boolean,
    val secureSetup: Boolean,
    /** `Sync Now` when Git syncs, else `Switch and Sync`. */
    val isActive: Boolean,
    val isSyncing: Boolean,
    val usesSsh: Boolean,
    /** Why the library cannot be removed now; null when it can. */
    val removeBlocked: UiText?,
)

/** @param connected Null while nothing is connected: then the form is the screen. */
@Immutable
data class GitUiState(
    /** What is saved has been read: until then neither the form nor the summary is right. */
    val isLoaded: Boolean = false,
    val connected: GitSummaryUi? = null,
    val rows: GitRowsUi? = null,
    /** The form is open: always without a connection, on demand with one. */
    val showsForm: Boolean = false,
    /** A token is saved for this connection: the field may stay empty. */
    val hasSavedToken: Boolean = false,
    val showsTokenHelp: Boolean = true,
    val publicKey: PublicKeyUi = PublicKeyUi.Loading,
    val flow: GitFlowState = GitFlowState(),
    val card: GitCardUi? = null,
)

sealed interface GitEffect {
    data class OpenPage(val url: String) : GitEffect
    data class Navigate(val route: Route) : GitEffect
    data object OpenSyncSettings : GitEffect
    data object OpenSecuritySettings : GitEffect
    data class Focus(val field: GitField) : GitEffect
    data class ShareText(val text: String) : GitEffect
    data class ShowSnackbar(val request: SnackbarRequest) : GitEffect
    data class Haptic(val haptic: SnippetsHaptic) : GitEffect
}

/** Everything the Git screen can ask for. */
interface GitActions {
    fun onFieldChange(field: GitField, text: String)
    fun onFieldLeft(field: GitField)
    fun onPasteToken(text: String)
    fun onConnect()
    fun onOpenTokenPage()
    fun onOpenDeployKeyPage()
    fun onCopyPublicKey()
    fun onSharePublicKey()
    fun onReconnect()
    fun onSetUpSecureSnippets()
    fun onSyncNow()
    fun onSwitch()
    fun onNewRecoveryCode()
    fun onReplaceKeys()
    fun onToggleChange()
    fun onRemove()
    fun onCardAction(action: GitCardAction)
    fun onCopyCode(code: String)
    fun onAnswer(answer: GitAnswer)
}
