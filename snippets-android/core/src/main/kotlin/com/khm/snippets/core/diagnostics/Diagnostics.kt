package com.khm.snippets.core.diagnostics

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.text.FoundationText

/**
 * Where typed diagnostic events go (`Diagnostics.swift`). `:core` and the app record through
 * this; only the app installs a backend ([DiagnosticsFileLog]). [None] records nothing.
 *
 * The privacy contract (repository `AGENTS.md`, "Logging privacy contract") is enforced by the
 * types: an event is a closed [DiagnosticEvent] whose fields are enums, booleans, bounded counts
 * and durations. There is no free text, and there must never be any. [record] does not throw and
 * may be called from any thread.
 */
fun interface Diagnostics {
    fun record(event: DiagnosticEvent)

    object None : Diagnostics {
        override fun record(event: DiagnosticEvent) = Unit
    }
}

enum class DiagnosticLevel(val wireName: String) { DEBUG("debug"), INFO("info"), WARNING("warning"), ERROR("error") }

enum class DiagnosticCategory(val wireName: String) {
    APP("app"),
    PERSISTENCE("persistence"),
    SYNC("sync"),
    VAULT("vault"),
    INTEGRATION("integration"),
    DIAGNOSTICS("diagnostics"),
}

/** A closed value of an event field: every enum below is one. */
interface DiagnosticName {
    val wireName: String
}

/** The known families an error is reduced to. Android has no error domains, so the caller classifies. */
enum class DiagnosticFailureFamily(override val wireName: String) : DiagnosticName {
    /** An errno. */
    POSIX("posix"),

    /** An I/O failure without an errno. */
    IO("io"),

    /** The Android Keystore; the code is its numeric error where the platform reports one. */
    KEYSTORE("keystore"),
    CRYPTO("crypto"),

    /** `BiometricPrompt`; the code is its error constant. */
    BIOMETRIC("biometric"),
    SECURITY("security"),
    OTHER("other"),
}

/** The only representation of an error in the log: never a message, a class name or a path. */
data class DiagnosticFailure(val family: DiagnosticFailureFamily, val code: Int = 0)

/**
 * The keyword of a secure snippet, which is approved diagnostic metadata (repository
 * `AGENTS.md`). Normalised and bounded to [MAXIMUM_UTF8_BYTES], cut between `Character`s.
 */
class DiagnosticKeyword(rawValue: String) {
    val value: String
    val wasTruncated: Boolean

    init {
        val normalized = Snippet.sanitizedKeyword(rawValue)
        val kept = StringBuilder()
        var byteCount = 0
        for (character in FoundationText.characters(normalized)) {
            val size = Utf8.encode(character).size
            if (byteCount + size > MAXIMUM_UTF8_BYTES) break
            kept.append(character)
            byteCount += size
        }
        value = kept.toString()
        wasTruncated = value != normalized
    }

    companion object {
        const val MAXIMUM_UTF8_BYTES = 256
    }
}

enum class DiagnosticLifecycle(override val wireName: String) : DiagnosticName {
    BECAME_ACTIVE("became_active"),
    ENTERED_BACKGROUND("entered_background"),
}

enum class DiagnosticStorageArea(override val wireName: String) : DiagnosticName {
    LIBRARY("library"),
    VAULT("vault"),
    VAULT_KEY("vault_key"),
    SECRET_STORE("secret_store"),
    SETTINGS("settings"),
    SYNC_STATE("sync_state"),
    SYNC_BASE("sync_base"),
}

enum class DiagnosticStorageOperation(override val wireName: String) : DiagnosticName {
    READ("read"),
    WRITE("write"),
    REMOVE("remove"),
    PROBE("probe"),
}

enum class DiagnosticStorageState(override val wireName: String) : DiagnosticName {
    /** The platform invalidated a key: it can only come back through recovery. */
    INVALIDATED("invalidated"),
    RECREATED("recreated"),
    RECOVERED("recovered"),
    REMOVED("removed"),

    /** A file could not be read and was set aside, unchanged. */
    QUARANTINED("quarantined"),
}

