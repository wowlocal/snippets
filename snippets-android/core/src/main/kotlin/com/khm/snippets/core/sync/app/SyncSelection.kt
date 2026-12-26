package com.khm.snippets.core.sync.app

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.StrictDecodeFailure
import com.khm.snippets.core.state.StrictObject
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
) {
    init {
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

    /** What the selection means for the vault. Whether sync is on makes no difference to who owns it. */
    val policy: VaultProviderPolicy = object : VaultProviderPolicy {
        override val libraryOwnsVault: Boolean
            get() = known.let { !it.isReadable || it.selection.provider == SyncProviderId.GIT || it.selection.provider == SyncProviderId.ICLOUD }
        override val syncIsEnabled: Boolean get() = known.let { !it.isReadable || it.selection.isEnabled }
    }

    /** Base and journal of the library sync last ran with. */
    val activeLocations: ProtocolLocations? get() = current.location?.let(storage::protocolLocations)

    /** Durable when it returns. When it throws, the selection is the one before. */
    @Throws(IOException::class)
    fun change(next: (SyncSelection) -> SyncSelection): SyncSelection = synchronized(lock) {
        val selection = next(known.selection)
        if (known.isReadable && selection == known.selection) return selection
        io.writeAtomically(encode(selection), file, storage.tmpFolder)
        known = Known(selection, isReadable = true)
        selection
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
            return CanonicalJson.encode(JsonValue.Object(members))
        }

        @Throws(StrictDecodeFailure::class)
        fun decode(data: ByteArray): SyncSelection {
            val root = StrictObject(StrictObject.parseDocument(data), "", setOf("schemaVersion", "isEnabled", "provider", "location", "switch"))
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
                SyncSelection(provider(root, "provider"), root.bool("isEnabled"), switch, root.optionalString("location"))
            } catch (_: IllegalArgumentException) {
                StrictObject.fail(StrictDecodeFailure.Kind.INCONSISTENT, "")
            }
        }
    }
}
