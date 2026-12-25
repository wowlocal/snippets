package com.khm.snippets.android.data

import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticMaintenanceAction
import com.khm.snippets.core.diagnostics.DiagnosticsFileLog
import com.khm.snippets.core.diagnostics.DiagnosticsSummary
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream

enum class DiagnosticsError {
    /** The folder cannot be used. */
    Unavailable,

    /** A retained line is not one this app writes, so nothing was exported. */
    InvalidLog,
    TooLarge,
    CannotWrite,
}

/** The retained diagnostic logs as Settings shows them. Every function is main-safe. */
interface DiagnosticsArchive {
    val summary: StateFlow<DiagnosticsSummary>

    /** Writes one validated JSON Lines file to [output] and returns the number of records. */
    suspend fun export(output: () -> OutputStream): Outcome<Int, DiagnosticsError>

    suspend fun deleteAll(): Outcome<Unit, DiagnosticsError>
}

/** [DiagnosticsArchive] over the app's file log. */
class FileDiagnosticsArchive(private val log: DiagnosticsFileLog, private val io: CoroutineDispatcher) : DiagnosticsArchive {
    override val summary: StateFlow<DiagnosticsSummary> get() = log.summary

    override suspend fun export(output: () -> OutputStream): Outcome<Int, DiagnosticsError> = withContext(io) {
        try {
            val result = output().use(log::export)
            log.record(DiagnosticEvent.Maintenance(DiagnosticMaintenanceAction.LOGS_EXPORTED, result.recordCount.toLong()))
            Outcome.Success(result.recordCount)
        } catch (_: DiagnosticsFileLog.ExportFailure.StorageUnavailable) {
            Outcome.Failure(DiagnosticsError.Unavailable)
        } catch (_: DiagnosticsFileLog.ExportFailure.CorruptLog) {
            Outcome.Failure(DiagnosticsError.InvalidLog)
        } catch (_: DiagnosticsFileLog.ExportFailure.TooLarge) {
            Outcome.Failure(DiagnosticsError.TooLarge)
        } catch (_: IOException) {
            Outcome.Failure(DiagnosticsError.CannotWrite)
        } catch (_: SecurityException) {
            // The document provider withdrew the permission.
            Outcome.Failure(DiagnosticsError.CannotWrite)
        }
    }

    override suspend fun deleteAll(): Outcome<Unit, DiagnosticsError> = withContext(io) {
        try {
            log.deleteAll()
            Outcome.Success(Unit)
        } catch (_: IOException) {
            Outcome.Failure(DiagnosticsError.Unavailable)
        }
    }
}