/** What the device owner was asked to confirm. Never the name of a snippet. */
enum class DiagnosticAuthenticationPurpose(override val wireName: String) : DiagnosticName {
    COPY("copy"),
    INSERT("insert"),
    REVEAL("reveal"),
    MAKE_SECURE("make_secure"),
    MAKE_ORDINARY("make_ordinary"),
    CREATE_RECOVERY_KEY("create_recovery_key"),
    EXPORT_BACKUP("export_backup"),
    IMPORT_BACKUP("import_backup"),
    GIT_LIBRARY("git_library"),
    OTHER("other"),
}

enum class DiagnosticAuthenticationOutcome(override val wireName: String) : DiagnosticName {
    APPROVED("approved"),
    CANCELLED("cancelled"),
    REFUSED("refused"),
    LOCKED_OUT("locked_out"),
    UNAVAILABLE("unavailable"),
    NO_SCREEN_LOCK("no_screen_lock"),
}

enum class DiagnosticSnippetKind(override val wireName: String) : DiagnosticName { ORDINARY("ordinary"), SECURE("secure") }

/** How a copy or an insertion ended. */
enum class DiagnosticDeliveryOutcome(override val wireName: String) : DiagnosticName {
    COPIED("copied"),
    INSERTED("inserted"),
    EMPTY("empty"),
    CANCELLED("cancelled"),
    MISSING("missing"),
    FAILED("failed"),
}

enum class DiagnosticSelection(override val wireName: String) : DiagnosticName { EDITABLE("editable"), READ_ONLY("read_only") }

enum class DiagnosticVaultAction(override val wireName: String) : DiagnosticName {
    CREATED("created"),
    LOCKED("locked"),
    UNLOCKED("unlocked"),
    KEY_RESTORED("key_restored"),
    RECOVERY_KEY_ADDED("recovery_key_added"),
    FORGOT_LOCAL_VAULT("forgot_local_vault"),
}

/** Where content from outside the app came from. */
enum class DiagnosticIncomingSource(override val wireName: String) : DiagnosticName {
    SHARE_LINK("share_link"),
    CREATION_LINK("creation_link"),
    UNKNOWN_LINK("unknown_link"),
    SHARED_TEXT("shared_text"),
    DOCUMENT("document"),
}

enum class DiagnosticIncomingOutcome(override val wireName: String) : DiagnosticName {
    ACCEPTED("accepted"),
    CANCELLED("cancelled"),
    REJECTED("rejected"),
    LIBRARY_CHANGED("library_changed"),
    FAILED("failed"),
}

enum class DiagnosticTransferOperation(override val wireName: String) : DiagnosticName {
    IMPORT_JSON("import_json"),
    EXPORT_JSON("export_json"),
    IMPORT_BACKUP("import_backup"),
    EXPORT_BACKUP("export_backup"),
    RECOVER_JSON("recover_json"),
    RECOVER_BACKUP("recover_backup"),
}

enum class DiagnosticTransferOutcome(override val wireName: String) : DiagnosticName {
    SUCCEEDED("succeeded"),
    CANCELLED("cancelled"),
    FAILED("failed"),
}

/** Why a transfer failed. Closed: never a file name or an error text. */
enum class DiagnosticTransferReason(override val wireName: String) : DiagnosticName {
    UNREADABLE_FILE("unreadable_file"),
    UNSUPPORTED_FORMAT("unsupported_format"),
    TOO_LARGE("too_large"),
    CONFLICTS("conflicts"),
    WRONG_PASSWORD("wrong_password"),
    DAMAGED("damaged"),
    OTHER_VAULT("other_vault"),
    AUTHENTICATION("authentication"),
    RECOVERY_REQUIRED("recovery_required"),
    CANNOT_WRITE("cannot_write"),
    OTHER("other"),
}

enum class DiagnosticSyncState(override val wireName: String) : DiagnosticName {
    DISABLED("disabled"),
    IDLE("idle"),
    SYNCING("syncing"),
    WAITING("waiting"),
    FAILED("failed"),
    HALTED("halted"),
}

enum class DiagnosticMaintenanceAction(override val wireName: String) : DiagnosticName {
    LOGS_EXPORTED("logs_exported"),
    LOGS_DELETED("logs_deleted"),
    RECORDS_DROPPED("records_dropped"),
}

/** The running app, for `app_started` and the export manifest. All of it is public build metadata. */
data class DiagnosticAppInfo(
    val version: String,
    val build: String,
    val bundleId: String,
    /** The API level, for example `35`. */
    val osVersion: String,
    val architecture: String,
)

