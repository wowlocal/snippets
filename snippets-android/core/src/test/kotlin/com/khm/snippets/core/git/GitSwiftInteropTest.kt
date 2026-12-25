package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.SwiftGitPeer
import com.khm.snippets.core.git.testing.SwiftGitPeer.Companion.text
import com.khm.snippets.core.git.testing.SwiftGitPeer.Companion.textOrNull
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.assertTransportFailure
import com.khm.snippets.core.git.testing.commitCount
import com.khm.snippets.core.git.testing.files
import com.khm.snippets.core.git.testing.permanent
import com.khm.snippets.core.git.testing.snippetFiles
import com.khm.snippets.core.git.testing.transport
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.vault.LibraryVaultIdentity
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import java.io.File
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * The Kotlin transport and the shipping Swift transport taking turns on one bare
 * repository, in both storage modes: `tools/swift-interop/checks/git-transport/run.sh`.
 *
 * After every turn both devices must hold the same records with the same versions and
 * positions, and `git fsck --strict` must find nothing.
 */
class GitSwiftInteropTest {
    /** What a device holds for one id. */
    private data class Held(val envelope: String, val rev: String, val version: String)

    /** One device of either implementation, with what it has fetched and stored so far. */
    private abstract class Device(val name: String) {
        val held = sortedMapOf<String, Held>()
        var cursor: String? = null

        /** A fetch from [cursor]: the new cursor and the records, by id. */
        protected abstract suspend fun fetchRecords(): Pair<String?, Map<String, Held>>

        /** The version of every accepted record; null for a conflict. */
        protected abstract suspend fun submitRecords(records: List<Pair<SyncEnvelope, String?>>): Map<String, Held?>

        /** The refusal every data-plane call must meet. */
        abstract suspend fun assertStopped(detail: String)
        abstract suspend fun scope(): Pair<String, String>

        /** One round's reading half: the preflight decides which head the fetch sees. */
        suspend fun fetch(): Int {
            scope()
            val (next, records) = fetchRecords()
            held += records
            cursor = next
            return records.size
        }

        suspend fun submit(envelopes: List<SyncEnvelope>): Set<String> {
            val outcomes = submitRecords(envelopes.map { it to held[it.id.toString()]?.version })
            for ((id, outcome) in outcomes) if (outcome != null) held[id] = outcome
            return outcomes.filterValues { it == null }.keys
        }
    }

    private class KotlinDevice(
        private val fixture: GitFixture, name: String, material: ByteArray, mode: GitLibraryMode, dataset: UUID? = null,
    ) : Device("kotlin-$name") {
        private val sealer = SyncKeyMaterial.sealer(material)
        val transport = fixture.transport(
            this.name, plainText = if (mode == GitLibraryMode.PLAIN_TEXT) GitPlainCodec(sealer) else null,
            expectedMode = mode, expectedDatasetId = dataset,
        )

        override suspend fun fetchRecords(): Pair<String?, Map<String, Held>> {
            val fetch = transport.fetchChanges(cursor?.let(::SyncCursor))
            return fetch.cursor?.rawValue to fetch.records.associate { record ->
                val envelope = WireCodec.open(record, sealer).canonicalBytes().decodeToString()
                record.id.toString() to Held(envelope, record.rev, record.recordVersion!!.data.decodeToString())
            }
        }

        override suspend fun submitRecords(records: List<Pair<SyncEnvelope, String?>>): Map<String, Held?> {
            val sealed = records.map { (envelope, version) ->
                WireCodec.seal(envelope, sealer).copy(recordVersion = version?.let { SyncRecordVersion(it.toByteArray()) })
            }
            val submission = transport.submit(sealed, at = null)
            return submission.results.zip(records).associate { (result, record) ->
                result.id.toString() to when (val outcome = result.outcome) {
                    is SyncSubmitOutcome.Accepted ->
                        Held(record.first.canonicalBytes().decodeToString(), outcome.rev, outcome.recordVersion.data.decodeToString())
                    is SyncSubmitOutcome.Rejected -> null.also { assertTrue(outcome.rejection is SyncRejection.Conflict, "$outcome") }
                }
            }
        }

        override suspend fun assertStopped(detail: String) {
            assertTransportFailure(permanent(detail)) { transport.preflightScope() }
            assertTransportFailure(permanent(detail)) { transport.fetchChanges(null) }
        }

        override suspend fun scope(): Pair<String, String> {
            val scope = transport.preflightScope()
            return Bytes.toHex(scope.identity!!.data) to Bytes.toHex(scope.datasetIdentity!!.data)
        }
    }

