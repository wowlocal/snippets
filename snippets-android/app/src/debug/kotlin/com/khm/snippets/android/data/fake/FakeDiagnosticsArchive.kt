package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.DiagnosticsArchive
import com.khm.snippets.android.data.DiagnosticsError
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.diagnostics.DiagnosticsSummary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.OutputStream

/** Diagnostics in memory: remembers the events, exports a fixed line per event. */
class FakeDiagnosticsArchive : DiagnosticsArchive, Diagnostics {
    private val recorded = ArrayList<DiagnosticEvent>()
    private val published = MutableStateFlow(DiagnosticsSummary(fileCount = 37, byteCount = 1_258_291, isAvailable = true))

    /** Every event since the start or the last deletion, oldest first. */
    val events: List<DiagnosticEvent> get() = synchronized(recorded) { recorded.toList() }

    /** What the next export or deletion fails with. */
    @Volatile var error: DiagnosticsError? = null

    override val summary: StateFlow<DiagnosticsSummary> = published.asStateFlow()

    fun setSummary(summary: DiagnosticsSummary) {
        published.value = summary
    }

    override fun record(event: DiagnosticEvent) {
        synchronized(recorded) { recorded += event }
    }

    override suspend fun export(output: () -> OutputStream): Outcome<Int, DiagnosticsError> {
        error?.let { return Outcome.Failure(it) }
        val events = events
        output().use { stream -> events.forEach { stream.write("${it.name}\n".toByteArray()) } }
        return Outcome.Success(events.size)
    }

    override suspend fun deleteAll(): Outcome<Unit, DiagnosticsError> {
        error?.let { return Outcome.Failure(it) }
        synchronized(recorded) { recorded.clear() }
        published.value = DiagnosticsSummary.Empty
        return Outcome.Success(Unit)
    }
}
