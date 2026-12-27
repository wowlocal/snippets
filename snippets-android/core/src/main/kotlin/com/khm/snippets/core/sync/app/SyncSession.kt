package com.khm.snippets.core.sync.app

import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.sync.engine.SyncEngine
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.SyncRoundReport
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * One open connection, and when its rounds run (`SyncCoordinator.swift`,
 * `SyncOfflineRetryScheduler`, `Debouncer`).
 *
 * There is one round at a time. Who asks during one shares the next one with everybody else who
 * does: that round reads the library and the backend after all of them asked.
 *
 * What the user asks for runs at once. Everything automatic follows the transport's
 * [com.khm.snippets.core.sync.transport.SyncRoundPacing]: a burst of changes is one round, and
 * while a change waits, a poll or the app coming back would only send half of it sooner.
 *
 * Confined to the engine's dispatcher, which [scope] runs on.
 */
internal class SyncSession(
    val provider: SyncProviderId,
    val locations: ProtocolLocations,
    val engine: SyncEngine,
    val transport: SyncTransport,
    private val scope: CoroutineScope,
    private val now: () -> Double,
    private val onRoundEnd: suspend (RoundEnd) -> Unit,
) {
    /** @param state [SyncEngineState.Disabled] when the session was closed before or during the round. */
    class RoundEnd(val state: SyncEngineState, val report: SyncRoundReport)

    private class Round(var bypassesBackoff: Boolean) {
        val end = CompletableDeferred<RoundEnd>()
    }

    private var running: Round? = null
    private var next: Round? = null

    /** When the first change was made that no round has read yet. */
    private var changedSince: Double? = null
    private var waitingChange: Job? = null
    private var retry: Job? = null
    private var polling: Job? = null
    private var isClosed = false

    /** Set by the engine's events during a round. */
    var report = SyncRoundReport()
    var isHaltUnsaved = false

    /** When a round last ended in sync, or `null`. */
    var lastSync: Double? = null
        private set

    val hasWaitingChange: Boolean get() = waitingChange != null

    // Rounds

    /**
     * Asks for a round that begins after this call.
     *
     * @param bypassesBackoff the user asked: the backend is tried although it was just unreachable.
     */
    fun request(bypassesBackoff: Boolean = false): Deferred<RoundEnd> {
        if (isClosed) return CompletableDeferred(CLOSED)
        // Every round reads the library: the waiting change goes with this one.
        waitingChange?.cancel()
        waitingChange = null
        if (running == null) return Round(bypassesBackoff).also(::start).end
        val round = next ?: Round(bypassesBackoff).also { next = it }
        round.bypassesBackoff = round.bypassesBackoff || bypassesBackoff
        return round.end
    }

    /** Waits until no round runs, also none that was asked for meanwhile. */
    suspend fun finishRunning() {
        while (true) (running ?: return).end.await()
    }

    private fun start(round: Round) {
        running = round
        changedSince = null
        retry?.cancel()
        retry = null
        scope.launch {
            var end = CLOSED
            try {
                report = SyncRoundReport()
                val state = engine.sync(round.bypassesBackoff)
                end = RoundEnd(state, report)
                if (state is SyncEngineState.Idle && state.lastSync != null) lastSync = state.lastSync
                if (state is SyncEngineState.Offline) retryAt(state.retryAfter)
                onRoundEnd(end)
            } finally {
                running = null
                round.end.complete(end)
                next?.let {
                    next = null
                    if (isClosed) it.end.complete(CLOSED) else start(it)
                }
            }
        }
    }

    /** One automatic attempt at the time the engine names. Every failure names a later one. */
    private fun retryAt(time: Double) {
        if (isClosed) return
        retry?.cancel()
        retry = scope.launch {
            wait(time - now())
            retry = null
            request()
        }
    }

    // What asks for them

    /** The user changed the library. */
    fun libraryChanged() {
        if (isClosed) return
        val pacing = transport.roundPacing
        val first = changedSince ?: now().also { changedSince = it }
        val delay = if (pacing == null) CHANGE_DELAY_SECONDS else {
            min(pacing.localChangeDelay, max(0.0, first + pacing.localChangeMaximumWait - now()))
        }
        waitingChange?.cancel()
        waitingChange = scope.launch {
            wait(delay)
            waitingChange = null
            request()
        }
    }

    /** The backend may have something new: a poll, or a hint of the transport. */
    fun poll() {
        if (isPacingAChange) return
        request()
    }

    /**
     * What the transport noticed. Swift starts a round for a refused sign-in, too, since there the
     * system says so. Here only a round finds out, and says so itself: another one would be refused
     * as well, and so on without a pause.
     */
    fun hear(event: SyncTransportEvent) {
        val isKnown = running != null || engine.state.value is SyncEngineState.NeedsAuthentication
        if (event is SyncTransportEvent.AuthenticationRequired && isKnown) return
        poll()
    }

    /** The app came to the front. */
    fun activated() {
        val pacing = transport.roundPacing
        val last = lastSync
        // One that runs, or is about to, asks for the news as well.
        if (isPacingAChange || running != null) return
        if (pacing != null && last != null && engine.state.value is SyncEngineState.Idle &&
            now() - last in 0.0..pacing.activationRefreshInterval
        ) {
            return
        }
        request()
    }

    private val isPacingAChange: Boolean get() = transport.roundPacing != null && hasWaitingChange

    /** Asks every [SyncTransport.pollInterval] while the app is in front of the user. */
    fun setPolling(enabled: Boolean) {
        polling?.cancel()
        polling = if (!enabled || isClosed) null else scope.launch {
            while (true) {
                wait(transport.pollInterval)
                poll()
            }
        }
    }

    private suspend fun wait(seconds: Double) = delay((max(0.0, seconds) * 1_000).roundToLong())

    // The end

    /**
     * No round starts any more, and a running one is stopped. Returns when nothing touches the
     * library or the backend any longer. The caller then ends [scope].
     */
    suspend fun close() {
        isClosed = true
        waitingChange?.cancel()
        waitingChange = null
        retry?.cancel()
        polling?.cancel()
        engine.close()
        transport.shutdown()
        running?.end?.join()
        next?.end?.complete(CLOSED)
    }

    private companion object {
        /** After the last of a burst of changes, for a transport that names no pace. */
        const val CHANGE_DELAY_SECONDS = 1.0

        val CLOSED = RoundEnd(SyncEngineState.Disabled, SyncRoundReport())
    }
}
