package com.khm.snippets.android.feature.shared

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/** What the rest of the app asks of the library screen. */
sealed interface LibraryCommand {
    /** Content from outside opened: the query and the tag filters go, so the new entry is listed. */
    data object ShowEverything : LibraryCommand

    /** The `Search` launcher shortcut: the search field with the keyboard up. */
    data object FocusSearch : LibraryCommand

    /** An import finished. */
    data object ScrollToTop : LibraryCommand
}

/** Commands wait here while the library is not composed; its ViewModel takes each one once. */
class LibraryCommands {
    private val channel = Channel<LibraryCommand>(Channel.BUFFERED)

    val flow: Flow<LibraryCommand> = channel.receiveAsFlow()

    fun send(command: LibraryCommand) {
        channel.trySend(command)
    }
}
