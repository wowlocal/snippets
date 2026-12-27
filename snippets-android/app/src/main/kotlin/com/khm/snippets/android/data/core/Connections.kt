package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.core.git.GitCoordinates
import com.khm.snippets.core.git.GitLibraryConnection
import com.khm.snippets.core.git.GitLibraryMode
import java.io.IOException

/** The saved connection as the screens name it. */
fun GitCoordinates.asProvider(): SyncProvider.Git = SyncProvider.Git(displayLocation, branch, mode == GitLibraryMode.PLAIN_TEXT)

/** Null while nothing is saved, or while it cannot be read. Blocks. */
fun GitLibraryConnection.asProvider(): SyncProvider.Git? = try {
    coordinates()?.asProvider()
} catch (_: IOException) {
    null
}
