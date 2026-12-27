package com.khm.snippets.core.sync.app

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.StrictDecodeFailure
import com.khm.snippets.core.state.StrictObject
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.vault.VaultProviderPolicy
import java.io.File
import java.io.IOException

/** The providers sync can run with. [storedName] is written to disk and never changes. */
enum class SyncProviderId(val storedName: String) {
    ICLOUD("icloud"),
    GIT("git"),
    SNIPPETS_CLOUD("snippets-cloud"),
}

/** The key these files were asked for with ([StorageLocations.protocolLocations]), which names their folder. */
internal val ProtocolLocations.locationKey: String get() = folder.name

/** Which provider this library syncs with, and whether it does. */
data class SyncSelection(
    /** `null` until the user has chosen one. It stays selected while sync is off. */
    val provider: SyncProviderId? = null,
    val isEnabled: Boolean = false,
    /** The change to [provider] whose first round has not ended in sync yet. */
    val unfinishedSwitch: ProviderSwitch? = null,
    /**
     * The [locationKey] of the library sync last ran with: whose base and
     * journal the vault has to respect, also while sync is off.
     */
    val location: String? = null,
    /** The stop that switched sync off, because it could not be saved itself. Explained until sync is switched on again. */
    val switchedOffBy: SyncEngineState.Halted? = null,
) {
    init {
        require(switchedOffBy == null || !isEnabled) { "sync that is on was not switched off" }
        require(!isEnabled || provider != null) { "sync needs a provider" }
        require(unfinishedSwitch == null || unfinishedSwitch.target == provider) { "a switch names the selected provider" }
    }
}

/**
 * A committed change of the provider (`ProviderSwitchReceipt` in its phase `targetSelected`).
 *
 * @property targetLocation the [locationKey] of the library that was chosen. The
 *   connection must not move to another one before the switch has finished.
 */
data class ProviderSwitch(val source: SyncProviderId, val target: SyncProviderId, val targetLocation: String)

/**
 * `Sync/selection.json`: the provider, the sync preference and an unfinished switch.
 *
 * Swift keeps the first two in `UserDefaults` and the third in a receipt of its own, so it writes
 * the receipt in two phases around the preference and repairs the difference at launch. Here all
 * three are one file, replaced atomically: before that write the old provider is selected, and
 * after it the new one with its unfinished switch. There is nothing to repair, and no first phase.
 *
 * A file that cannot be understood selects nothing and counts as "a library owns the vault": sync
 * does not start until the user chooses a provider again, and nothing mints a vault.
 *
 * Thread-safe. Reading is from memory; changing blocks on file I/O.
 */
class SelectionStore(private val storage: StorageLocations, private val io: DurableFileIo = DurableFileIo.Default) {

    private val file = File(storage.syncFolder, "selection.json")
    private val lock = Any()

    private class Known(val selection: SyncSelection, val isReadable: Boolean)

    @Volatile private var known: Known = load()

    val current: SyncSelection get() = known.selection
    val isReadable: Boolean get() = known.isReadable

    /**
     * What the selection means for the vault. Whether sync is on makes no difference to who owns it.
     * A Snippets Cloud library has no vault of its own: it carries secure snippets, and nothing says
     * which vault they belong to. Unlike Swift, a device without a vault makes none there, also while
     * sync is off: it would turn up in the library with the next round.
     */
    val policy: VaultProviderPolicy = object : VaultProviderPolicy {
        override val libraryOwnsVault: Boolean
            get() = known.let { !it.isReadable || it.selection.provider == SyncProviderId.GIT || it.selection.provider == SyncProviderId.ICLOUD }
        override val isLibraryVaultUndecided: Boolean get() = known.selection.provider == SyncProviderId.SNIPPETS_CLOUD
        override val syncIsEnabled: Boolean get() = known.let { !it.isReadable || it.selection.isEnabled }
        override fun holdSyncOff(): AutoCloseable? = activity.holdOff()
    }

    /** What the coordinator does with this selection. */
    internal val activity = SyncActivity()

    /** Base and journal of the library sync last ran with. */
    val activeLocations: ProtocolLocations? get() = current.location?.let(storage::protocolLocations)

    /**
     * Durable when it returns, but for one case: a write that reported a failure, landed, and could
     * not be taken back counts as made. When it throws, the selection is the one before, also for
     * the next launch.
     */
    @Throws(IOException::class)
    fun change(next: (SyncSelection) -> SyncSelection): SyncSelection = synchronized(lock) {
        val selection = next(known.selection)
        if (known.isReadable && selection == known.selection) return selection
        val before = io.read(file)
        try {
            io.writeAtomically(encode(selection), file, storage.tmpFolder)
        } catch (failure: IOException) {
            // It may have landed all the same, and the next launch would do what was refused here.
            if (hasLanded(selection) && !takeBack(before)) return adopt(selection)
            throw failure
        }
        adopt(selection)
    }

    private fun adopt(selection: SyncSelection): SyncSelection {
        known = Known(selection, isReadable = true)
        return selection
    }