    private class SwiftDevice(
        private val peer: SwiftGitPeer, fixture: GitFixture, name: String, material: ByteArray, mode: GitLibraryMode, dataset: UUID? = null,
    ) : Device("swift-$name") {
        init {
            peer.ask(
                "do" to "open", "device" to this.name, "url" to fixture.url, "username" to fixture.username,
                "password" to fixture.password, "cache" to fixture.cacheDirectory(this.name).path,
                "material" to Base64Std.encode(material), "mode" to mode.recordProfile, "expectedDataset" to dataset,
            )
        }

        suspend fun ask(command: String, vararg members: Pair<String, Any?>): JsonObject =
            withContext(Dispatchers.IO) { peer.ask("do" to command, "device" to name, *members) }

        private fun held(record: JsonObject): Held =
            Held(assertNotNull(record.textOrNull("envelope"), "Swift could not open a record"), record.text("rev"), record.text("version"))

        override suspend fun fetchRecords(): Pair<String?, Map<String, Held>> {
            val fetch = ask("fetch", "cursor" to cursor)
            return fetch.textOrNull("cursor") to
                fetch.getValue("records").jsonArray.associate { it.jsonObject.text("id") to held(it.jsonObject) }
        }

        override suspend fun submitRecords(records: List<Pair<SyncEnvelope, String?>>): Map<String, Held?> {
            val answer = ask(
                "submit",
                "records" to records.map { (envelope, version) ->
                    mapOf("envelope" to envelope.canonicalBytes().decodeToString(), "version" to version)
                },
            )
            return records.zip(answer.getValue("results").jsonArray).associate { (record, element) ->
                val result = element.jsonObject
                assertTrue("rejected" !in result, "$result")
                record.first.id.toString() to result.textOrNull("accepted")
                    ?.let { Held(record.first.canonicalBytes().decodeToString(), it, result.text("version")) }
            }
        }

        override suspend fun assertStopped(detail: String) = withContext(Dispatchers.IO) {
            for (command in listOf("preflight", "fetch")) {
                val error = assertNotNull(peer.errorOf("do" to command, "device" to name), command)
                assertTrue(detail in error, "$command: $error")
            }
        }

        override suspend fun scope(): Pair<String, String> =
            ask("preflight").let { it.text("identity") to it.text("datasetIdentity") }
    }

    /** Envelopes of every kind a library holds, reproducible from the seed. */
    private class Edits(seed: Int, private val device: String) {
        private val random = Random(seed)
        private var clock = 1_786_579_200_000

        private val names = listOf(
            "Signature", "Café ☕️ \"quoted\"", "", "Привет, мир", "- [x] yes: no # not a comment", "---", "日本語", "  padded  ",
            "Wi-Fi / VPN", "e\u0301\u0327 marks", "tab\tand\nnewline", "🔑",
        )
        private val bodies = listOf(
            "Best regards", "", "two\nlines\n", "crlf\r\nbody\r\n", "---\nname: fake\n---\nreal", "\uFEFFmark", "тест 🙂", "\r", "a\u0000b", "x".repeat(5_000),
        )
        private val tags = listOf("work", "Ünï", "two words", "tag,with,commas", "[bracket]", "'quoted'", "日本語")

        private fun next(): Hlc {
            clock += 1 + random.nextInt(5_000)
            return Hlc.of(clock, random.nextInt(4), device)
        }

        private fun fields() = SyncEnvelope.Fields(
            names.random(random), listOf("", "sig", "wi fi", "Ключ").random(random), bodies.random(random).toByteArray(),
            tags.shuffled(random).take(random.nextInt(4)), random.nextBoolean(), random.nextBoolean(),
            random.nextDouble() * 8e8, if (random.nextInt(8) == 0) -0.0 else random.nextInt(800_000_000).toDouble(),
        )

        /** A new value for `id`: readable, secure, carrying an extension, or a deletion. */
        fun value(id: UUID): SyncEnvelope {
            val hlc = next()
            return when (random.nextInt(10)) {
                0, 1 -> SyncEnvelope(id, hlc, device, secure = true, deleted = false, fields = fields())
                2 -> SyncEnvelope(
                    id, hlc, device, secure = false, deleted = false, fields = fields(), x = mapOf("future.flag" to JsonValue.of(true)),
                )
                3, 4 -> SyncEnvelope.tombstone(id, secure = false, hlc = hlc, origin = device)
                else -> SyncEnvelope(id, hlc, device, secure = false, deleted = false, fields = fields())
            }
        }

