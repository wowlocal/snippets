package com.khm.snippets.android.data

/**
 * A record that stands in the way of an import, which is then refused as a whole
 * (`SnippetStore.preflightImportMerge`, `core.backup.BackupMerge.Conflict`). At most
 * [MAXIMUM_REPORTED] are reported. Names are display names: for the screen, never for a log.
 */
sealed interface ImportConflict {
    /** The file holds one id twice. */
    data class DuplicateId(val firstName: String, val secondName: String) : ImportConflict

    /** The file holds one keyword twice. */
    data class DuplicateKeyword(val keyword: String, val firstName: String, val secondName: String) : ImportConflict

    /** An ordinary entry would become the plaintext twin of a secure one. */
    data class IdIsSecure(val incomingName: String) : ImportConflict
    data class KeywordIsSecure(val incomingName: String, val keyword: String, val secureName: String) : ImportConflict

    /** The id matches one entry and the keyword another. */
    data class KeywordIsTaken(val incomingName: String, val idMatchName: String, val keyword: String, val ownerName: String) : ImportConflict

    /** A secure entry of a backup has the id of an ordinary one here. */
    data class SecureIdIsOrdinary(val incomingName: String, val ordinaryName: String) : ImportConflict

    /** A secure entry of a backup uses a keyword that belongs to another entry here. */
    data class SecureKeywordIsTaken(val incomingName: String, val keyword: String, val ownerName: String) : ImportConflict

    /** An ordinary entry of a backup uses a keyword of a secure one here. */
    data class KeywordBelongsToSecure(val keyword: String, val secureName: String) : ImportConflict

    /** A secure entry of a backup uses a keyword of an ordinary one here. */
    data class KeywordBelongsToOrdinary(val keyword: String, val ordinaryName: String) : ImportConflict

    companion object {
        const val MAXIMUM_REPORTED = 8
    }
}
