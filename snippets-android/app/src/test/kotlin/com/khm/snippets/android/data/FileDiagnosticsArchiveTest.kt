package com.khm.snippets.android.data

import com.khm.snippets.core.diagnostics.DiagnosticAppInfo
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticLifecycle
import com.khm.snippets.core.diagnostics.DiagnosticsFileLog
import com.khm.snippets.core.vault.MonotonicClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/** The Diagnostics pane on the real log. */
class FileDiagnosticsArchiveTest {
    @get:Rule val temporary = TemporaryFolder()

    private val folder get() = File(temporary.root, "Logs")
    private val log by lazy {
        DiagnosticsFileLog(
            folder, DiagnosticAppInfo("0.2.0", "1", "com.khm.snippets.android", "35", "arm64-v8a"),
            executor = { it.run() }, clock = MonotonicClock { 0 }, wallMillis = { 1_785_000_000_000 },
        )
    }
    private val archive by lazy { FileDiagnosticsArchive(log, Dispatchers.Unconfined) }

    private fun files() = folder.listFiles().orEmpty().filter { it.isFile }

    @Test
    fun whatWasLoggedIsExportedAndTheExportIsNoted() = runTest {
        log.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE))
        val output = ByteArrayOutputStream()
        assertEquals(Outcome.Success(1), archive.export { output })
        val lines = output.toString("UTF-8").trimEnd().lines()
        assertTrue(lines.first().contains("diagnostics_manifest"))
        assertTrue(lines.last().contains("app_lifecycle"))
        assertTrue(files().any { it.readText().contains("logs_exported") })
        assertTrue(archive.summary.value.fileCount > 0)
    }

    @Test
    fun aDestinationThatRefusesIsNotABadLog() = runTest {
        log.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE))
        assertEquals(Outcome.Failure(DiagnosticsError.CannotWrite), archive.export { throw IOException("refused") })
        assertEquals(Outcome.Failure(DiagnosticsError.CannotWrite), archive.export { throw SecurityException("withdrawn") })
        val full = object : OutputStream() {
            override fun write(b: Int) = throw IOException("full")
        }
        assertEquals(Outcome.Failure(DiagnosticsError.CannotWrite), archive.export { full })
    }

    @Test
    fun aLogItDoesNotKnowIsNotExported() = runTest {
        log.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE))
        files().first().appendText("{\"note\":\"not ours\"}\n")
        assertEquals(Outcome.Failure(DiagnosticsError.InvalidLog), archive.export { ByteArrayOutputStream() })
    }

    @Test
    fun deletingLeavesNothingToExport() = runTest {
        log.record(DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE))
        assertEquals(Outcome.Success(Unit), archive.deleteAll())
        assertTrue(files().none { it.readText().contains("app_lifecycle") })
    }
}
