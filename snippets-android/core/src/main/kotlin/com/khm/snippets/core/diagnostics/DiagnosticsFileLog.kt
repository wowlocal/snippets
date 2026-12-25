package com.khm.snippets.core.diagnostics

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.vault.MonotonicClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.Executor

/** What is retained now. [isAvailable] is false when the folder cannot be used at all. */
data class DiagnosticsSummary(val fileCount: Int, val byteCount: Long, val isAvailable: Boolean) {
    companion object {
        val Empty = DiagnosticsSummary(0, 0, isAvailable = true)
    }
}

/** Retention of `docs/diagnostics.md`; the same on every platform. */
data class DiagnosticsLimits(
    val maximumAgeMillis: Long = 14L * 24 * 60 * 60 * 1000,
    val rollAfterMillis: Long = 24L * 60 * 60 * 1000,
    val rollAtBytes: Long = 1L * 1024 * 1024,
    val maximumFiles: Int = 64,
    val maximumTotalBytes: Long = 24L * 1024 * 1024,
    val maximumExportBytes: Long = 25L * 1024 * 1024,
)

/**
 * The persistent log: JSON Lines in [folder], one writer per process (`docs/diagnostics.md`).
 *
 * [record] takes the time and the sequence number at once and writes on [executor], a
 * single-threaded one; a synchronous event is on storage when it returns. Nothing here throws
 * into the code that logs: a record that cannot be written is counted and the count is written
 * once writing works again.
 *
 * [summary], [export], [deleteAll] block on file access: call them off the main thread.
 *
 * @param folder created with mode 0700; files are 0600. It must be outside every backup.
 */
