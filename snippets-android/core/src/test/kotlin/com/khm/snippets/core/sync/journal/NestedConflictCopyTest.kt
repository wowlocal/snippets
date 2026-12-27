package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.wire.SyncEnvelope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A conflict copy that carries the sealed losing version of a conflict of its own, as the journal orders it. */
class NestedConflictCopyTest {
    private val outer = PlainConflict()
    private val inner = SecureConflict(sourceId = outer.copy.id)
    private val sealed = sealedCopy(inner)
    private val nested: SyncEnvelope = outer.copy.withExtension(inner.variant.extensionKey, inner.carrier)
    private val library = libraryOf(outer.source, nested)
    private val established = SyncBase(journalEstablished = true)

    private fun SyncJournal.read(confirmed: SyncBase = established) =
        reconcileDependencies(library, confirmed).reconcile(library, confirmed, DEVICE_B, time(1.0))

    /** As an earlier version froze it: with the losing version inside. */
    private fun frozenWithIt() = SyncJournal.EMPTY.stageConflictDependency(outer.source, listOf(nested))

    private fun snapshot(journal: SyncJournal) = requirementOf(journal, outer.copy).snapshot

    @Test fun theLosingVersionIsInTheEdgeOfTheCopyWhenTheCopyIsFrozenWithoutIt() {
        // One change of the journal, so one write: there is no moment at which neither has it.
        val journal = restarted(SyncJournal.EMPTY.reconcileDependencies(library, established))
        assertEquals(outer.copy, snapshot(journal))
        assertEquals(inner.carrier, journal.dependency(outer.copy.id)!!.requirements.getValue(inner.variant.fingerprint).carrierValue)
        assertEquals(inner.carrier, journal.dependency(outer.copy.id)!!.sourceSnapshot.x[inner.variant.extensionKey])
    }

    @Test fun theCopyWaitsForItsLosingVersionAndTheSourceForTheCopy() {
        var journal = SyncJournal.EMPTY.read()
        var base = established
        assertEquals(emptyList(), journal.pending(base), "not sealed yet")
        journal = journal.recordConflictCopyEvidence(listOf(sealed))
        for ((step, next) in listOf(sealed, outer.copy).withIndex()) {
            assertEquals(listOf(next), journal.pending(base), "step $step")
            base = base.recordingConfirmed(next, version("$step"))
            journal = journal.markOffered(listOf(next), established).acknowledge(listOf(next.id), base)
        }
        assertEquals(listOf(outer.source.id), journal.pending(base).map { it.id })
    }

    @Test fun aLosingVersionThatNoEdgeHasStaysInTheCopy() {
        val journal = frozenWithIt()
        assertEquals(nested, snapshot(journal))
        assertEquals(listOf(nested), journal.pending(established), "it takes the text along, and waits for nothing")
        // A library that cannot make copies of sealed versions leaves them alone.
        val blind = journal.reconcileDependencies(library, established, discoverSecureCarriers = false)
        assertNull(blind.dependency(outer.copy.id))
        assertEquals(nested, snapshot(blind))
    }

    @Test fun whatAnEarlierVersionHasFrozenAndNotOfferedIsCleaned() {
        val journal = frozenWithIt().read()
        assertEquals(outer.copy, snapshot(journal))
        assertNotNull(journal.dependency(outer.copy.id)!!.requirements.getValue(inner.variant.fingerprint).carrierValue)
        assertEquals(journal, journal.read(), "once")
    }

    @Test fun whatItHasOfferedIsRepeatedExactlyUntilItIsRefused() {
        val offered = restarted(frozenWithIt().markOffered(listOf(nested), established)).read()
        assertEquals(nested, snapshot(offered))
        assertEquals(nested, assertNotNull(requirementOf(offered, outer.copy).offered).envelope)
        assertEquals(listOf(nested), offered.pending(established))
        assertEquals(outer.copy, snapshot(offered.reject(listOf(nested.id)).read()))
    }

    @Test fun anOfferTheBackendHasIsAcceptedAsItIs() {
        val base = established.recordingConfirmed(nested, version("taken"))
        val journal = frozenWithIt().markOffered(listOf(nested), established).acknowledge(listOf(nested.id), base).read(base)
        assertTrue(requirementOf(journal, outer.copy).isAccepted)
        assertEquals(nested, snapshot(journal))
    }

    /** Then it cannot become a record of its own here, and the copy is the only one left that has it. */
    @Test fun aLosingVersionTheEdgeLetsGoOfGoesBackIntoTheCopy() {
        val journal = SyncJournal.EMPTY.reconcileDependencies(library, established)
        assertEquals(journal, journal.releasingUnsealableVersions(SecureConflict.VAULT_KID))
        val released = restarted(journal.releasingUnsealableVersions(null))
        assertNull(released.dependency(outer.copy.id))
        assertEquals(nested, snapshot(released))
        assertEquals(listOf(nested), released.pending(established))
    }

    @Test fun aRecoveredLibraryFreezesTheCopyWithoutItToo() {
        val before = SyncJournal.EMPTY.read().recordConflictCopyEvidence(listOf(sealed))
        val later = outer.editedCopy().withExtension(inner.variant.extensionKey, inner.carrier)
        val recovered = libraryOf(outer.source, later, sealed)
        val journal = before.prepareForNonDestructiveLibraryRecovery(recovered, established, DEVICE_B, time(2.0))
            .reconcileDependencies(recovered, SyncBase.EMPTY)
        assertEquals(outer.editedCopy(), snapshot(journal))
        assertEquals(sealed, requirementOf(journal, sealed).snapshot)
    }

    @Test fun aForgottenVaultTakesItOutOfWhatWasNotOffered() {
        assertEquals(outer.copy, snapshot(frozenWithIt().forgetSecureIntent()))
        val offered = frozenWithIt().markOffered(listOf(nested), established)
        assertEquals(nested, snapshot(restarted(offered.forgetSecureIntent())))
        assertTrue(ConflictCopies.hasUnresolvedContentConflict(nested))
    }
}
