package com.khm.snippets.core.icloud

import com.khm.snippets.core.wire.WireRecord

/**
 * How much fits into one record, one request and one answer.
 * **Experiment E8 may correct this file, and no other place holds such a number.**
 */
internal object CloudKitLimits {

    /** What Apple devices store and accept at most (`CloudKitSchema.maxBlobBytes`). A record above it stops their feed. */
    const val MAXIMUM_BLOB_BYTES = 900_000

    /** What this device sends at most. The same until E8 says that 1.2 MB of base64 is refused. Never above [MAXIMUM_BLOB_BYTES]. */
    const val MAXIMUM_SENT_BLOB_BYTES = MAXIMUM_BLOB_BYTES

    /** `CloudKitTransport.maxRecordsPerRequest` and `maxBytesPerRequest`. */
    const val MAXIMUM_RECORDS_PER_REQUEST = 200
    const val MAXIMUM_BLOB_BYTES_PER_REQUEST = 1_500_000

    /** An answer above this is not read: it would not fit beside its parsed form on a small phone. */
    const val MAXIMUM_ANSWER_BYTES = 8L * 1024 * 1024

    /**
     * Records asked for per page. A page that comes back larger than [MAXIMUM_ANSWER_BYTES]
     * is asked for again with the next, smaller number; the last one fits whatever the
     * records hold.
     */
    val PAGE_SIZES = listOf(MAXIMUM_RECORDS_PER_REQUEST, 40, 5)

    /**
     * [records] in order, cut into requests. An id appears at most once per request, so that
     * an answer can be matched by record name.
     */
    fun batches(records: List<WireRecord>): List<List<WireRecord>> {
        val batches = ArrayList<List<WireRecord>>()
        var current = ArrayList<WireRecord>()
        var bytes = 0L
        for (record in records) {
            val full = current.size >= MAXIMUM_RECORDS_PER_REQUEST ||
                current.isNotEmpty() && bytes + record.blobByteCount > MAXIMUM_BLOB_BYTES_PER_REQUEST
            if (full || current.any { it.id == record.id }) {
                batches.add(current)
                current = ArrayList()
                bytes = 0
            }
            current.add(record)
            bytes += record.blobByteCount
        }
        if (current.isNotEmpty()) batches.add(current)
        return batches
    }
}
