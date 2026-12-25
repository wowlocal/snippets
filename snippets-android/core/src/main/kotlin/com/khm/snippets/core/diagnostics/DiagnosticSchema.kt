package com.khm.snippets.core.diagnostics

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Utf8
import java.util.UUID

/** One log line: schema version 1, a closed top level, the fields of its event. */
internal class DiagnosticRecord(
    val event: DiagnosticEvent,
    val timestamp: String,
    val elapsedMillis: Long,
    val sessionId: String,
    val sequence: Long,
) {
    /** Compact JSON with sorted keys and a final line feed. */
    fun jsonLine(): ByteArray = CanonicalJson.encode(
        JsonValue.Object(
            linkedMapOf(
                "schema" to JsonValue.Integer(SCHEMA_VERSION),
                "timestamp" to JsonValue.Text(timestamp),
                "elapsed_ms" to JsonValue.Integer(elapsedMillis.coerceAtLeast(0)),
                "session_id" to JsonValue.Text(sessionId),
                "sequence" to JsonValue.Integer(sequence),
                "level" to JsonValue.Text(event.level.wireName),
                "category" to JsonValue.Text(event.category.wireName),
                "event" to JsonValue.Text(event.name),
                "fields" to JsonValue.Object(LinkedHashMap(event.fields)),
            ),
        ),
    ) + '\n'.code.toByte()

    companion object {
        const val SCHEMA_VERSION = 1L
    }
}

/** A line that passed [DiagnosticSchema.validate], with what the export sorts by. */
internal class ValidatedLine(val timestamp: String, val sessionId: String, val sequence: Long, val bytes: ByteArray)

/**
 * What an export may contain (`DiagnosticsService.exportEventSchemas`). It repeats the
 * vocabulary on purpose: a line is exported only when its event, its category, its exact fields,
 * their types and, for a closed field, its value are all known here. Anything else fails the
 * export instead of leaving the device.
 */
internal object DiagnosticSchema {
    private class EventSchema(val category: DiagnosticCategory, val required: Set<String>, val optional: Set<String> = emptySet())

    private val APP_FIELDS = setOf("app_version", "app_build", "bundle_id", "platform", "os", "architecture")
    private val FAILURE_FIELDS = setOf("error_family", "error_code")
    private val KEYWORD_FIELDS = setOf("keyword", "keyword_truncated")

    private val EVENTS: Map<String, EventSchema> = mapOf(
        "app_started" to EventSchema(DiagnosticCategory.APP, APP_FIELDS + "sync_enabled"),
        "app_lifecycle" to EventSchema(DiagnosticCategory.APP, setOf("state")),
        "storage_failure" to EventSchema(DiagnosticCategory.PERSISTENCE, setOf("area", "operation") + FAILURE_FIELDS),
        "storage_state" to EventSchema(DiagnosticCategory.PERSISTENCE, setOf("area", "state")),
        "authentication" to EventSchema(DiagnosticCategory.VAULT, setOf("purpose", "outcome", "duration_ms"), FAILURE_FIELDS),
        "snippet_copy" to EventSchema(DiagnosticCategory.APP, setOf("outcome", "kind"), KEYWORD_FIELDS),
        "text_action" to EventSchema(DiagnosticCategory.INTEGRATION, setOf("outcome", "selection"), KEYWORD_FIELDS + "kind"),
        "vault_action" to EventSchema(DiagnosticCategory.VAULT, setOf("action")),
        "incoming_content" to EventSchema(DiagnosticCategory.INTEGRATION, setOf("source", "outcome")),
        "library_transfer" to EventSchema(
            DiagnosticCategory.PERSISTENCE,
            setOf("operation", "outcome", "duration_ms"),
            setOf("ordinary_count", "secure_count", "reason"),
        ),
        "sync_state" to EventSchema(DiagnosticCategory.SYNC, setOf("state"), setOf("halt_reason")),
        "diagnostics_maintenance" to EventSchema(DiagnosticCategory.DIAGNOSTICS, setOf("action"), setOf("count")),
    )

