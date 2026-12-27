package com.khm.snippets.core.icloud

/** The names an existing library uses (`CloudKitSchema` in `snippets/Sync/CloudKitRecordMapping.swift`). None may change. */
object CloudKitSchema {
    const val CONTAINER = "iCloud.com.khm.snippets"

    /** Holds the library. Android reads and saves records in it, and never creates, deletes or empties it. */
    const val LIBRARY_ZONE = "SnippetLibrary"

    /** Holds one link file for ten minutes (`docs/spec/05-icloud.md` §7.2). Experiment E6: shipped Apple apps ignore it. */
    const val LINK_ZONE = "SnippetLink"
    const val LINK_RECORD = "link"
    const val LINK_REV = "link-v1"

    const val RECORD_TYPE = "SnippetRecord"
    const val REV = "rev"
    const val DELETED = "deleted"
    const val BLOB = "blob"
}

/** Which of the container's two databases a build talks to. They hold different data and need different API tokens. */
enum class CloudKitEnvironment(val rawValue: String) {
    DEVELOPMENT("development"),
    PRODUCTION("production"),
}
