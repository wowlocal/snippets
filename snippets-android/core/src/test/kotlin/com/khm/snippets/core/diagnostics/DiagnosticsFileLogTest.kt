package com.khm.snippets.core.diagnostics

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.vault.MonotonicClock
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.assertFailsWith

class DiagnosticsFileLogTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val app = DiagnosticAppInfo("0.2.0", "1", "com.khm.snippets.android", "35", "arm64-v8a")
    private var wall = 1_785_000_000_000L
    private var elapsed = 0L
    private val folder get() = File(temporary.root, "Diagnostics/Logs")

    private fun log(limits: DiagnosticsLimits = DiagnosticsLimits()) =
        DiagnosticsFileLog(folder, app, executor = { it.run() }, clock = MonotonicClock { elapsed }, wallMillis = { wall }, limits = limits)

    private val everyEvent: List<DiagnosticEvent> = listOf(
        DiagnosticEvent.AppStarted(app, syncEnabled = false),
        DiagnosticEvent.Lifecycle(DiagnosticLifecycle.BECAME_ACTIVE),
        DiagnosticEvent.StorageFailure(DiagnosticStorageArea.VAULT_KEY, DiagnosticStorageOperation.READ, DiagnosticFailure(DiagnosticFailureFamily.KEYSTORE, -62)),
        DiagnosticEvent.StorageState(DiagnosticStorageArea.VAULT_KEY, DiagnosticStorageState.INVALIDATED),
        DiagnosticEvent.Authentication(DiagnosticAuthenticationPurpose.COPY, DiagnosticAuthenticationOutcome.APPROVED, 1_200),
        DiagnosticEvent.Authentication(
            DiagnosticAuthenticationPurpose.REVEAL, DiagnosticAuthenticationOutcome.LOCKED_OUT, 5,
            DiagnosticFailure(DiagnosticFailureFamily.BIOMETRIC, 7),
        ),
        DiagnosticEvent.SnippetCopy(DiagnosticDeliveryOutcome.COPIED, DiagnosticSnippetKind.ORDINARY),
        DiagnosticEvent.SnippetCopy(DiagnosticDeliveryOutcome.COPIED, DiagnosticSnippetKind.SECURE, DiagnosticKeyword("atlas-token")),
        DiagnosticEvent.TextAction(DiagnosticDeliveryOutcome.INSERTED, DiagnosticSelection.EDITABLE, DiagnosticSnippetKind.SECURE, DiagnosticKeyword("sig")),
        DiagnosticEvent.TextAction(DiagnosticDeliveryOutcome.CANCELLED, DiagnosticSelection.READ_ONLY),
        DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED),
        DiagnosticEvent.IncomingContent(DiagnosticIncomingSource.SHARE_LINK, DiagnosticIncomingOutcome.LIBRARY_CHANGED),
        DiagnosticEvent.LibraryTransfer(DiagnosticTransferOperation.IMPORT_BACKUP, DiagnosticTransferOutcome.SUCCEEDED, 900, 12, 3),
        DiagnosticEvent.LibraryTransfer(DiagnosticTransferOperation.IMPORT_JSON, DiagnosticTransferOutcome.FAILED, 3, reason = DiagnosticTransferReason.CONFLICTS),
        DiagnosticEvent.SyncState(DiagnosticSyncState.HALTED, "mass_deletion"),
        DiagnosticEvent.Maintenance(DiagnosticMaintenanceAction.LOGS_EXPORTED, 4),
    )

    private fun exported(log: DiagnosticsFileLog): List<JsonValue.Object> {
        val output = ByteArrayOutputStream()
        log.export(output)
        return output.toString("UTF-8").trimEnd('\n').split('\n').map { CanonicalJson.parse(it.toByteArray()) as JsonValue.Object }
    }

    private fun JsonValue?.asText(): String? = (this as? JsonValue.Utf8)?.let { String(it.bytes) }

    @Test
    fun `every event of the vocabulary exports, behind a manifest and in order`() {
        val log = log()
        for (event in everyEvent) {
            wall += 5
            elapsed += 5
            log.record(event)
        }
        val lines = exported(log)
        assertEquals("diagnostics_manifest", lines.first()["event"].asText())
        assertEquals(everyEvent.map { it.name }, lines.drop(1).map { it["event"].asText() })
        assertEquals((0L until everyEvent.size).toList(), lines.drop(1).map { (it["sequence"] as JsonValue.Integer).value })
        val manifest = lines.first()["fields"] as JsonValue.Object
        assertEquals(1L, (manifest["file_count"] as JsonValue.Integer).value)
        assertEquals("2026-07-25T17:20:00.005Z", manifest["oldest_entry_at"].asText())
    }

    @Test
    fun `an ordinary keyword never reaches a record`() {
        val event = DiagnosticEvent.SnippetCopy(DiagnosticDeliveryOutcome.COPIED, DiagnosticSnippetKind.ORDINARY, DiagnosticKeyword("private"))
        assertFalse("keyword" in event.fields)
        val action = DiagnosticEvent.TextAction(DiagnosticDeliveryOutcome.COPIED, DiagnosticSelection.EDITABLE, DiagnosticSnippetKind.ORDINARY, DiagnosticKeyword("private"))
        assertFalse("keyword" in action.fields)
    }

    @Test
    fun `a keyword is sanitised and bounded without splitting a character`() {
        assertEquals("sig", DiagnosticKeyword("\\sig").value)
        val long = DiagnosticKeyword("é".repeat(200))
        assertTrue(long.wasTruncated)
        assertEquals(128, long.value.length)
    }

    @Test
    fun `the schema refuses unknown events, fields, values and types`() {
        fun line(event: String = "vault_action", category: String = "vault", fields: String = """{"action":"locked"}""", extra: String = "") =
            """{"schema":1,"timestamp":"2026-07-25T17:20:00.005Z","elapsed_ms":1,"session_id":"00000000-0000-4000-8000-000000000001","sequence":0,"level":"info","category":"$category","event":"$event","fields":$fields$extra}"""
                .toByteArray()
        assertNotNull(DiagnosticSchema.validate(line()))
        assertNull(DiagnosticSchema.validate(line(event = "something_else")))
        assertNull(DiagnosticSchema.validate(line(category = "app")))
        assertNull(DiagnosticSchema.validate(line(fields = """{"action":"locked","name":"Atlas"}""")))
        assertNull(DiagnosticSchema.validate(line(fields = """{"action":"Atlas API token"}""")))
        assertNull(DiagnosticSchema.validate(line(fields = """{"action":1}""")))
        assertNull(DiagnosticSchema.validate(line(fields = """{}""")))
        assertNull(DiagnosticSchema.validate(line(extra = ""","message":"text"""")))
        assertNull(DiagnosticSchema.validate(line(event = "snippet_copy", category = "app", fields = """{"kind":"ordinary","outcome":"copied","keyword":"x","keyword_truncated":false}""")))
        assertNull(DiagnosticSchema.validate(line(event = "sync_state", category = "sync", fields = """{"state":"halted","halt_reason":"https://example.com"}""")))
        // The manifest is written by the export only: found inside a log it is foreign.
        assertNull(DiagnosticSchema.validate(line(event = "diagnostics_manifest", category = "diagnostics")))
    }

    @Test
    fun `a torn last line is skipped and never continued by the next process`() {
        log().record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.UNLOCKED))
        val first = folder.listFiles()!!.single()
        first.appendText("{\"schema\":1,\"time")
        wall += 1_000
        val next = log()
        next.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals(2, folder.listFiles()!!.size)
        val output = ByteArrayOutputStream()
        val result = next.export(output)
        assertEquals(2, result.recordCount)
        assertEquals(1, result.skippedTrailingLines)
    }

    @Test
    fun `a corrupt line in the middle fails the whole export and writes nothing`() {
        val log = log()
        log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.UNLOCKED))
        folder.listFiles()!!.single().appendText("{\"note\":\"sk-live\"}\n")
        val output = ByteArrayOutputStream()
        assertFailsWith<DiagnosticsFileLog.ExportFailure.CorruptLog> { log.export(output) }
        assertArrayEquals(ByteArray(0), output.toByteArray())
    }

    @Test
    fun `a linked log is refused`() {
        val log = log()
        log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.UNLOCKED))
        val outside = temporary.newFile("outside.txt")
        Files.createSymbolicLink(File(folder, "snippets-20200101000000000.jsonl").toPath(), outside.toPath())
        assertFailsWith<DiagnosticsFileLog.ExportFailure.CorruptLog> { log.export(ByteArrayOutputStream()) }
    }

    @Test
    fun `a new process continues the newest file, a day later it rolls`() {
        log().record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.UNLOCKED))
        wall += 60_000
        log().record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals(1, folder.listFiles()!!.size)
        wall += DiagnosticsLimits().rollAfterMillis
        log().record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals(2, folder.listFiles()!!.size)
    }

    @Test
    fun `retention keeps the limits of size, count and age`() {
        val limits = DiagnosticsLimits(rollAtBytes = 600, maximumFiles = 3, maximumTotalBytes = 10_000)
        val log = log(limits)
        repeat(40) {
            wall += 1
            log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        }
        assertTrue(folder.listFiles()!!.size <= 3)
        assertTrue(folder.listFiles()!!.all { it.length() <= 600 })

        val small = log(DiagnosticsLimits(rollAtBytes = 600, maximumTotalBytes = 1_300))
        repeat(40) {
            wall += 1
            small.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        }
        assertTrue(folder.listFiles()!!.sumOf { it.length() } <= 1_300)

        wall += DiagnosticsLimits().maximumAgeMillis + 1
        small.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals(1, folder.listFiles()!!.size)
    }

    @Test
    fun `the summary follows writes and deletion, and names an unusable folder`() {
        val log = log()
        log.refreshSummary()
        assertEquals(DiagnosticsSummary.Empty, log.summary.value)
        log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals(1, log.summary.value.fileCount)
        assertEquals(folder.listFiles()!!.single().length(), log.summary.value.byteCount)
        log.deleteAll()
        assertEquals(DiagnosticsSummary.Empty, log.summary.value)
        log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals(1, log.summary.value.fileCount)

        log.deleteAll()
        folder.delete()
        folder.writeText("not a folder")
        log.refreshSummary()
        assertFalse(log.summary.value.isAvailable)
        assertFailsWith<DiagnosticsFileLog.ExportFailure.StorageUnavailable> { log.export(ByteArrayOutputStream()) }
    }

    @Test
    fun `records that could not be written are counted once writing works again`() {
        folder.parentFile!!.mkdirs()
        folder.writeText("in the way")
        val log = log()
        repeat(3) { log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED)) }
        folder.delete()
        log.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.UNLOCKED))
        val dropped = exported(log).single { it["event"].asText() == "diagnostics_maintenance" }["fields"] as JsonValue.Object
        assertEquals(3L, (dropped["count"] as JsonValue.Integer).value)
    }

    @Test
    fun `files are owner only`() {
        log().record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.LOCKED))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.toPath())))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder.listFiles()!!.single().toPath())))
    }
}
