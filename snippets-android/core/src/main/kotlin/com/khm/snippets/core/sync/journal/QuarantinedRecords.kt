package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Fetched records that could not be opened, kept for diagnosis beside the journal
 * (`SyncEngine.quarantine`): `Quarantine/<UPPERCASE ID>.blob` in the provider's folder,
 * holding the sealed blob exactly as it arrived.
 *
 * Nothing ever reads, applies or prunes them, and a later unreadable generation of the
 * same record replaces the earlier one. What keeps such a record from being lost is the
 * cursor, which the engine does not move past it; so a failed write here is only worth a
 * diagnostic.
 */
class QuarantinedRecords(
    val folder: File,
    private val temporaryDirectory: File,
    private val io: DurableFileIo = DurableFileIo.Default,
) {

    constructor(storage: StorageLocations, provider: ProtocolLocations, io: DurableFileIo = DurableFileIo.Default) :
        this(provider.quarantineFolder, storage.tmpFolder, io)

    fun fileFor(record: WireRecord): File = File(folder, "${Uuids.uppercase(record.id)}.blob")

    /** Stores [record]'s blob, creating the folder when needed. Returns why it could not, or `null`. Blocks. */
    fun store(record: WireRecord): IOException? = try {
        Files.createDirectories(folder.toPath())
        io.writeAtomically(record.blob, fileFor(record), temporaryDirectory)
        null
    } catch (failure: IOException) {
        failure
    }
}
