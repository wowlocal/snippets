package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.merge.SwiftSemantics
import com.khm.snippets.core.wire.SyncEnvelope

// What the journal asks of envelopes: whether two are one version, which is newest, and
// the clock of a change this device makes.

/**
 * Whether two envelopes are the same version (`SyncJournal.sameVersion`): equal
 * [SyncEnvelope.envelopeHash], or equal as values when either cannot be hashed. This one
 * question decides what is offered, acknowledged, rejected and forgotten.
 *
 * A reconcile asks it for every record of the library, so the hash is the last resort:
 * members that are part of the hashed bytes and differ mean "no", and two envelopes
 * spelled exactly alike have the same bytes and mean "yes".
 */
internal fun sameVersion(first: SyncEnvelope?, second: SyncEnvelope?): Boolean {
    if (first === second) return true
    if (first == null || second == null) return false
    if (first.id != second.id || first.schemaVersion != second.schemaVersion ||
        first.secure != second.secure || first.deleted != second.deleted ||
        first.hlc.wallMs != second.hlc.wallMs || first.hlc.counter != second.hlc.counter
    ) {
        return false
    }
    if (spelledAlike(first, second)) return true
    val firstHash = hashOrNull(first)
    val secondHash = hashOrNull(second)
    return if (firstHash != null && secondHash != null) firstHash == secondHash else SwiftSemantics.envelopesEqual(first, second)
}

/**
 * Whether two secure envelopes are one version under two seals: every member is the same,
 * the keyed hash of the body among them, and only the ciphertext differs. That happens to
 * conflict copies, which every device that sees the conflict makes and seals for itself.
 */
internal fun sameExceptSeal(first: SyncEnvelope?, second: SyncEnvelope?): Boolean {
    val mine = first?.fields ?: return false
    val theirs = second?.fields ?: return false
    return first.secure && second.secure && SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY in first.x &&
        first.id == second.id && first.hlc == second.hlc && first.origin == second.origin &&
        first.schemaVersion == second.schemaVersion && spelledAlike(first.x, second.x) && mine.copy(content = theirs.content) == theirs
}

internal fun hashOrNull(envelope: SyncEnvelope): String? = try {
    envelope.envelopeHash()
} catch (_: CanonicalJson.Failure) {
    null
}

/** Whether every member that reaches the canonical bytes is identical, down to the bits of a number. */
private fun spelledAlike(first: SyncEnvelope, second: SyncEnvelope): Boolean {
    if (first.origin != second.origin || first.hlc.device != second.hlc.device) return false
    val mine = first.fields
    val theirs = second.fields
    if (mine !== theirs) {
        if (mine == null || theirs == null) return false
        if (mine.isEnabled != theirs.isEnabled || mine.isPinned != theirs.isPinned ||
            mine.createdAt.toRawBits() != theirs.createdAt.toRawBits() ||
            mine.updatedAt.toRawBits() != theirs.updatedAt.toRawBits() ||
            mine.name != theirs.name || mine.keyword != theirs.keyword || mine.tags != theirs.tags ||
            !mine.contentEquals(theirs)
        ) {
            return false
        }
    }
    return spelledAlike(first.x, second.x)
}

private fun spelledAlike(first: Map<String, JsonValue>, second: Map<String, JsonValue>): Boolean {
    if (first === second) return true
    if (first.size != second.size) return false
    for ((key, value) in first) if (!spelledAlike(value, second[key] ?: return false)) return false
    return true
}

private fun spelledAlike(first: JsonValue, second: JsonValue): Boolean = when (first) {
    is JsonValue.Object -> second is JsonValue.Object && spelledAlike(first.members, second.members)
    is JsonValue.Array ->
        second is JsonValue.Array && first.elements.size == second.elements.size &&
            first.elements.indices.all { spelledAlike(first.elements[it], second.elements[it]) }
    // `0.0 == -0.0`, and the two are written differently.
    is JsonValue.Real -> second is JsonValue.Real && first.value.toRawBits() == second.value.toRawBits()
    else -> first == second
}

/** Swift's `==` on two optional envelopes. */
internal fun equalEnvelopes(first: SyncEnvelope?, second: SyncEnvelope?): Boolean =
    if (first == null || second == null) first == null && second == null else SwiftSemantics.envelopesEqual(first, second)

/** The live envelope with the highest clock, the earlier argument on a tie; tombstones do not count. */
internal fun newestLive(vararg envelopes: SyncEnvelope?): SyncEnvelope? {
    var newest: SyncEnvelope? = null
    for (envelope in envelopes) {
        if (envelope == null || envelope.deleted) continue
        if (newest == null || newest.hlc < envelope.hlc) newest = envelope
    }
    return newest
}

/** A clock for a change made now that comes after everything in [evidence]. */
internal fun clockAfter(evidence: List<Hlc>, deviceId: String, now: Double): Hlc =
    HlcGenerator(deviceId, evidence.maxOrNull()) { AppleTime.hlcMillis(now) }.send()
