package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.WireIdentity
import com.khm.snippets.core.wire.WireRecord

/** Judges a wire key by one record of the library. */
fun interface ICloudKeyCheck {

    enum class Verdict {
        /** The seal opens. What is inside does not matter: a newer app version may have written it. */
        OPENS,

        /** The seal was made with another key, or was altered. */
        REFUSED,

        /** Not a seal this build knows, so it says nothing about the key. */
        UNKNOWN_FORMAT,
    }

    /** @throws Exception when the platform's cipher does not work; that is no verdict either. */
    fun judge(record: WireRecord): Verdict

    companion object {
        /** The check for the key inside [sealer], which must be the one the engine seals with. */
        fun of(sealer: BlobSealer) = ICloudKeyCheck { record ->
            try {
                sealer.open(record.blobBytes, WireIdentity(record.id, record.rev, record.deleted)).fill(0)
                Verdict.OPENS
            } catch (_: SnippetCrypto.Failure.AuthenticationFailed) {
                Verdict.REFUSED
            } catch (_: SnippetCrypto.Failure.MalformedPadding) {
                Verdict.OPENS   // The tag was right.
            } catch (_: SnippetCrypto.Failure.MalformedEnvelope) {
                Verdict.UNKNOWN_FORMAT
            } catch (_: SnippetCrypto.Failure.UnsupportedWireVersion) {
                Verdict.UNKNOWN_FORMAT
            }
        }
    }
}