/**
 * The closed vocabulary. A case names its category, its level, its fields and whether it is
 * worth a synchronous write; [DiagnosticSchema] repeats the field sets for the export, which
 * fails closed on anything it does not know. Add a case in both places, and update the privacy
 * notice in Settings and `docs/diagnostics.md` with it.
 */
sealed class DiagnosticEvent(
    val name: String,
    val category: DiagnosticCategory,
    val level: DiagnosticLevel = DiagnosticLevel.INFO,
    /** Terminal or high-risk facts reach storage before [Diagnostics.record] returns. */
    val isSynchronous: Boolean = false,
) {
    abstract val fields: Map<String, JsonValue>

    data class AppStarted(val app: DiagnosticAppInfo, val syncEnabled: Boolean) : DiagnosticEvent("app_started", DiagnosticCategory.APP) {
        override val fields get() = appFields(app) + mapOf("sync_enabled" to flag(syncEnabled))
    }

    data class Lifecycle(val state: DiagnosticLifecycle) : DiagnosticEvent("app_lifecycle", DiagnosticCategory.APP) {
        override val fields get() = mapOf("state" to text(state))
    }

    data class StorageFailure(
        val area: DiagnosticStorageArea,
        val operation: DiagnosticStorageOperation,
        val failure: DiagnosticFailure,
    ) : DiagnosticEvent("storage_failure", DiagnosticCategory.PERSISTENCE, DiagnosticLevel.ERROR, isSynchronous = true) {
        override val fields get() = mapOf("area" to text(area), "operation" to text(operation)) + failureFields(failure)
    }

    data class StorageState(val area: DiagnosticStorageArea, val state: DiagnosticStorageState) :
        DiagnosticEvent("storage_state", DiagnosticCategory.PERSISTENCE, DiagnosticLevel.WARNING) {
        override val fields get() = mapOf("area" to text(area), "state" to text(state))
    }

    data class Authentication(
        val purpose: DiagnosticAuthenticationPurpose,
        val outcome: DiagnosticAuthenticationOutcome,
        val durationMillis: Long,
        val failure: DiagnosticFailure? = null,
    ) : DiagnosticEvent("authentication", DiagnosticCategory.VAULT) {
        override val fields
            get() = mapOf("purpose" to text(purpose), "outcome" to text(outcome), "duration_ms" to duration(durationMillis)) +
                (failure?.let(::failureFields) ?: emptyMap())
    }

    /** @param keyword Only for a secure snippet. */
    data class SnippetCopy(val outcome: DiagnosticDeliveryOutcome, val kind: DiagnosticSnippetKind, val keyword: DiagnosticKeyword? = null) :
        DiagnosticEvent("snippet_copy", DiagnosticCategory.APP) {
        override val fields get() = mapOf("outcome" to text(outcome), "kind" to text(kind)) + keywordFields(kind, keyword)
    }

    /** `Insert Snippet` from another app's selection menu. Nothing about the selection or that app. */
    data class TextAction(
        val outcome: DiagnosticDeliveryOutcome,
        val selection: DiagnosticSelection,
        val kind: DiagnosticSnippetKind? = null,
        val keyword: DiagnosticKeyword? = null,
    ) : DiagnosticEvent("text_action", DiagnosticCategory.INTEGRATION) {
        override val fields
            get() = mapOf("outcome" to text(outcome), "selection" to text(selection)) +
                (if (kind == null) emptyMap() else mapOf("kind" to text(kind)) + keywordFields(kind, keyword))
    }

    data class VaultAction(val action: DiagnosticVaultAction) : DiagnosticEvent("vault_action", DiagnosticCategory.VAULT) {
        override val fields get() = mapOf("action" to text(action))
    }

    data class IncomingContent(val source: DiagnosticIncomingSource, val outcome: DiagnosticIncomingOutcome) :
        DiagnosticEvent("incoming_content", DiagnosticCategory.INTEGRATION) {
        override val fields get() = mapOf("source" to text(source), "outcome" to text(outcome))
    }

    data class LibraryTransfer(
        val operation: DiagnosticTransferOperation,
        val outcome: DiagnosticTransferOutcome,
        val durationMillis: Long,
        val ordinaryCount: Int? = null,
        val secureCount: Int? = null,
        val reason: DiagnosticTransferReason? = null,
    ) : DiagnosticEvent(
        "library_transfer",
        DiagnosticCategory.PERSISTENCE,
        if (outcome == DiagnosticTransferOutcome.FAILED) DiagnosticLevel.WARNING else DiagnosticLevel.INFO,
    ) {
        override val fields
            get() = buildMap {
                put("operation", text(operation))
                put("outcome", text(outcome))
                put("duration_ms", duration(durationMillis))
                ordinaryCount?.let { put("ordinary_count", count(it.toLong())) }
                secureCount?.let { put("secure_count", count(it.toLong())) }
                reason?.let { put("reason", text(it)) }
            }
    }

    /** @param haltCode A halt code of the sync engine; ignored unless it is a short lower-case identifier. */
    data class SyncState(val state: DiagnosticSyncState, val haltCode: String? = null) :
        DiagnosticEvent(
            "sync_state",
            DiagnosticCategory.SYNC,
            if (state == DiagnosticSyncState.HALTED) DiagnosticLevel.ERROR else DiagnosticLevel.INFO,
            isSynchronous = state == DiagnosticSyncState.HALTED,
        ) {
        override val fields
            get() = mapOf("state" to text(state)) +
                (haltCode?.takeIf(DiagnosticSchema::isIdentifier)?.let { mapOf("halt_reason" to JsonValue.Text(it)) } ?: emptyMap())
    }

    data class Maintenance(val action: DiagnosticMaintenanceAction, val count: Long? = null) :
        DiagnosticEvent("diagnostics_maintenance", DiagnosticCategory.DIAGNOSTICS) {
        override val fields get() = mapOf("action" to text(action)) + (count?.let { mapOf("count" to count(it)) } ?: emptyMap())
    }

    /** The first line of an export; never written to the log. */
    data class Manifest(
        val app: DiagnosticAppInfo,
        val exportedAt: String,
        val oldestEntryAt: String?,
        val newestEntryAt: String?,
        val fileCount: Int,
        val byteCount: Long,
        val skippedTrailingLines: Int,
    ) : DiagnosticEvent("diagnostics_manifest", DiagnosticCategory.DIAGNOSTICS) {
        override val fields
            get() = appFields(app) + buildMap {
                put("exported_at", JsonValue.Text(exportedAt))
                oldestEntryAt?.let { put("oldest_entry_at", JsonValue.Text(it)) }
                newestEntryAt?.let { put("newest_entry_at", JsonValue.Text(it)) }
                put("file_count", count(fileCount.toLong()))
                put("byte_count", count(byteCount))
                put("skipped_trailing_lines", count(skippedTrailingLines.toLong()))
            }
    }

    internal companion object {
        /** One day: a longer duration is a clock problem, not a measurement. */
        const val MAXIMUM_DURATION_MILLIS = 86_400_000L

        private fun text(name: DiagnosticName): JsonValue = JsonValue.Text(name.wireName)
        private fun flag(value: Boolean): JsonValue = JsonValue.Bool(value)
        private fun count(value: Long): JsonValue = JsonValue.Integer(value.coerceAtLeast(0))
        private fun duration(millis: Long): JsonValue = JsonValue.Integer(millis.coerceIn(0, MAXIMUM_DURATION_MILLIS))

        private fun failureFields(failure: DiagnosticFailure): Map<String, JsonValue> =
            mapOf("error_family" to text(failure.family), "error_code" to JsonValue.Integer(failure.code.toLong()))

        /** An ordinary keyword is not approved metadata, whatever the caller passes. */
        private fun keywordFields(kind: DiagnosticSnippetKind, keyword: DiagnosticKeyword?): Map<String, JsonValue> =
            if (kind != DiagnosticSnippetKind.SECURE || keyword == null) {
                emptyMap()
            } else {
                mapOf("keyword" to JsonValue.Text(keyword.value), "keyword_truncated" to flag(keyword.wasTruncated))
            }

        private fun appFields(app: DiagnosticAppInfo): Map<String, JsonValue> = mapOf(
            "app_version" to JsonValue.Text(app.version),
            "app_build" to JsonValue.Text(app.build),
            "bundle_id" to JsonValue.Text(app.bundleId),
            "platform" to JsonValue.Text("android"),
            "os" to JsonValue.Text(app.osVersion),
            "architecture" to JsonValue.Text(app.architecture),
        )
    }
}