        /** Some new ids and some of `known`. */
        fun batch(known: Collection<String>): List<SyncEnvelope> {
            val ids = known.shuffled(random).take(random.nextInt(6)).map(UUID::fromString) +
                List(random.nextInt(1, 5)) { UUID(random.nextLong(), random.nextLong()) }
            return ids.shuffled(random).map(::value)
        }
    }

    private suspend fun assertAgree(fixture: GitFixture, first: Device, second: Device, label: String) {
        assertEquals(first.held.keys, second.held.keys, label)
        for ((id, held) in first.held) assertEquals(held, second.held[id], "$label: $id")
        assertEquals(first.cursor, second.cursor, label)
        fixture.assertStrictlyValid()
    }

    /** Each edits in turn what the other left; both fetch deltas from their own cursors. */
    private suspend fun takeTurns(fixture: GitFixture, first: Device, second: Device, turns: Int, seed: Int) {
        val edits = listOf(Edits(seed, "aaaaaaa1"), Edits(seed + 1, "bbbbbbb2"))
        val devices = listOf(first, second)
        for (turn in 0 until turns) {
            val label = "turn $turn by ${devices[turn % 2].name}"
            val conflicts = devices[turn % 2].submit(edits[turn % 2].batch(first.held.keys))
            assertEquals(emptySet(), conflicts, label)
            for (device in devices.shuffled(Random(seed + turn))) device.fetch()
            assertAgree(fixture, first, second, label)
        }
        for (device in devices) assertEquals(0, device.fetch(), "an idle fetch of ${device.name}")
    }

    private fun forEachMode(body: suspend (GitFixture, SwiftGitPeer, GitLibraryMode) -> Unit) {
        SwiftGitPeer().use { peer ->
            for (mode in GitLibraryMode.entries) withGitFixture { fixture -> body(fixture, peer, mode) }
        }
    }

    /** Created and keyed by Swift; Kotlin joins with nothing but the code, and both edit. */
    @Test fun aLibraryMadeBySwiftIsSharedWithKotlin() = forEachMode { fixture, peer, mode ->
        val dataset = UUID.randomUUID()
        val material = Bytes.random(64)
        val recovery = peer.ask("do" to "sealRecovery", "dataset" to dataset, "material" to Base64Std.encode(material))
        val vault = peer.ask(
            "do" to "sealVault", "dataset" to dataset, "material" to Base64Std.encode(material), "code" to recovery.text("code"),
        )
        val swift = SwiftDevice(peer, fixture, "creator", material, mode)
        val files = mapOf(GitSyncRecovery.PATH to recovery.text("file"), GitSyncVault.PATH to vault.text("file"))
        swift.ask("initialize", "dataset" to dataset, "mode" to mode.recordProfile, "files" to files)

        val setup = fixture.transport("setup")
        assertEquals(GitSyncTransport.RepositoryState.Library(dataset, mode), setup.inspectRepository())
        val kit = GitSyncRecovery.Kit.fromCode(recovery.text("code").lowercase(), dataset)
        val opened = GitSyncRecovery.open(assertNotNull(setup.readFile(GitSyncRecovery.PATH)), kit)
        assertContentEquals(material, opened)
        val identity = GitSyncVault.open(assertNotNull(setup.readFile(GitSyncVault.PATH)), opened, dataset)
        val key = KeyWrap.unwrap(identity.wrapRecovery, kit.secret(), KeyWrap.Purpose.RECOVERY, identity.kid, identity.vaultSaltBytes!!)
        assertEquals(vault.text("vaultKey"), Base64Std.encode(key))

        val kotlin = KotlinDevice(fixture, "joiner", opened, mode, dataset)
        assertEquals(swift.scope(), kotlin.scope())
        takeTurns(fixture, swift, kotlin, turns = 12, seed = 11)
        replaceKeys(fixture, peer, mode, dataset, bySwift = false, old = listOf(swift, kotlin))
    }

