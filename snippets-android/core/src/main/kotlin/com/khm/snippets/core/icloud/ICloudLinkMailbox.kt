package com.khm.snippets.core.icloud

import kotlin.coroutines.cancellation.CancellationException

/**
 * Where an Apple device leaves the link file: the record `link` in a zone of its own, which
 * exists for ten minutes at most (`docs/spec/05-icloud.md` §7.2, §7.4).
 *
 * Failures are [CloudKitFailure]s, and the two of [ICloudLinkFile.Failure] and [Expired] that
 * concern the record.
 */
class ICloudLinkMailbox(private val client: CloudKitWebClient) {

    /** The file is older than ten minutes, or its age cannot be told. The Apple device has to make a new code. */
    class Expired : Exception("the link file has expired")

    /** A file as it was found. Holds ciphertext only. */
    class Letter internal constructor(val file: ByteArray, internal val changeTag: String) {
        override fun toString(): String = "Letter(${file.size} bytes)"
    }

    /**
     * The file, or `null` when no Apple device has left one.
     *
     * Its age is the difference of two times that Apple's servers gave; neither device's clock
     * is asked.
     */
    @Throws(CloudKitFailure::class, Expired::class, ICloudLinkFile.Failure::class)
    suspend fun read(): Letter? {
        val lookup = try {
            client.lookup(CloudKitSchema.LINK_ZONE, null, listOf(CloudKitSchema.LINK_RECORD))
        } catch (refused: CloudKitFailure.Refused) {
            if (refused.error.kind == CloudKitErrorKind.ZONE_NOT_FOUND || refused.error.kind == CloudKitErrorKind.NOT_FOUND) return null
            throw refused
        }
        val result = lookup.results.singleOrNull() ?: throw CloudKitFailure.InvalidAnswer()
        if (result.error != null) {
            if (result.error.kind == CloudKitErrorKind.ZONE_NOT_FOUND || result.error.kind == CloudKitErrorKind.NOT_FOUND) return null
            throw CloudKitFailure.Refused(result.error)
        }
        val record = result.record?.takeIf { it.name == CloudKitSchema.LINK_RECORD } ?: throw CloudKitFailure.InvalidAnswer()
        if (record.isDeleted) return null
        val rev = record.rev ?: throw ICloudLinkFile.Failure.InvalidFile()
        if (rev != CloudKitSchema.LINK_REV) throw ICloudLinkFile.Failure.UnsupportedVersion()
        if (!isFresh(record.modifiedAtMillis, lookup.serverTimeMillis)) throw Expired()
        val file = record.blob ?: throw ICloudLinkFile.Failure.InvalidFile()
        return Letter(file, record.changeTag?.takeIf { it.isNotEmpty() } ?: throw ICloudLinkFile.Failure.InvalidFile())
    }

    /**
     * Removes the file after its keys were stored; a newer file that has taken its place
     * stays. Never fails: what is left is a file whose code is used up, and the Apple device
     * removes it when its ten minutes are over.
     */
    suspend fun consume(letter: Letter) {
        try {
            client.removeLink(letter.changeTag)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: CloudKitFailure) {
            // See above.
        }
    }

    internal companion object {
        const val LIFETIME_MILLIS = 600_000L

        /** `modified` has milliseconds and `Date` has seconds, from two machines. */
        const val CLOCK_TOLERANCE_MILLIS = 60_000L

        fun isFresh(modifiedAtMillis: Long?, serverTimeMillis: Long?): Boolean {
            if (modifiedAtMillis == null || serverTimeMillis == null) return false
            return serverTimeMillis - modifiedAtMillis in -CLOCK_TOLERANCE_MILLIS..LIFETIME_MILLIS
        }
    }
}
