package com.khm.snippets.core.icloud

import com.khm.snippets.core.sync.transport.SyncCursor

/**
 * What a place in the zone's feed is, and how it is written into a [SyncCursor]
 * (`docs/spec/05-icloud.md` §5.3). **Experiment E4 may correct this file**, together with
 * [CloudKitErrorWords.mayMeanStaleCursor].
 *
 * | Cursor | The read it belongs to |
 * |---|---|
 * | none | the first read, from the beginning |
 * | `ck1n:<syncToken>` | that first read, not finished |
 * | `ck1f:<syncToken>` | a full read that replaces a cursor that is no longer valid, not finished |
 * | `ck1:<syncToken>` | what changed since |
 *
 * The first read is marked while it goes on because a physical deletion means nothing to a
 * device that never had the record, and data loss to one that did.
 */
internal class CloudKitPosition(val reading: Reading, val syncToken: String?) {

    enum class Reading(val prefix: String) {
        FIRST("ck1n:"),
        FULL("ck1f:"),
        CHANGES("ck1:"),
    }

    /** The cursor for a page of this read that ended at [syncToken]. */
    fun next(syncToken: String, moreComing: Boolean): SyncCursor =
        SyncCursor((if (moreComing) reading else Reading.CHANGES).prefix + syncToken)

    companion object {
        val BEGINNING = CloudKitPosition(Reading.FIRST, null)
        val RESTART = CloudKitPosition(Reading.FULL, null)

        /** A cursor in another form was not issued here: the feed is read again from the beginning. */
        fun of(cursor: SyncCursor?): CloudKitPosition {
            val text = cursor?.rawValue ?: return BEGINNING
            val reading = Reading.entries.firstOrNull { text.startsWith(it.prefix) } ?: return RESTART
            return text.removePrefix(reading.prefix).ifEmpty { null }?.let { CloudKitPosition(reading, it) } ?: RESTART
        }
    }
}
