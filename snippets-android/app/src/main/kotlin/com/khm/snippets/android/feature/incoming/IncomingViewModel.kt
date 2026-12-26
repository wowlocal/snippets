package com.khm.snippets.android.feature.incoming

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.IncomingRequest
import com.khm.snippets.android.app.IncomingRequests
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.LibrarySnapshot
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.LibraryCommand
import com.khm.snippets.android.feature.shared.LibraryCommands
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.shared.TransferRequests
import com.khm.snippets.android.feature.shared.libraryErrorText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticIncomingOutcome
import com.khm.snippets.core.diagnostics.DiagnosticIncomingSource
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.interchange.SnippetLinkReview
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Content from outside the app (screens-system.md §2 to §5), one request after the other. Each
 * waits until the library is loaded, a secret screen is answered and a working step has ended;
 * then open sheets and dialogs give way to it.
 *
 * A link changes nothing before the user accepts its review, and what it brings is stored
 * disabled.
 *
 * @param offerLinkCode Takes the code of an `icloud-link`; null in a build without iCloud.
 * @param readClipboard Suspends until the window may read the clipboard, then reads it.
 */
class IncomingViewModel(
    private val library: LibraryRepository,
    private val requests: IncomingRequests,
    private val overlays: Overlays,
    private val recoveryKeys: RecoveryKeyPresenter,
    private val transfers: TransferRequests,
    private val libraryCommands: LibraryCommands,
    private val readClipboard: suspend () -> String?,
    private val diagnostics: Diagnostics,
    private val defaultDispatcher: CoroutineDispatcher,
    private val offerLinkCode: ((String) -> Unit)? = null,
) : ViewModel() {
    private class Pending(val received: SnippetDeepLink.Received, val replaced: Snippet?)

    private val state = MutableStateFlow<IncomingDialog?>(null)
    private val effectChannel = EffectChannel<IncomingEffect>()
    private var pending: Pending? = null

    val dialog: StateFlow<IncomingDialog?> = state.asStateFlow()
    val effects: Flow<IncomingEffect> = effectChannel.flow

    init {
        viewModelScope.launch {
            while (true) {
                val request = requests.next()
                library.snapshot.first { it.availability != LibraryAvailability.Loading }
                recoveryKeys.request.first { it == null }
                overlays.awaitIdle()
                overlays.dismissAll()
                onDismiss()
                handle(request)
            }
        }
    }

    private suspend fun handle(request: IncomingRequest) {
        when (request) {
            is IncomingRequest.Link -> review(request.url)
            is IncomingRequest.SharedText -> create(request)
            is IncomingRequest.Document -> transfers.send(TransferRequest.OpenDocument(request.uri))
            is IncomingRequest.ICloudLinkCode -> {
                val offer = offerLinkCode ?: return
                offer(request.code)
                effectChannel.send(IncomingEffect.OpenICloud)
            }
            // The activity gives it to the sign-in that is waiting for it.
            is IncomingRequest.ICloudCallback -> Unit
            IncomingRequest.NewSnippet -> open(NewSnippet(), focusBody = true)
            IncomingRequest.NewFromClipboard -> {
                val text = readClipboard()
                if (text.isNullOrBlank()) state.value = IncomingDialog.ClipboardEmpty else open(NewSnippet(content = text), focusBody = true)
            }
            IncomingRequest.Search -> {
                effectChannel.send(IncomingEffect.ShowLibrary)
                libraryCommands.send(LibraryCommand.FocusSearch)
            }
        }
    }

    // region Links

    private suspend fun review(url: String) {
        val received = try {
            withContext(defaultDispatcher) { SnippetDeepLink.receive(url) }
        } catch (failure: SnippetDeepLink.Failure) {
            record(if (SnippetDeepLink.canHandle(url)) sourceOf(url) else DiagnosticIncomingSource.UNKNOWN_LINK, DiagnosticIncomingOutcome.REJECTED)
            return showError(R.string.incoming_error_link_title, linkErrorText(failure.error))
        }
        if (isQuarantined()) return showRecoveryRequired()
        val incoming = received.snippet
        val replaced = if (received.kind == SnippetDeepLink.Kind.CREATION) {
            null
        } else {
            SnippetLinkReview.replacementTarget(incoming, ordinary(library.snapshot.value))
        }
        pending = Pending(received, replaced)
        state.value = IncomingDialog.LinkReview(
            LinkReviewUi(
                kind = when {
                    received.kind == SnippetDeepLink.Kind.CREATION -> LinkReviewKind.Create
                    replaced != null -> LinkReviewKind.Replace
                    else -> LinkReviewKind.Import
                },
                replacedName = replaced?.displayName,
                name = incoming.displayName,
                keyword = incoming.normalizedKeyword,
                tags = incoming.tags,
                preview = SnippetLinkReview.contentPreview(incoming.content),
            ),
        )
    }

    fun onAcceptLink() {
        val accepted = pending ?: return onDismiss()
        pending = null
        state.value = null
        viewModelScope.launch {
            val source = if (accepted.received.kind == SnippetDeepLink.Kind.CREATION) DiagnosticIncomingSource.CREATION_LINK else DiagnosticIncomingSource.SHARE_LINK
            val staged = accepted.received.staged
            val result = if (accepted.received.kind == SnippetDeepLink.Kind.CREATION) {
                library.create(NewSnippet(staged.name, staged.content, staged.tags, staged.normalizedKeyword, isEnabled = false))
            } else {
                library.importShared(staged, accepted.replaced)
            }
            when (result) {
                is Outcome.Success -> {
                    record(source, DiagnosticIncomingOutcome.ACCEPTED)
                    show(result.value.toString(), focusBody = false)
                }
                is Outcome.Failure -> {
                    record(
                        source,
                        if (result.error == LibraryError.ChangedSinceReview) DiagnosticIncomingOutcome.LIBRARY_CHANGED else DiagnosticIncomingOutcome.FAILED,
                    )
                    if (result.error == LibraryError.RecoveryRequired) {
                        showRecoveryRequired()
                    } else {
                        showError(R.string.incoming_error_link_title, libraryErrorText(result.error))
                    }
                }
            }
        }
    }

    private fun sourceOf(url: String) =
        if (SnippetDeepLink.isCreationLink(url)) DiagnosticIncomingSource.CREATION_LINK else DiagnosticIncomingSource.SHARE_LINK

    private fun linkErrorText(error: SnippetDeepLink.Error) = uiText(
        when (error) {
            SnippetDeepLink.Error.UNSUPPORTED_URL -> R.string.incoming_error_link_unsupported
            SnippetDeepLink.Error.MISSING_PAYLOAD -> R.string.incoming_error_link_missing
            SnippetDeepLink.Error.UNSUPPORTED_VERSION -> R.string.incoming_error_link_version
            SnippetDeepLink.Error.INVALID_PAYLOAD,
            SnippetDeepLink.Error.CANNOT_ENCODE_PAYLOAD,
            SnippetDeepLink.Error.SECURE_SNIPPET_NOT_SHAREABLE,
            -> R.string.incoming_error_link_malformed
        },
    )

    // endregion

    // region Shared text and new entries

    private suspend fun create(shared: IncomingRequest.SharedText) {
        val text = shared.text.orEmpty()
        if (text.isBlank()) {
            record(DiagnosticIncomingSource.SHARED_TEXT, DiagnosticIncomingOutcome.REJECTED)
            return showError(R.string.incoming_error_empty_title, uiText(R.string.incoming_error_empty))
        }
        if (withContext(defaultDispatcher) { Utf8.encode(text).size } > MAXIMUM_SHARED_BYTES) {
            record(DiagnosticIncomingSource.SHARED_TEXT, DiagnosticIncomingOutcome.REJECTED)
            return showError(R.string.incoming_error_create_title, uiText(R.string.incoming_error_too_large))
        }
        val draft = NewSnippet(name = shared.subject?.takeIf { it.isNotBlank() }.orEmpty(), content = text)
        val id = open(draft, focusBody = false)
        record(DiagnosticIncomingSource.SHARED_TEXT, if (id == null) DiagnosticIncomingOutcome.FAILED else DiagnosticIncomingOutcome.ACCEPTED)
        if (id != null) {
            effectChannel.send(
                IncomingEffect.ShowSnackbar(SnackbarRequest(uiText(R.string.incoming_shared_created), action = SnackbarAction.DiscardCreated(id))),
            )
        }
    }

    private suspend fun open(draft: NewSnippet, focusBody: Boolean): java.util.UUID? {
        if (isQuarantined()) {
            showRecoveryRequired()
            return null
        }
        return when (val result = library.create(draft)) {
            is Outcome.Success -> result.value.also { show(it.toString(), focusBody) }
            is Outcome.Failure -> {
                if (result.error == LibraryError.RecoveryRequired) {
                    showRecoveryRequired()
                } else {
                    showError(R.string.incoming_error_create_title, libraryErrorText(result.error))
                }
                null
            }
        }
    }

    // endregion

    /** `Cancel`, back, or a tap outside. */
    fun onDismiss() {
        pending?.let { abandoned ->
            pending = null
            val source = if (abandoned.received.kind == SnippetDeepLink.Kind.CREATION) DiagnosticIncomingSource.CREATION_LINK else DiagnosticIncomingSource.SHARE_LINK
            record(source, DiagnosticIncomingOutcome.CANCELLED)
        }
        state.value = null
    }

    private fun show(id: String, focusBody: Boolean) {
        libraryCommands.send(LibraryCommand.ShowEverything)
        effectChannel.send(IncomingEffect.OpenEditor(id, focusBody))
    }

    private fun showError(title: Int, message: com.khm.snippets.android.feature.shared.UiText) {
        state.value = IncomingDialog.Error(uiText(title), message)
    }

    private fun showRecoveryRequired() = showError(R.string.error_title_recovery_required, uiText(R.string.incoming_error_recovery))

    private fun isQuarantined() = library.snapshot.value.availability == LibraryAvailability.Quarantined

    private fun ordinary(snapshot: LibrarySnapshot): List<Snippet> = snapshot.entries.filterNot { it.isSecure }.map { it.snippet }

    private fun record(source: DiagnosticIncomingSource, outcome: DiagnosticIncomingOutcome) =
        diagnostics.record(DiagnosticEvent.IncomingContent(source, outcome))

    companion object {
        /** The size one record may have in a Git library (open-questions.md 21). */
        const val MAXIMUM_SHARED_BYTES = 900_000

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                IncomingViewModel(
                    library = container.library,
                    requests = container.incoming,
                    overlays = container.overlays,
                    recoveryKeys = container.recoveryKeys,
                    transfers = container.transfers,
                    libraryCommands = container.libraryCommands,
                    readClipboard = {
                        // Android answers clipboard reads only to a window with focus.
                        container.windowFocus.first { it }
                        container.clipboard.readText()
                    },
                    diagnostics = container.diagnostics,
                    defaultDispatcher = container.dispatchers.default,
                    offerLinkCode = container.iCloudFlow?.let { it::offerCode },
                )
            }
        }
    }
}
