package com.khm.snippets.android.feature.git

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.nav.SettingsSecureRoute
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.platform.sync.GitFlowStore
import com.khm.snippets.android.platform.sync.GitFormDraft
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.core.git.GitConnectionStatus
import com.khm.snippets.core.git.GitHostGuide
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRemote
import com.khm.snippets.core.git.GitRemoteConfigurationException
import com.khm.snippets.core.git.GitRepositoryLocation
import com.khm.snippets.core.git.GitSecureSnippetsStatus
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSetupForm
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * GIT (screens-git.md): the form, the connected library and its rows. What runs belongs to
 * [GitFlow]; this is its view, and it can be made again at any moment.
 *
 * The address, branch and user name survive everything ([GitFlowStore]); the token lives here and
 * nowhere else until the library is connected.
 */
class GitViewModel(
    savedState: SavedStateHandle,
    private val setup: GitLibrarySetup,
    private val flow: GitFlow,
    private val sync: SyncController,
    private val switcher: ProviderSwitcher,
    private val offer: SyncOffer,
    private val store: GitFlowStore,
    private val clipboard: ClipboardService,
    private val time: TimeFormatter,
    private val io: CoroutineDispatcher,
    private val appScope: CoroutineScope,
) : ViewModel(), GitActions {
    /** What is known of the saved connection. */
    private data class Local(
        val isLoaded: Boolean = false,
        val connection: GitConnectionStatus? = null,
        /** Nothing is connected because what was saved is damaged. */
        val isConnectionLost: Boolean = false,
        val isEditing: Boolean = false,
        val showsTokenHelp: Boolean = true,
        val publicKey: PublicKeyUi = PublicKeyUi.Loading,
    )

    var repository by mutableStateOf("")
        private set
    var branch by mutableStateOf(DEFAULT_BRANCH)
        private set
    var username by mutableStateOf("")
        private set
    var token by mutableStateOf("")
        private set

    /** What is wrong with a field, under it. */
    private val errors = mutableStateMapOf<GitField, UiText>()

    /** The address is an SSH one: no user name and no token, but this device's key. */
    val usesSsh: Boolean get() = GitHostGuide.looksLikeSsh(repository)
    val showsUsername: Boolean
        get() = !usesSsh && (username.isNotEmpty() || errors.containsKey(GitField.Username) || GitHostGuide.defaultUsername(repository) == null)
    val hostName: String get() = GitHostGuide.hostName(repository)
    val tokenPage: String? get() = GitHostGuide.tokenPage(repository)
    val deployKeyPage: String? get() = GitHostGuide.deployKeyPage(repository)

    private val local = MutableStateFlow(Local())
    private val edited = HashSet<GitField>()
    private val effectChannel = EffectChannel<GitEffect>()
    private var draftJob: Job? = null
    private var helpJob: Job? = null

    val effects: Flow<GitEffect> = effectChannel.flow

    val uiState: StateFlow<GitUiState> = combine(local, flow.state, sync.status, ::state)
        .stateIn(viewModelScope, SharingStarted.Eagerly, state(local.value, flow.state.value, sync.status.value))

    init {
        // Not when the same screen comes back after the system took its activity.
        if (savedState.get<Boolean>(KEY_OPENED) != true) flow.onScreenOpened()
        savedState[KEY_OPENED] = true
        viewModelScope.launch {
            restoreForm()
            refresh()
            local.update { it.copy(isLoaded = true) }
        }
        viewModelScope.launch {
            // Sync may have stopped on something, or gone elsewhere.
            sync.status.map { Triple(it.isEnabled, it.provider, it.state) }.distinctUntilChanged().drop(1).collect { refresh() }
        }
        viewModelScope.launch {
            flow.state.map { it.connections }.distinctUntilChanged().drop(1).collect { onConnectionChanged() }
        }
        viewModelScope.launch {
            flow.state.map { it.isRunning }.distinctUntilChanged().drop(1).collect { running -> if (!running) refresh() }
        }
        viewModelScope.launch {
            flow.state.map { it.changedBranch }.distinctUntilChanged().collect { changed ->
                if (changed == null) return@collect
                branch = changed
                flow.onBranchTaken()
            }
        }
        viewModelScope.launch {
            flow.state.map { it.problem }.distinctUntilChanged().collect { problem -> if (problem != null) onProblem(problem) }
        }
    }

    fun errorOf(field: GitField): UiText? = errors[field]

    // region The form

    override fun onFieldChange(field: GitField, text: String) {
        when (field) {
            GitField.Repository -> repository = text
            GitField.Branch -> branch = text
            GitField.Username -> username = text
            GitField.Token -> token = text
        }
        edited += field
        errors -= field
        if (field == GitField.Repository) {
            // An address can turn from one kind into the other while it is typed.
            errors.clear()
            onAddressChanged()
        }
        if (field != GitField.Token) saveDraft()
    }

    /** Checked when the field is left after it was edited, never while it is typed. */
    override fun onFieldLeft(field: GitField) {
        if (field !in edited) return
        if (field == GitField.Repository) completeAddress()
        val failure = check(field)
        // An empty field is not wrong yet; Connect says so.
        if (failure != null && textOf(field).isNotBlank()) errors[field] = GitFailureText.message(failure)
    }

    override fun onPasteToken(text: String) = onFieldChange(GitField.Token, text.trim())

    /** A missing `https://` is added, so what is saved and shown is the address that is used. */
    private fun completeAddress() {
        val typed = repository.trim()
        val isBare = typed.isNotEmpty() && "://" !in typed && !GitHostGuide.looksLikeSsh(typed)
        repository = if (isBare && '.' in typed.substringBefore('/')) "https://$typed" else typed
    }

    private fun textOf(field: GitField): String = when (field) {
        GitField.Repository -> repository
        GitField.Branch -> branch
        GitField.Username -> username
        GitField.Token -> token
    }

    /** What the setup would say about this field: the same rules, before anything is sent. */
    private fun check(field: GitField): GitSetupFailure? = when (field) {
        GitField.Repository -> try {
            GitRepositoryLocation.parse(repository, setup.allowsLoopback)
            null
        } catch (_: GitRemoteConfigurationException) {
            GitSetupFailure.InvalidUrl()
        }
        GitField.Branch -> if (GitRemote.isValidBranch(branch.trim())) null else GitSetupFailure.InvalidBranch()
        GitField.Username -> {
            val name = username.trim().ifEmpty { GitHostGuide.defaultUsername(repository).orEmpty() }
            if (usesSsh || GitRemote.isValidUsername(name)) null else GitSetupFailure.InvalidUsername()
        }
        GitField.Token -> when {
            usesSsh || GitRemote.isValidToken(token.trim()) -> null
            // An empty field keeps the saved token; whether it fits this address the setup knows.
            token.isBlank() && uiState.value.hasSavedToken -> null
            else -> GitSetupFailure.MissingToken()
        }
    }

    override fun onConnect() {
        if (flow.state.value.isRunning) return
        completeAddress()
        val failures = GitField.entries.mapNotNull { field -> check(field)?.let { field to it } }
        errors.clear()
        if (failures.isNotEmpty()) {
            flow.clearResult()
            for ((field, failure) in failures) errors[field] = GitFailureText.message(failure)
            return reject(failures.first().first)
        }
        flow.connect(GitSetupForm(repository, branch.trim(), username.trim(), token.trim()))
    }

    private fun reject(field: GitField) {
        effectChannel.send(GitEffect.Haptic(SnippetsHaptic.ValidationFailed))
        effectChannel.send(GitEffect.Focus(field))
    }

    /** A failure that belongs to a field goes there; the rest is the problem card's. */
    private fun onProblem(problem: GitProblem) {
        when (val place = GitFailureText.place(problem, offer.hasChoice)) {
            is GitFailurePlace.Field -> {
                errors[place.field] = place.message
                if (uiState.value.connected != null) local.update { it.copy(isEditing = true) }
                reject(place.field)
            }
            is GitFailurePlace.Card -> if (place.marksToken) errors[GitField.Token] = uiText(R.string.git_error_title_authentication)
        }
    }

    private fun saveDraft() {
        val draft = GitFormDraft(repository, branch, username).takeIf { it.repository.isNotBlank() }
        draftJob?.cancel()
        // The last keystroke before leaving counts too, so not in this ViewModel's scope.
        draftJob = appScope.launch {
            delay(DRAFT_DELAY_MILLIS)
            withContext(io) { store.draft = draft }
        }
    }

    private suspend fun restoreForm() {
        val draft = withContext(io) { store.draft }
        val saved = if (draft == null) readable { setup.savedForm() } else null
        // Whatever was typed while this was read stays.
        if (repository.isNotEmpty()) return
        repository = draft?.repository ?: saved?.repository.orEmpty()
        branch = draft?.branch ?: saved?.branch ?: DEFAULT_BRANCH
        username = shownUsername(draft?.username ?: saved?.username.orEmpty())
        onAddressChanged()
    }

    /** The name every token of a host takes is not something the user has entered. */
    private fun shownUsername(name: String): String = if (name == GitHostGuide.defaultUsername(repository)) "" else name

    private suspend fun onConnectionChanged() {
        draftJob?.cancel()
        token = ""
        edited.clear()
        errors.clear()
        repository = ""
        username = ""
        local.update { it.copy(isEditing = false) }
        restoreForm()
        refresh()
    }

    private fun onAddressChanged() {
        if (usesSsh) loadPublicKey()
        helpJob?.cancel()
        helpJob = viewModelScope.launch {
            val address = repository
            val shows = readable { setup.showsTokenHelp(address) } ?: true
            local.update { it.copy(showsTokenHelp = shows) }
        }
    }

    // endregion

    // region This device's key

    private fun loadPublicKey() {
        if (local.value.publicKey is PublicKeyUi.Available) return
        viewModelScope.launch {
            val key = readable { setup.devicePublicKey() }
            local.update { it.copy(publicKey = key?.let(PublicKeyUi::Available) ?: PublicKeyUi.Unavailable) }
        }
    }

    override fun onOpenTokenPage() {
        tokenPage?.let { effectChannel.send(GitEffect.OpenPage(it)) }
    }

    override fun onOpenDeployKeyPage() {
        deployKeyPage?.let { effectChannel.send(GitEffect.OpenPage(it)) }
    }

    override fun onCopyPublicKey() {
        val key = (local.value.publicKey as? PublicKeyUi.Available)?.line ?: return
        clipboard.copyOrdinary(key)
        effectChannel.send(GitEffect.Haptic(SnippetsHaptic.CopySucceeded))
        if (!clipboard.showsSystemCopyConfirmation) {
            effectChannel.send(GitEffect.ShowSnackbar(SnackbarRequest(uiText(R.string.git_ssh_copied))))
        }
    }

    override fun onSharePublicKey() {
        (local.value.publicKey as? PublicKeyUi.Available)?.let { effectChannel.send(GitEffect.ShareText(it.line)) }
    }

    // endregion

    // region Rows and cards

    override fun onReconnect() = flow.reconnect()

    override fun onSetUpSecureSnippets() = flow.setUpSecureSnippets()

    override fun onSyncNow() {
        flow.clearResult()
        viewModelScope.launch { sync.syncNow() }
    }

    override fun onSwitch() {
        flow.clearResult()
        switcher.request(SyncProviderKind.Git)
    }

    override fun onNewRecoveryCode() = flow.newRecoveryCode()

    override fun onReplaceKeys() = flow.replaceKeys()

    /** Folding the form away abandons what was typed into it: Reconnect uses what is saved. */
    override fun onToggleChange() {
        val opens = !local.value.isEditing
        flow.clearResult()
        local.update { it.copy(isEditing = opens) }
        if (!opens) {
            viewModelScope.launch {
                draftJob?.cancel()
                withContext(io) { store.draft = null }
                onConnectionChanged()
            }
        }
    }

    override fun onRemove() = flow.remove()

    override fun onCardAction(action: GitCardAction) {
        when (action) {
            GitCardAction.TryAgain -> repeat()
            GitCardAction.ConnectAgain, GitCardAction.CheckAgain, GitCardAction.EnterRecoveryCode, GitCardAction.ReviewHostKey -> connectAgain()
            GitCardAction.EnterToken -> edit(GitField.Token)
            GitCardAction.EditAddress, GitCardAction.ChangeAddress -> edit(GitField.Repository)
            GitCardAction.ChangeConnection -> edit(if (usesSsh) GitField.Repository else GitField.Token)
            GitCardAction.OpenTokenPage -> onOpenTokenPage()
            GitCardAction.OpenDeployKeyPage -> onOpenDeployKeyPage()
            GitCardAction.CopyPublicKey -> onCopyPublicKey()
            GitCardAction.Reconnect -> if (local.value.connection == null) connectAgain() else onReconnect()
            GitCardAction.OpenSyncSettings -> effectChannel.send(GitEffect.OpenSyncSettings)
            GitCardAction.SyncNow -> onSyncNow()
            GitCardAction.OpenSecureSnippets -> effectChannel.send(GitEffect.Navigate(SettingsSecureRoute))
            GitCardAction.SetUpSecureSnippets -> onSetUpSecureSnippets()
            GitCardAction.SwitchAndSync -> onSwitch()
            GitCardAction.NewRecoveryCode -> onNewRecoveryCode()
            GitCardAction.OpenSecuritySettings -> effectChannel.send(GitEffect.OpenSecuritySettings)
        }
    }

    /** The operation that failed, once more. */
    private fun repeat() {
        when (flow.state.value.problem?.operation) {
            GitOperation.NewCode -> onNewRecoveryCode()
            GitOperation.ReplaceKeys -> onReplaceKeys()
            GitOperation.SecureSetup -> onSetUpSecureSnippets()
            GitOperation.Remove -> onRemove()
            GitOperation.Connect, null -> connectAgain()
        }
    }

    /** With the form if that is what was used, else with the saved connection. */
    private fun connectAgain() {
        if (local.value.connection != null && !local.value.isEditing) onReconnect() else onConnect()
    }

    private fun edit(field: GitField) {
        if (local.value.connection != null) local.update { it.copy(isEditing = true) }
        effectChannel.send(GitEffect.Focus(field))
    }

    override fun onCopyCode(code: String) = clipboard.copyOrdinary(code)

    override fun onAnswer(answer: GitAnswer) = flow.answer(answer)

    // endregion

    // region State

    private suspend fun refresh() {
        val connection = try {
            setup.status()
        } catch (_: GitSetupFailure) {
            // Storage does not answer: what was known is still the best there is.
            return
        }
        local.update {
            // The missing token is what the form is for, so it is there without being asked for.
            it.copy(
                connection = connection,
                isConnectionLost = connection == null && setup.isConnectionLost,
                isEditing = connection != null && (it.isEditing || connection.needsToken && !it.isLoaded),
            )
        }
    }

    private suspend fun <T> readable(read: suspend () -> T?): T? = try {
        read()
    } catch (_: GitSetupFailure) {
        null
    }

    private fun state(local: Local, flow: GitFlowState, status: SyncStatus): GitUiState {
        val connection = local.connection
        return GitUiState(
            isLoaded = local.isLoaded,
            connected = connection?.let { summary(it, status) },
            rows = connection?.let { rows(it, status) },
            showsForm = connection == null || local.isEditing,
            hasSavedToken = connection != null && !connection.coordinates.usesSsh && connection.hasCredential,
            showsTokenHelp = local.showsTokenHelp,
            publicKey = local.publicKey,
            flow = flow,
            card = card(local, flow, status),
        )
    }

    private fun summary(connection: GitConnectionStatus, status: SyncStatus): GitSummaryUi {
        val coordinates = connection.coordinates
        val isPlain = coordinates.mode == GitLibraryMode.PLAIN_TEXT
        return GitSummaryUi(
            title = uiText(R.string.git_summary_title, coordinates.displayLocation, coordinates.branch),
            mode = uiText(
                when {
                    isPlain && coordinates.usesSsh -> R.string.git_summary_plain_ssh
                    isPlain -> R.string.git_summary_plain_https
                    coordinates.usesSsh -> R.string.git_summary_encrypted_ssh
                    else -> R.string.git_summary_encrypted_https
                },
            ),
            attention = buildList {
                if (!connection.hasLibraryKey) add(uiText(R.string.git_attention_no_key))
                if (connection.needsToken) add(uiText(R.string.git_attention_no_token))
                when (connection.secureSnippets) {
                    GitSecureSnippetsStatus.NEEDS_SETUP -> add(uiText(R.string.git_attention_secure_setup))
                    GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE -> add(uiText(R.string.git_attention_secure_locked))
                    GitSecureSnippetsStatus.READY, GitSecureSnippetsStatus.UNAVAILABLE -> Unit
                }
            },
            status = if (connection.isActive) SyncPresentation.sentence(status, time) else uiText(R.string.git_not_syncing_yet),
        )
    }

    private fun rows(connection: GitConnectionStatus, status: SyncStatus) = GitRowsUi(
        reconnect = connection.needsReconnect,
        secureSetup = connection.secureSnippets == GitSecureSnippetsStatus.NEEDS_SETUP ||
            connection.secureSnippets == GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE,
        isActive = connection.isActive,
        isSyncing = connection.isActive && status.state == SyncState.Syncing,
        usesSsh = connection.coordinates.usesSsh,
        removeBlocked = if (connection.isActive) {
            uiText(if (offer.hasChoice) R.string.git_row_remove_blocked_switch else R.string.git_row_remove_blocked)
        } else {
            null
        },
    )

    /** At most one card: what just failed, then a code that was lost, then what stopped sync. */
    private fun card(local: Local, flow: GitFlowState, status: SyncStatus): GitCardUi? {
        val connection = local.connection
        if (flow.isRunning) return null
        flow.problem?.let { problem ->
            return (GitFailureText.place(problem, offer.hasChoice) as? GitFailurePlace.Card)?.card
        }
        if (connection == null) return if (local.isConnectionLost) GitFailureText.connectionLost() else null
        if (flow.isCodeUnseen) return GitFailureText.codeNotShown()
        if (!connection.isActive) return null
        val code = when (val state = status.state) {
            is SyncState.NeedsAuthentication -> state.code
            is SyncState.NeedsAttention -> state.code
            else -> return null
        }
        return GitFailureText.runtimeCard(code, connection.coordinates.usesSsh, offer.hasChoice)
    }

    // endregion

    companion object {
        private const val DEFAULT_BRANCH = "main"
        private const val KEY_OPENED = "git.opened"
        private const val DRAFT_DELAY_MILLIS = 300L

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                GitViewModel(
                    createSavedStateHandle(),
                    container.gitSetup, container.gitFlow, container.sync, container.switcher, container.offer, container.gitFlowStore,
                    container.clipboard, container.timeFormatter, container.dispatchers.io, container.appScope,
                )
            }
        }
    }
}