    /** The same the other way round. */
    @Test fun aLibraryMadeByKotlinIsSharedWithSwift() = forEachMode { fixture, peer, mode ->
        val dataset = UUID.randomUUID()
        val material = Bytes.random(64)
        val kit = GitSyncRecovery.Kit.generate(dataset)
        val vaultKey = Bytes.random(32)
        val vaultSalt = Bytes.random(32)
        val identity = LibraryVaultIdentity(
            "k-kotlin-fixture", Base64Url.encode(vaultSalt),
            VaultKdfParameters(PassphraseKdf.ALGORITHM, PassphraseKdf.ITERATIONS, "AAECAwQFBgcICQoLDA0ODw"),
            KeyWrap.wrap(vaultKey, kit.secret(), KeyWrap.Purpose.RECOVERY, "k-kotlin-fixture", vaultSalt),
        )
        val kotlin = KotlinDevice(fixture, "creator", material, mode)
        kotlin.transport.initializeRepository(
            dataset,
            mapOf(GitSyncRecovery.PATH to GitSyncRecovery.seal(material, kit), GitSyncVault.PATH to GitSyncVault.seal(identity, material, dataset)),
            mode,
        )

        val swift = SwiftDevice(peer, fixture, "joiner", material, mode, dataset)
        val state = swift.ask("inspect")
        assertEquals(listOf("library", dataset.toString(), mode.recordProfile), listOf(state.text("state"), state.text("dataset"), state.text("mode")))
        val recoveryFile = swift.ask("readFile", "path" to GitSyncRecovery.PATH).text("content")
        assertEquals(
            Base64Std.encode(material),
            peer.ask("do" to "openRecovery", "dataset" to dataset, "code" to kit.code, "file" to recoveryFile).text("material"),
        )
        val vaultFile = swift.ask("readFile", "path" to GitSyncVault.PATH).text("content")
        val vault = peer.ask(
            "do" to "openVault", "dataset" to dataset, "code" to kit.code, "file" to vaultFile, "material" to Base64Std.encode(material),
        )
        assertEquals(listOf(identity.kid, Base64Std.encode(vaultKey)), listOf(vault.text("kid"), vault.text("vaultKey")))

        assertEquals(kotlin.scope(), swift.scope())
        takeTurns(fixture, kotlin, swift, turns = 12, seed = 23)
        replaceKeys(fixture, peer, mode, dataset, bySwift = true, old = listOf(kotlin, swift))
    }

    /** One side replaces the library; both old devices stop, and new ones upload and share the new one. */
    private suspend fun replaceKeys(
        fixture: GitFixture, peer: SwiftGitPeer, mode: GitLibraryMode, dataset: UUID, bySwift: Boolean, old: List<Device>,
    ) {
        fixture.commitAsAnotherWriter { File(it, "NOTES.md").writeText("notes\n") }
        val library = old[0].held.values.map { SyncEnvelope.parse(it.envelope.toByteArray()) }
        val replacement = UUID.randomUUID()
        val material = Bytes.random(64)
        val head = fixture.head()
        val file = GitSyncRecovery.seal(material, GitSyncRecovery.Kit.generate(replacement))
        if (bySwift) {
            (old.single { it is SwiftDevice } as SwiftDevice).ask(
                "replaceLibrary", "dataset" to dataset, "newDataset" to replacement, "mode" to mode.recordProfile,
                "expectedHead" to head.hex, "files" to mapOf(GitSyncRecovery.PATH to Base64Std.encode(file)),
            )
        } else {
            fixture.transport("rotation").replaceLibrary(dataset, replacement, mapOf(GitSyncRecovery.PATH to file), mode, head)
        }
        assertEquals(listOf("NOTES.md", "README.md", "keys/recovery.json", "snippets-sync.json"), fixture.files())
        assertEquals(head.hex, fixture.bareGit("rev-parse", "main^"))
        // The creators are not pinned to a dataset by their configuration; a pinned scope is a reviewed reset for them.
        old.last().assertStopped("git_library_replaced")

        val swift = SwiftDevice(peer, fixture, "rotated", material, mode, replacement)
        val kotlin = KotlinDevice(fixture, "rotated", material, mode, replacement)
        val (uploader, joiner) = if (bySwift) swift to kotlin else kotlin to swift
        assertEquals(emptySet(), uploader.submit(library))
        uploader.fetch()
        joiner.fetch()
        assertEquals(library.map { it.id.toString() }.toSet(), joiner.held.keys)
        assertAgree(fixture, uploader, joiner, "after replacing the keys")
        takeTurns(fixture, uploader, joiner, turns = 4, seed = 31)
    }