    /** The values of a closed field, over every event that has it. */
    private val CLOSED_VALUES: Map<String, Set<String>> = mapOf(
        "platform" to setOf("android"),
        "state" to names(DiagnosticLifecycle.entries, DiagnosticStorageState.entries, DiagnosticSyncState.entries),
        "area" to names(DiagnosticStorageArea.entries),
        "operation" to names(DiagnosticStorageOperation.entries, DiagnosticTransferOperation.entries),
        "error_family" to names(DiagnosticFailureFamily.entries),
        "purpose" to names(DiagnosticAuthenticationPurpose.entries),
        "outcome" to names(
            DiagnosticAuthenticationOutcome.entries, DiagnosticDeliveryOutcome.entries,
            DiagnosticIncomingOutcome.entries, DiagnosticTransferOutcome.entries,
        ),
        "kind" to names(DiagnosticSnippetKind.entries),
        "selection" to names(DiagnosticSelection.entries),
        "action" to names(DiagnosticVaultAction.entries, DiagnosticMaintenanceAction.entries),
        "source" to names(DiagnosticIncomingSource.entries),
        "reason" to names(DiagnosticTransferReason.entries),
    )

    private val BOOLEAN_FIELDS = setOf("sync_enabled", "keyword_truncated")
    private val COUNT_FIELDS = setOf("ordinary_count", "secure_count", "count")
    private val BUILD_FIELDS = setOf("app_version", "app_build", "bundle_id", "os", "architecture")
    private val TOP_LEVEL = setOf("schema", "timestamp", "elapsed_ms", "session_id", "sequence", "level", "category", "event", "fields")
    private val TIMESTAMP = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z""")
    private val BUILD_VALUE = Regex("""[A-Za-z0-9._ ()+-]{1,64}""")
    private val IDENTIFIER = Regex("""[a-z0-9_]{1,48}""")

    fun isIdentifier(value: String): Boolean = IDENTIFIER.matches(value)

    /** [line] without its line feed, or null when any part of it is not exactly what this build writes. */
    fun validate(line: ByteArray): ValidatedLine? {
        val root = try {
            CanonicalJson.parse(line) as? JsonValue.Object ?: return null
        } catch (_: CanonicalJson.Failure) {
            return null
        }
        val members = root.members
        if (members.keys != TOP_LEVEL) return null
        if ((members["schema"] as? JsonValue.Integer)?.value != DiagnosticRecord.SCHEMA_VERSION) return null
        val timestamp = string(members["timestamp"])?.takeIf(TIMESTAMP::matches) ?: return null
        if (nonNegative(members["elapsed_ms"]) == null) return null
        val session = string(members["session_id"])?.takeIf(::isUuid) ?: return null
        val sequence = nonNegative(members["sequence"]) ?: return null
        if (DiagnosticLevel.entries.none { it.wireName == string(members["level"]) }) return null
        val schema = EVENTS[string(members["event"])] ?: return null
        if (string(members["category"]) != schema.category.wireName) return null
        val fields = (members["fields"] as? JsonValue.Object)?.members ?: return null
        if (!fields.keys.containsAll(schema.required) || !(schema.required + schema.optional).containsAll(fields.keys)) return null
        if (!fields.all { (key, value) -> isValidField(key, value) }) return null
        // Fields that only make sense together, and a keyword only on a secure entry.
        if (("error_family" in fields) != ("error_code" in fields)) return null
        if (("keyword" in fields) != ("keyword_truncated" in fields)) return null
        if ("keyword" in fields && string(fields["kind"]) != DiagnosticSnippetKind.SECURE.wireName) return null
        return ValidatedLine(timestamp, session, sequence, line)
    }

    private fun isValidField(key: String, value: JsonValue): Boolean {
        CLOSED_VALUES[key]?.let { return string(value) in it }
        return when (key) {
            in BOOLEAN_FIELDS -> value is JsonValue.Bool
            in COUNT_FIELDS -> nonNegative(value) != null
            in BUILD_FIELDS -> string(value)?.let(BUILD_VALUE::matches) == true
            "duration_ms" -> nonNegative(value)?.let { it <= DiagnosticEvent.MAXIMUM_DURATION_MILLIS } == true
            "error_code" -> value is JsonValue.Integer && value.value in Int.MIN_VALUE..Int.MAX_VALUE
            "halt_reason" -> string(value)?.let(::isIdentifier) == true
            "keyword" -> string(value)?.let { DiagnosticKeyword(it).run { !wasTruncated && this.value == it } } == true
            else -> false
        }
    }

    private fun string(value: JsonValue?): String? = when (value) {
        is JsonValue.Text -> value.value
        is JsonValue.Utf8 -> Utf8.decodeStrict(value.bytes)
        else -> null
    }

    private fun nonNegative(value: JsonValue?): Long? = (value as? JsonValue.Integer)?.value?.takeIf { it >= 0 }

    private fun isUuid(value: String): Boolean = value.length == UUID_LENGTH && try {
        UUID.fromString(value)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    private fun names(vararg groups: List<DiagnosticName>): Set<String> = groups.flatMap { group -> group.map { it.wireName } }.toSet()

    private const val UUID_LENGTH = 36
}
