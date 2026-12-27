package com.khm.snippets.android.feature.incoming

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText

/** What a received link would do. */
enum class LinkReviewKind { Create, Import, Replace }

/**
 * LINK-REVIEW (screens-system.md §3.2). Nothing was stored yet.
 *
 * @param replacedName The entry that accepting replaces, for [LinkReviewKind.Replace].
 * @param keyword Without the backslash; empty for none.
 * @param preview The trimmed content, cut to 280 characters; empty when there is none.
 */
@Immutable
data class LinkReviewUi(
    val kind: LinkReviewKind,
    val replacedName: String?,
    val name: String,
    val keyword: String,
    val tags: List<String>,
    val preview: String,
) {
    override fun toString(): String = "LinkReviewUi(kind=$kind)"
}

@Immutable
sealed interface IncomingDialog {
    @Immutable
    data class LinkReview(val review: LinkReviewUi) : IncomingDialog

    @Immutable
    data class Error(val title: UiText, val message: UiText) : IncomingDialog

    /** `dialog/clipboard-empty`, for the launcher shortcut. */
    @Immutable
    data object ClipboardEmpty : IncomingDialog
}

sealed interface IncomingEffect {
    /** The library, then [id] in the editor. */
    data class OpenEditor(val id: String, val focusBody: Boolean) : IncomingEffect
    data object ShowLibrary : IncomingEffect

    /** `settings/sync/icloud`, for a link code. */
    data object OpenICloud : IncomingEffect
    data class ShowSnackbar(val request: SnackbarRequest) : IncomingEffect
}
