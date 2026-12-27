package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal enum class ResetTrigger { REPLACED_LIBRARY, OTHER_PROVIDER }

/** A backend that can be replaced, and that may refuse what it is told to, lose a reply or go away. */
internal class ReplaceableBackend(private val scope: EngineTestScope) : SyncTransport by InMemoryTransport() {
    var memory = InMemoryTransport()
    var dataset: Byte = 1

    /** Records that went over the wire, in order. */
    val submitted = ArrayList<SyncEnvelope>()
    var submitsLeft = Int.MAX_VALUE

    /** The reply to this submit, counted from now, gets lost after the backend took it. 0: none. */
    var losesReplyTo = 0

    /** What to do with every record that goes out. */
    var checks: (SyncEnvelope) -> Unit = ::assertSwiftTakes
    var refuses: (SyncEnvelope) -> String? = { null }
    private val account = SyncAccountIdentity(byteArrayOf(1))
    private val identity get() = SyncDatasetIdentity(byteArrayOf(dataset))

    override suspend fun preflightScope() = SyncScopePreflight(account, identity)
    override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = Unit
    override suspend fun resetAfterRemoteDataResetReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = Unit

    override suspend fun fetchChanges(since: SyncCursor?): SyncFetch =
        memory.fetchChanges(since).copy(accountIdentity = account, datasetIdentity = identity)

    override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
        if (submitsLeft-- <= 0) throw SyncTransportFailure.Unreachable("offline")
        val envelopes = records.map { WireCodec.open(it, scope.sealer) }
        envelopes.forEach(checks)
        submitted += envelopes
        val codes = envelopes.associate { it.id to refuses(it) }
        val reply = memory.submit(records.filter { codes[it.id] == null }, at)
        if (losesReplyTo > 0 && --losesReplyTo == 0) throw SyncTransportFailure.Unreachable("no reply")
        val refused = codes.mapNotNull { (id, code) -> code?.let { SyncSubmitResult(id, SyncSubmitOutcome.Rejected(SyncRejection.Permanent(it))) } }
        return reply.copy(results = reply.results + refused, accountIdentity = account, datasetIdentity = identity)
    }

    fun replace() {
        memory = InMemoryTransport()
        submitted.clear()
        submitsLeft = Int.MAX_VALUE
    }
}

/**
 * Two devices that each change the copy of a sealed conflict, and what comes after it. The sender finds
 * that conflict last, so it is the one with a losing version inside the copy.
 */
internal class NestedCopyWorld(private val scope: EngineTestScope, private val makeDevice: MakeUserDevice) {
    val backend = ReplaceableBackend(scope)
    private var time = 1_790_000_000_670L
    val sender = device("bbbbbbb2")
    val peer = device("aaaaaaa1")
    val source: UUID = UUID.fromString("20000000-0000-4000-8000-000000000001")
    val other: UUID = UUID.fromString("20000000-0000-4000-8000-000000000002")
    lateinit var copy: UUID

    /** The copy that is made of the losing version of [copy]. */
    lateinit var second: UUID
    lateinit var engine: SyncEngine

    private fun device(name: String): UserDevice =
        makeDevice.run { scope.make(name, backend, TestVault.SHARED) { AppleTime.fromUnixMillis(time) } }

    fun later() {
        time += 60_000
    }

    fun held(): Map<UUID, SyncEnvelope> = with(scope) { backend.memory.held() }

    suspend fun edit(device: UserDevice, id: UUID, body: String) {
        later()
        device.library.edit(id, body = body)
    }

    private suspend fun begin(): Pair<SyncEngine, SyncEngine> {
        val own = sender.engine(followUpRounds = 2)
        val others = peer.engine(followUpRounds = 2)
        peer.library.add(source, "first", name = "Router", secure = true)
        sender.library.add(other, "other", name = "Other")
        settle(own, others)
        edit(peer, source, "second")
        assertIdle(others.sync(bypassingBackoff = true))
        edit(sender, source, "third")
        return own to others
    }

    private suspend fun settle(vararg engines: SyncEngine) = repeat(3) {
        for (engine in engines) assertIdle(engine.sync(bypassingBackoff = true))
    }

    private fun losingVersions(id: UUID): List<UUID> = ConflictCopies.secureContentConflictVariants(
        sender.library.projected(sender.journal.projectionKnowledge(sender.base).envelopes).getValue(id),
    ).map { it.copyId }

    /** Up to the reset: "second" and "third" are in one record of the sender, and the copy with "second" is not online. */
    suspend fun conflict() {
        val (own, _) = begin()
        backend.submitsLeft = 1
        own.sync(bypassingBackoff = true)
        copy = losingVersions(source).single()
        assertEquals(setOf("second", "third", "other"), sender.library.bodies().values.toSet())
    }

    /** The same for the copy itself, once that conflict is over: "typed there" and "typed here". */
    suspend fun conflictInsideACopy(there: String = "typed there", here: String = "typed here") {
        val (own, others) = begin()
        settle(own, others)
        copy = sender.library.liveIds.single { it != source && it != other }
        edit(peer, copy, there)
        assertIdle(others.sync(bypassingBackoff = true))
        edit(sender, copy, here)
        // The conflict is found with the refused submit, and then the connection is gone.
        backend.submitsLeft = 1
        own.sync(bypassingBackoff = true)
        second = losingVersions(copy).single()
        assertEquals(setOf("third", "other", there, here), sender.library.bodies().values.toSet())
    }

    /** The same library elsewhere, for both devices. The sender comes first. */
    suspend fun reset(trigger: ResetTrigger, isUnlocked: Boolean = true) {
        backend.replace()
        sender.library.isUnlocked = isUnlocked
        if (trigger == ResetTrigger.REPLACED_LIBRARY) backend.dataset = 2 else for (device in listOf(sender, peer)) {
            device.disk.remove(device.provider.baseFile)
            device.disk.remove(device.provider.journalFile)
        }
        engine = sender.relaunched(followUpRounds = 2)
        sender.library.isUnlocked = isUnlocked
    }

    suspend fun settled(engine: SyncEngine): SyncEngineState {
        repeat(4) {
            engine.sync(bypassingBackoff = true)
            engine.recoveryAction?.let { engine.performRecovery(it) }
        }
        return engine.state.value
    }

    /**
     * Everybody ends with [texts], and nothing is left to do.
     *
     * @param withPeer not when the user has changed something since the reset: the other device then brings
     *   what it had before, as an own version, because nobody can tell it that this is the older one.
     */
    suspend fun assertEnd(vararg texts: String, withPeer: Boolean = true) {
        assertIdle(settled(engine))
        val others = peer.relaunched(followUpRounds = 2)
        if (withPeer) repeat(2) {
            assertIdle(settled(others))
            assertIdle(settled(engine))
        }
        val fresh = device("ccccccc3")
        assertIdle(settled(fresh.engine(followUpRounds = 2)))
        for (device in listOfNotNull(sender, peer.takeIf { withPeer }, fresh)) {
            assertEquals(texts.toSet(), device.library.bodies().values.toSet(), device.name)
            assertEquals(texts.size, device.library.liveIds.size, device.name)
            assertTrue(device.journal.isEmpty, "${device.name}: ${device.journal}")
        }
        assertEquals(texts.size, held().values.count { !it.deleted })
    }

    fun order(): List<UUID> = backend.submitted.map { it.id }.distinct().filter { it != other }
}