    /** Both push at the same moment: one loses each race, starts over, and nothing is lost. */
    @Test fun simultaneousWritersConverge() = forEachMode { fixture, peer, mode ->
        val material = Bytes.random(64)
        fixture.transport("setup").initializeRepository(mode = mode)
        val kotlin = KotlinDevice(fixture, "racer", material, mode)
        val swift = SwiftDevice(peer, fixture, "racer", material, mode)
        val edits = mapOf(kotlin to Edits(41, "aaaaaaa1"), swift to Edits(42, "bbbbbbb2"))
        repeat(6) { round ->
            val shared = kotlin.held.keys.toList()
            coroutineScope {
                val conflicts = listOf(kotlin, swift).map { device ->
                    async(Dispatchers.Default) { device.submit(edits.getValue(device).batch(shared)) }
                }.map { it.await() }
                // Nobody conflicts over an id only one of them touched.
                assertTrue(conflicts.flatten().all { it in shared }, "round $round")
            }
            kotlin.fetch()
            swift.fetch()
            kotlin.fetch()
            assertAgree(fixture, kotlin, swift, "round $round")
        }
    }

    /**
     * Files edited, added, copied, renamed, broken off and deleted by hand: whoever sees
     * them first rewrites them, and the other reads the same revisions, versions and files.
     */
    @Test fun handEditsReadTheSameOnBothSides() {
        SwiftGitPeer().use { peer ->
            for (seed in 0 until 6) withGitFixture { fixture -> handEdits(fixture, peer, seed) }
        }
    }

    private suspend fun handEdits(fixture: GitFixture, peer: SwiftGitPeer, seed: Int) {
        val mode = GitLibraryMode.PLAIN_TEXT
        val random = Random(seed)
        val material = Bytes.random(64)
        fixture.transport("setup").initializeRepository(mode = mode)
        val devices = listOf(KotlinDevice(fixture, "$seed", material, mode), SwiftDevice(peer, fixture, "$seed", material, mode))
        val (kotlin, swift) = devices
        val edits = Edits(seed, "aaaaaaa1")
        kotlin.submit(List(12) { edits.value(UUID(random.nextLong(), random.nextLong())) })
        devices.forEach { it.fetch() }

        repeat(3) { round ->
            fixture.commitAsAnotherWriter { work ->
                val folder = File(work, "snippets").apply { mkdirs() }
                for (file in folder.listFiles().orEmpty().sortedBy { it.name }) handEdit(file, random)
                File(folder, "Added $round.md").writeText("Added by hand\n")
                File(folder, "front-$round.md").writeText("---\nname: 'It''s'\nkeyword: k$round\ntags: a, B, b\nenabled: no\n---\nBody\r\n")
            }
            val first = devices[(seed + round) % 2]
            val second = devices[(seed + round + 1) % 2]
            first.fetch()
            val commits = fixture.commitCount()
            second.fetch()
            assertEquals(commits, fixture.commitCount(), "${second.name} found nothing left to rewrite")
            assertAgree(fixture, first, second, "seed $seed, round $round")
        }
        // A device that starts now reads the same library from the files alone.
        val fresh = KotlinDevice(fixture, "fresh-$seed", material, mode)
        fresh.fetch()
        assertAgree(fixture, fresh, swift, "seed $seed, fresh device")
        // And the tidied files are ordinary ones that can be edited in the apps again.
        // Another seed than the first records had: the same one would make the same ids again.
        takeTurns(fixture, swift, kotlin, turns = 2, seed = 100 + seed)
        assertTrue(fixture.snippetFiles().isNotEmpty())
        assertNotEquals(JsonNull.toString(), kotlin.cursor)
    }

    private fun handEdit(file: File, random: Random) {
        // Bytes, not text: a body may hold anything.
        val text = file.readBytes().toString(Charsets.ISO_8859_1)
        val changed = when (random.nextInt(9)) {
            0 -> return check(file.delete())
            1 -> text + "one more line\n"
            2 -> text.replaceFirst(Regex("name: .*"), "name: Renamed by hand")
            3 -> text.replaceFirst(Regex("tags: .*"), "tags:\n  - one\n  - 'Two'\n  - TWO")
            4 -> text.replaceFirst(Regex("id: .*"), "id: ${UUID(random.nextLong(), random.nextLong())}")
            5 -> text.replaceFirst(Regex("sync: .*\n"), "")
            6 -> text.replaceFirst("\n", "\r\n")
            7 -> return File(file.parentFile, "copy-of-${file.name}").writeBytes(file.readBytes())
            else -> return
        }
        file.writeBytes(changed.toByteArray(Charsets.ISO_8859_1))
    }
}