    private fun hasLanded(selection: SyncSelection): Boolean =
        (io.read(file) as? FileRead.Bytes)?.data.contentEquals(encode(selection))

    /** @return `false` when the file still says what could not be saved. */
    private fun takeBack(before: FileRead): Boolean {
        try {
            when (before) {
                is FileRead.Bytes -> io.writeAtomically(before.data, file, storage.tmpFolder)
                is FileRead.Missing -> io.removeDurably(file)
                is FileRead.Unreadable -> return false
            }
        } catch (_: IOException) {
            // This one may have landed as well.
            return when (val now = io.read(file)) {
                is FileRead.Bytes -> before is FileRead.Bytes && now.data.contentEquals(before.data)
                is FileRead.Missing -> before is FileRead.Missing
                is FileRead.Unreadable -> false
            }
        }
        return true
    }

    /** Reads a file that could not be read again. */
    fun reload() = synchronized(lock) {
        if (!known.isReadable) known = load()
    }

    private fun load(): Known = when (val read = io.read(file)) {
        is FileRead.Missing -> Known(SyncSelection(), isReadable = true)
        is FileRead.Unreadable -> Known(SyncSelection(), isReadable = false)
        is FileRead.Bytes -> try {
            Known(decode(read.data), isReadable = true)
        } catch (_: StrictDecodeFailure) {
            Known(SyncSelection(), isReadable = false)
        }
    }

    internal companion object {
        private const val SCHEMA_VERSION = 1L
        private val MEMBERS = setOf("schemaVersion", "isEnabled", "provider", "location", "switch", "stop")

        fun encode(selection: SyncSelection): ByteArray {
            val members = linkedMapOf<String, JsonValue>(
                "schemaVersion" to JsonValue.Integer(SCHEMA_VERSION),
                "isEnabled" to JsonValue.Bool(selection.isEnabled),
            )
            selection.provider?.let { members["provider"] = JsonValue.Text(it.storedName) }
            selection.location?.let { members["location"] = JsonValue.Text(it) }
            selection.unfinishedSwitch?.let {
                members["switch"] = JsonValue.Object(
                    mapOf(
                        "source" to JsonValue.Text(it.source.storedName),
                        "target" to JsonValue.Text(it.target.storedName),
                        "targetLocation" to JsonValue.Text(it.targetLocation),
                    ),
                )
            }
            selection.switchedOffBy?.let { stop ->
                members["stop"] = JsonValue.Object(
                    mapOf(
                        "reason" to JsonValue.Text(stop.reason.rawValue),
                        "code" to JsonValue.Text(stop.detail.code),
                        "arguments" to JsonValue.Object(stop.detail.arguments.mapValues { JsonValue.Text(it.value) }),
                    ),
                )
            }
            return CanonicalJson.encode(JsonValue.Object(members))
        }

        @Throws(StrictDecodeFailure::class)
        fun decode(data: ByteArray): SyncSelection {
            val root = StrictObject(StrictObject.parseDocument(data), "", MEMBERS)
            if (root.long("schemaVersion") != SCHEMA_VERSION) StrictObject.fail(StrictDecodeFailure.Kind.INVALID_VALUE, "schemaVersion")
            fun provider(from: StrictObject, key: String): SyncProviderId? = from.optionalString(key)?.let { name ->
                SyncProviderId.entries.firstOrNull { it.storedName == name }
                    ?: StrictObject.fail(StrictDecodeFailure.Kind.INVALID_VALUE, from.pathOf(key))
            }
            fun required(from: StrictObject, key: String): SyncProviderId =
                provider(from, key) ?: StrictObject.fail(StrictDecodeFailure.Kind.MISSING_KEY, from.pathOf(key))
            val switch = root.optional("switch")?.let { value ->
                val found = StrictObject(value, "switch", setOf("source", "target", "targetLocation"))
                ProviderSwitch(required(found, "source"), required(found, "target"), found.string("targetLocation"))
            }
            return try {
                val stop = root.optional("stop")?.let { stop(StrictObject(it, "stop", setOf("reason", "code", "arguments"))) }
                SyncSelection(provider(root, "provider"), root.bool("isEnabled"), switch, root.optionalString("location"), stop)
            } catch (_: IllegalArgumentException) {
                StrictObject.fail(StrictDecodeFailure.Kind.INCONSISTENT, "")
            }
        }

        private fun stop(from: StrictObject): SyncEngineState.Halted {
            val reason = HaltReason.fromRawValue(from.string("reason"))
                ?: StrictObject.fail(StrictDecodeFailure.Kind.INVALID_VALUE, from.pathOf("reason"))
            val arguments = from.required("arguments").objectOrNull
                ?: StrictObject.fail(StrictDecodeFailure.Kind.WRONG_TYPE, from.pathOf("arguments"))
            val texts = arguments.mapValues { (_, value) ->
                value.textOrNull ?: StrictObject.fail(StrictDecodeFailure.Kind.WRONG_TYPE, from.pathOf("arguments"))
            }
            return SyncEngineState.Halted(reason, HaltDetail.of(from.string("code"), texts))
        }
    }
}