class DiagnosticsFileLog(
    private val folder: File,
    private val app: DiagnosticAppInfo,
    private val executor: Executor,
    private val clock: MonotonicClock = MonotonicClock.System,
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val limits: DiagnosticsLimits = DiagnosticsLimits(),
) : Diagnostics {

    sealed class ExportFailure(message: String) : Exception(message) {
        class StorageUnavailable : ExportFailure("the diagnostics folder is unavailable")

        /** A line that this build does not know, or a file that is not a plain file. Nothing was exported. */
        class CorruptLog : ExportFailure("a retained log does not match the export schema")
        class TooLarge : ExportFailure("the export exceeds the size limit")
    }

    data class Export(val recordCount: Int, val byteCount: Long, val skippedTrailingLines: Int)

    private class OpenFile(val file: File, val createdAtMillis: Long, var size: Long)

    private val sessionId = UUID.randomUUID().toString()
    private val startedAt = clock.nowMillis()

    // Guards everything below; held while a line is written, so lines never interleave.
    private val lock = Any()
    private val queue = ArrayDeque<ByteArray>()
    private var sequence = 0L
    private var dropped = 0L
    private var drainScheduled = false
    private var current: OpenFile? = null
    private val published = MutableStateFlow(DiagnosticsSummary.Empty)

    /** Follows every write and deletion. Call [refreshSummary] once at start. */
    val summary: StateFlow<DiagnosticsSummary> = published.asStateFlow()

    override fun record(event: DiagnosticEvent) {
        synchronized(lock) {
            val line = try {
                DiagnosticRecord(event, timestamp(wallMillis()), clock.nowMillis() - startedAt, sessionId, sequence).jsonLine()
            } catch (_: CanonicalJson.Failure) {
                // A value that has no JSON spelling (half a surrogate pair in a keyword).
                dropped += 1
                return
            }
            sequence += 1
            if (queue.size >= MAXIMUM_QUEUED) {
                queue.removeFirst()
                dropped += 1
            }
            queue.addLast(line)
            if (event.isSynchronous) {
                drain(force = true)
                return
            }
            if (drainScheduled) return
            drainScheduled = true
        }
        executor.execute { synchronized(lock) { drain(force = false) } }
    }

    /** Writes what is queued. */
    fun flush() = synchronized(lock) { drain(force = true) }

    fun refreshSummary() = synchronized(lock) { publishSummary() }

    /**
     * Validates every retained line against [DiagnosticSchema] and writes one JSON Lines file:
     * a manifest, then the records in time order. Only the torn last line of a file (a process
     * killed in the middle of a write) is skipped. [output] receives nothing unless everything
     * is valid; the caller closes it.
     */
    @Throws(ExportFailure::class, IOException::class)
    fun export(output: OutputStream): Export {
        val lines = ArrayList<ValidatedLine>()
        var byteCount = 0L
        var skipped = 0
        var fileCount = 0
        synchronized(lock) {
            drain(force = true)
            for (file in logFiles() ?: throw ExportFailure.StorageUnavailable()) {
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) throw ExportFailure.CorruptLog()
                // Checked before reading: a file grown by something else must not fill the heap.
                if (byteCount + file.length() > limits.maximumExportBytes) throw ExportFailure.TooLarge()
                val data = file.readBytes()
                if (data.isEmpty()) continue
                fileCount += 1
                var start = 0
                while (start < data.size) {
                    var end = start
                    while (end < data.size && data[end] != LINE_FEED) end += 1
                    val isTorn = end == data.size
                    if (end > start) {
                        val line = DiagnosticSchema.validate(data.copyOfRange(start, end))
                        when {
                            line != null -> {
                                lines += line
                                byteCount += end - start + 1
                            }
                            isTorn -> skipped += 1
                            else -> throw ExportFailure.CorruptLog()
                        }
                    }
                    start = end + 1
                }
            }
        }
        lines.sortWith(compareBy<ValidatedLine> { it.timestamp }.thenBy { it.sessionId }.thenBy { it.sequence })
        val exportedAt = timestamp(wallMillis())
        val manifest = DiagnosticRecord(
            DiagnosticEvent.Manifest(
                app = app,
                exportedAt = exportedAt,
                oldestEntryAt = lines.firstOrNull()?.timestamp,
                newestEntryAt = lines.lastOrNull()?.timestamp,
                fileCount = fileCount,
                byteCount = byteCount,
                skippedTrailingLines = skipped,
            ),
            timestamp = exportedAt,
            elapsedMillis = 0,
            sessionId = "export",
            sequence = 0,
        ).jsonLine()
        if (byteCount + manifest.size > limits.maximumExportBytes) throw ExportFailure.TooLarge()
        output.write(manifest)
        for (line in lines) {
            output.write(line.bytes)
            output.write(LINE_FEED.toInt())
        }
        output.flush()
        return Export(lines.size, byteCount + manifest.size, skipped)
    }

    /** Removes every retained log. The log goes on in a new file with the next record. */
    @Throws(IOException::class)
    fun deleteAll() = synchronized(lock) {
        queue.clear()
        current = null
        try {
            for (file in logFiles().orEmpty()) Files.deleteIfExists(file.toPath())
        } finally {
            publishSummary()
        }
    }

    // region Under the lock

    private fun drain(force: Boolean) {
        drainScheduled = false
        if (queue.isEmpty()) return
        val lines = ArrayList<ByteArray>()
        var pendingBytes = 0L
        try {
            while (queue.isNotEmpty()) {
                val line = queue.first()
                val open = current
                if (open != null && lines.isNotEmpty() && open.size + pendingBytes + line.size > limits.rollAtBytes) {
                    append(lines, force)
                    lines.clear()
                    pendingBytes = 0
                }
                queue.removeFirst()
                lines += line
                pendingBytes += line.size
            }
            append(lines, force)
            lines.clear()
            if (dropped > 0) {
                val report = DiagnosticEvent.Maintenance(DiagnosticMaintenanceAction.RECORDS_DROPPED, dropped)
                append(listOf(DiagnosticRecord(report, timestamp(wallMillis()), clock.nowMillis() - startedAt, sessionId, sequence++).jsonLine()), force)
                dropped = 0
            }
        } catch (_: IOException) {
            dropped += lines.size
            current = null
        }
        publishSummary()
    }

    private fun append(lines: List<ByteArray>, force: Boolean) {
        val data = Bytes.concat(*lines.toTypedArray())
        val target = writableFile(data.size)
        FileOutputStream(target.file, true).use { stream ->
            stream.write(data)
            if (force) stream.fd.sync()
        }
        target.size += data.size
    }

    /** The file to append to: the current one, the newest of an earlier process, or a new one. */
    private fun writableFile(incoming: Int): OpenFile {
        val now = wallMillis()
        val open = current ?: reusableFile()
        if (open != null && open.file.exists() && open.size + incoming <= limits.rollAtBytes &&
            now - open.createdAtMillis in 0 until limits.rollAfterMillis
        ) {
            current = open
            return open
        }
        createFolder()
        var suffix = 0
        while (true) {
            val name = FILE_PREFIX + FILE_TIME.format(Instant.ofEpochMilli(now)) + (if (suffix == 0) "" else "-$suffix") + FILE_SUFFIX
            val file = File(folder, name)
            suffix += 1
            if (file.exists()) continue
            createOwnerOnly(file.toPath())
            return OpenFile(file, now, 0).also {
                current = it
                enforceRetention(now)
            }
        }
    }

    /** The newest log, unless its last line is torn: a torn line may only be the last of its file. */
    private fun reusableFile(): OpenFile? {
        val newest = logFiles()?.lastOrNull() ?: return null
        val path = newest.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        val created = createdAt(newest) ?: return null
        val size = newest.length()
        if (size > 0) {
            RandomAccessFile(newest, "r").use {
                it.seek(size - 1)
                if (it.read() != LINE_FEED.toInt()) return null
            }
        }
        return OpenFile(newest, created, size)
    }

    private fun enforceRetention(now: Long) {
        val files = logFiles().orEmpty().toMutableList()
        val active = current?.file
        fun delete(file: File) {
            if (file == active) return
            try {
                Files.deleteIfExists(file.toPath())
            } catch (_: IOException) {
                // Tried again when the next file is created.
            }
            files.remove(file)
        }
        for (file in files.toList()) {
            val created = createdAt(file) ?: file.lastModified()
            if (now - created > limits.maximumAgeMillis) delete(file)
        }
        while (files.size > limits.maximumFiles) delete(files.first { it != active })
        // Room for the file that is being written, so the folder never exceeds its cap.
        while (files.size > 1 && files.sumOf { it.length() } + limits.rollAtBytes > limits.maximumTotalBytes) {
            delete(files.first { it != active })
        }
    }

    /** Oldest first (the names sort by time), or null when the folder exists but cannot be listed. */
    private fun logFiles(): List<File>? {
        if (!folder.exists()) return emptyList()
        val files = folder.listFiles { file -> file.name.startsWith(FILE_PREFIX) && file.name.endsWith(FILE_SUFFIX) } ?: return null
        return files.sortedWith(compareBy<File> { createdAt(it) ?: 0L }.thenBy { it.name })
    }

    private fun publishSummary() {
        val files = logFiles()
        published.value = if (files == null) {
            DiagnosticsSummary(0, 0, isAvailable = false)
        } else {
            DiagnosticsSummary(files.size, files.sumOf { it.length() }, isAvailable = true)
        }
    }

    // endregion

    private fun createFolder() {
        val path = folder.toPath()
        Files.createDirectories(path)
        if (supportsPosix(path)) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
    }

    private fun createOwnerOnly(path: Path) {
        Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close()
        if (supportsPosix(path)) Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"))
    }

    private fun supportsPosix(path: Path): Boolean = path.fileSystem.supportedFileAttributeViews().contains("posix")

    private fun createdAt(file: File): Long? {
        val stamp = file.name.removePrefix(FILE_PREFIX).take(FILE_TIME_LENGTH)
        return try {
            Instant.from(FILE_TIME.parse(stamp)).toEpochMilli()
        } catch (_: java.time.DateTimeException) {
            null
        }
    }

    private fun timestamp(unixMillis: Long): String = TIMESTAMP.format(Instant.ofEpochMilli(unixMillis))

    private companion object {
        const val MAXIMUM_QUEUED = 2_000
        const val LINE_FEED = '\n'.code.toByte()
        const val FILE_PREFIX = "snippets-"
        const val FILE_SUFFIX = ".jsonl"
        const val FILE_TIME_LENGTH = 17
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

        // `yyyyMMddHHmmssSSS` without separators does not parse on the JDK 8 formatter, so built by hand.
        val FILE_TIME: DateTimeFormatter = java.time.format.DateTimeFormatterBuilder()
            .appendValue(java.time.temporal.ChronoField.YEAR, 4)
            .appendValue(java.time.temporal.ChronoField.MONTH_OF_YEAR, 2)
            .appendValue(java.time.temporal.ChronoField.DAY_OF_MONTH, 2)
            .appendValue(java.time.temporal.ChronoField.HOUR_OF_DAY, 2)
            .appendValue(java.time.temporal.ChronoField.MINUTE_OF_HOUR, 2)
            .appendValue(java.time.temporal.ChronoField.SECOND_OF_MINUTE, 2)
            .appendValue(java.time.temporal.ChronoField.MILLI_OF_SECOND, 3)
            .toFormatter()
            .withZone(ZoneOffset.UTC)
    }
}
