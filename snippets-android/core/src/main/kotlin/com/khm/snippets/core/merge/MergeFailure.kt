package com.khm.snippets.core.merge

/**
 * What the merge layer refuses. The first two are Swift's `SyncMerge.EnvelopeFailure`;
 * the others exist only here and are stated at their declarations.
 *
 * Canonical JSON failures are not wrapped: where Swift lets a `CanonicalJSON.Failure`
 * escape from `mergeEnvelopeOutcome` (a number in `x` that is not finite, a body that is
 * not UTF-8), the same [com.khm.snippets.core.canonical.CanonicalJson.Failure] escapes here.
 *
 * The engine treats every one of these as "stop without applying anything"
 * (`localLibraryQuarantined` in Swift). No message carries any snippet text.
 *
 * Instances compare by case.
 */
sealed class MergeFailure(message: String) : Exception(message) {

    /**
     * `EnvelopeFailure.malformedContentConflict`: a reserved conflict member is not what
     * this build wrote or can preserve, an input or an output is over the wire budget, or
     * a losing body cannot be turned into a copy or a variant.
     */
    class MalformedContentConflict :
        MergeFailure("a content-conflict snapshot is malformed or cannot be preserved safely")

    /**
     * `EnvelopeFailure.unresolvedContentConflictDeletion`: a tombstone would win over a
     * record that still carries a losing body nobody has filed yet.
     */
    class UnresolvedContentConflictDeletion :
        MergeFailure("the unresolved content conflicts must be preserved before this record is deleted")

    /**
     * Only from [EnvelopeMerge.mergeOfAnySize]: the survivor cannot carry the losing sealed
     * body, because it would have more of them than one record may. Nothing is wrong with
     * either side.
     */
    class ConflictTooLarge : MergeFailure("the losing versions do not fit into one record")

    /**
     * Base, local and remote do not all describe one record.
     *
     * **Not in Swift**, which merges such a triple as if the ids agreed (the survivor
     * takes the local id). Linux refuses it (`Failure::MismatchedIdentity` in
     * `snippets-linux/src/merge.rs`), and so does this port: every caller looks the three
     * up by one id, so a mismatch is a bug upstream and merging through it would file one
     * record's body under another's id.
     */
    class MismatchedIdentity : MergeFailure("the records to merge have different identities")

    override fun equals(other: Any?): Boolean = other != null && other.javaClass == javaClass

    override fun hashCode(): Int = javaClass.hashCode()
}
