package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.git.testing.SwiftGitPeer
import com.khm.snippets.core.git.testing.SwiftGitPeer.Companion.textOrNull
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Damaged, hand-made and hostile files read by both implementations
 * (`tools/swift-interop/checks/git-transport/run.sh codec`). Every device derives a
 * snippet's identity and revision from the file alone, so two readers that disagree on one
 * would keep rewriting it.
 */
class GitCodecDifferentialTest {
    private val seed = System.getenv("GIT_CODEC_DIFFERENTIAL_SEED")?.toLong() ?: 20_260_101L
    private val count = System.getenv("GIT_CODEC_DIFFERENTIAL_COUNT")?.toInt() ?: 6_000

    private val dataset = UUID.fromString("617a0001-0000-4000-8000-0000000000aa")
    private val snippet = UUID.fromString("617a0002-0000-4000-8000-000000000002")

    /**
     * Numbers `JSONSerialization` reads as decimals and Kotlin as doubles. They only decide
     * between two refusals that both stop sync, so they are not reproduced.
     */
    private val unrepresentableNumber = Regex("-[0-9.]*1e400|\\.9{17,}")

    /** Runs `count` generated files through both readers and fails with the first few that differ. */
    private fun compare(count: Int, generate: (Random) -> Pair<ByteArray, Array<Pair<String, Any?>>>, read: (ByteArray, Map<String, Any?>) -> String) {
        SwiftGitPeer("codec").use { peer ->
            val problems = ArrayList<String>()
            var accepted = 0
            for (index in 0 until count) {
                val (file, command) = generate(Random(seed + index))
                val answer = peer.askOrError(SwiftGitPeer.json(*command, "file" to Base64Std.encode(file)))
                val swift = listOf("error", "ok", "edited", "declared", "rendered").joinToString("|") { answer.textOrNull(it).orEmpty() }
                val kotlin = read(file, command.toMap())
                if (answer.textOrNull("error") == null) accepted += 1
                if (swift != kotlin && !file.decodeToString().contains(unrepresentableNumber)) problems.add("seed ${seed + index}: ${printable(file)}\n  Swift  $swift\n  Kotlin $kotlin")
            }
            assertTrue(problems.isEmpty(), "${problems.size} of $count differ:\n" + problems.take(8).joinToString("\n"))
            // Neither all noise nor all untouched files.
            assertTrue(accepted in count / 20..count * 19 / 20, "$accepted of $count were readable")
        }
    }

    private fun answer(error: String = "", ok: String = "", edited: String = "", declared: String = "", rendered: String = ""): String =
        listOf(error, ok, edited, declared, rendered).joinToString("|")

    private fun printable(file: ByteArray): String = buildString {
        for (byte in file.take(1_200)) {
            val value = byte.toInt() and 0xff
            if (value in 0x20..0x7e) append(value.toChar()) else append("\\x%02x".format(value))
        }
    }

    // MARK: Markdown

    private val oddities = listOf(
        "\u0301", "\u200d", "\uFEFF", "\u00a0", "\u200b", "\u2028", "\u0085", "\u3000", "\r", "\t", "\u0000", "\u000b", "\u001c",
        "\"", "'", "''", "[", "]", ",", "-", "#", ":", "---", "\\", "\\n", "\\u0041", "{", "=", "_", "/", " ", "\u212a", "\u0600", "🙂",
        "\ud83c\udde9", "\u1112\u1161\u11ab", "é", "e\u0301", "\u0130", "\u0344", "ß", "1", "true", "\u0b95\u0bbf",
    )

    private fun <T> List<T>.pick(random: Random): T = this[random.nextInt(size)]

    private fun rendered(random: Random): String {
        val envelope = SyncEnvelope(
            snippet, Hlc.of(1_786_579_200_000, if (random.nextInt(4) == 0) 65_535 else 3, "a1b2c3d4"), "a1b2c3d4", secure = false, deleted = false,
            fields = SyncEnvelope.Fields(
                listOf("Greeting", "Café \"x\"", "", "a: b # c").pick(random), "hi", listOf("Hello", "", "a\r\n", "x\n\n", "---\n").pick(random).toByteArray(),
                listOf(emptyList(), listOf("work"), listOf("a", "É, x", "[b]")).pick(random), random.nextBoolean(), random.nextBoolean(),
                800_000_000.125, 810_000_000.5,
            ),
        )
        return GitPlainSnippetFile.render(envelope).decodeToString()
    }

    private fun handMadeLine(random: Random): String {
        val key = listOf(
            "name", "Name", "keyword", "\u212aeyword", "tags", "TAGS", "enabled", "pinned", "id", "ID", "sync", "SYNC", "other", "na\u0301me", " name", "", "#", "-", "id\u0301",
        ).pick(random)
        val value = listOf(
            "plain", "'it''s'", "'''", "''", "'", "\"json\\u0301\"", "\"bad", "\"a\" b", "[a, b]", "[\"a\",\"b\"]", "[\"a\", 1]", "[", "]", "[]", "a,,b, ,'c,d'",
            "yes", "No", "ON", "off", "1", "0", "TRUE", "maybe", "$snippet", "${snippet.toString().uppercase()}", "'$snippet'", "$snippet\u0000", "\"$snippet\"",
            "\"\\ufeffx\"", "",
        ).pick(random)
        val separator = listOf(": ", ":", " : ", ":\t", ":\u00a0", " ").pick(random)
        return key + separator + value + if (random.nextInt(4) == 0) oddities.pick(random) else ""
    }

    /** The `sync` line with one member changed, or its base64 text damaged. */
    private fun damagedSync(line: String, random: Random): String {
        val text = line.removePrefix("sync: ")
        if (random.nextInt(3) == 0) {
            val position = random.nextInt(text.length + 1)
            val piece = listOf("=", "==", "===", "+", "/", "-", "_", " ", "A", "\u0301").pick(random)
            return "sync: " + when (random.nextInt(4)) {
                0 -> text + piece
                1 -> text.dropLast(random.nextInt(1, 4)) + piece
                2 -> text.dropLast(2) + "=" + text.last()
                else -> text.substring(0, position) + piece + text.substring(position)
            }
        }
        // A line already damaged beyond reading stays as it is.
        val present = runCatching { CanonicalJson.parse(Base64Url.decode(text)!!).objectOrNull }.getOrNull() ?: return line
        val members = LinkedHashMap(present)
        val values = listOf(
            JsonValue.Null, JsonValue.of(1), JsonValue.of(0), JsonValue.of(2), JsonValue.of(-1), JsonValue.of(1.0), JsonValue.of(1.5), JsonValue.of(-0.0),
            JsonValue.of(true), JsonValue.of("x"), JsonValue.of(""), JsonValue.of("$snippet"), JsonValue.of("$dataset"), JsonValue.of("00000000"),
            JsonValue.of("ffffffffffff-ffff-ffffffff"), JsonValue.of("019ff86b2800-0003-A1b2c3d4"), JsonValue.obj(), JsonValue.obj("k" to JsonValue.of("v")), JsonValue.array(),
        )
        val key = (members.keys + "future").toList().pick(random)
        if (random.nextInt(5) == 0) members.remove(key) else members[key] = values.pick(random)
        if (random.nextInt(8) == 0) members["later"] = JsonValue.of(1)
        val json = CanonicalJson.encode(JsonValue.Object(members)).decodeToString()
        // Spellings the canonical writer never makes, which the parser still reads or refuses.
        val spelled = when (random.nextInt(6)) {
            0 -> json.replace(":", ": ")
            1 -> json.replaceFirst("{", "{\"hash\":\"x\",")
            2 -> "$json "
            else -> json
        }
        return "sync: " + Base64Url.encode(spelled.toByteArray())
    }

    private fun markdown(random: Random): ByteArray {
        val lines = rendered(random).split("\n").toMutableList()
        repeat(random.nextInt(0, 4)) {
            val position = random.nextInt(minOf(lines.size, 10))
            when (random.nextInt(9)) {
                0 -> lines.removeAt(position)
                1 -> lines.add(position, lines[position])
                2, 3 -> lines.add(position, handMadeLine(random))
                4 -> lines[position] = handMadeLine(random)
                5 -> lines[position] = lines[position].let { line ->
                    val at = random.nextInt(line.length + 1)
                    line.substring(0, at) + oddities.pick(random) + line.substring(at)
                }
                6, 7 -> lines.indexOfFirst { it.startsWith("sync: ") }.let { if (it >= 0) lines[it] = damagedSync(lines[it], random) }
                else -> lines.addAll(position, listOf("tags:", "- one", "-two", "  - 'three'", "-\u0301 four"))
            }
            if (lines.isEmpty()) lines.add("")
        }
        var file = lines.joinToString(if (random.nextInt(5) == 0) "\r\n" else "\n").toByteArray()
        if (random.nextInt(12) == 0) file = "\uFEFF".toByteArray() + file
        if (random.nextInt(10) == 0) {
            // Ill-formed UTF-8 anywhere, the `id` line and the body included.
            val piece = listOf("ff", "c3", "eda080", "f09f98", "f0808041", "e28241", "f4908080", "c080").pick(random)
            val at = random.nextInt(file.size + 1)
            file = file.copyOf(at) + com.khm.snippets.core.crypto.Bytes.fromHex(piece)!! + file.copyOfRange(at, file.size)
        }
        if (random.nextInt(15) == 0) file = file.copyOf(random.nextInt(file.size + 1))
        return file
    }

    @Test fun markdownFilesAreReadAlike() = compare(count, { random ->
        val path = "snippets/" + listOf("greeting-617a0002.md", "Meeting notes.md", "x.MD", "é.md", "e\u0301.md", ".md", "a.md.md", "\uFEFFb.md").pick(random)
        val assigned = if (random.nextInt(6) == 0) listOf(snippet, dataset).pick(random) else null
        markdown(random) to arrayOf("do" to "markdown", "path" to path, "assigned" to assigned)
    }) { file, command ->
        val path = command.getValue("path") as String
        val declared = GitPlainSnippetFile.declaredId(file, path).toString()
        try {
            val (envelope, edited) = GitPlainSnippetFile.read(file, path, command["assigned"] as UUID?)
            val rendered = GitPlainSnippetFile.renderOrNull(envelope)?.let(Base64Std::encode).orEmpty()
            answer(ok = envelope.canonicalBytes().decodeToString(), edited = "$edited", declared = declared, rendered = rendered)
        } catch (failure: GitPlainSnippetFile.Failure) {
            answer(error = if (failure is GitPlainSnippetFile.Failure.TooNew) "tooNew" else "unreadable", declared = declared)
        }
    }

    // MARK: JSON files

    /** One change to the text of a small JSON object: a value, a key, or the framing. */
    private fun damagedJson(text: String, random: Random): ByteArray {
        var json = text
        repeat(random.nextInt(0, 3)) {
            json = when (random.nextInt(10)) {
                0 -> json.replaceFirst(Regex("\\d+(?=\\s*})"), listOf("1", "2", "3", "0", "-1", "1.0", "2.0", "1e0", "10e-1", "01", "1.", "true", "null", "\"1\"", "1e400", "99999999999999999999", "9223372036854775807").pick(random))
                1 -> json.replaceFirst("{", "{\"format\":${listOf("\"other\"", "\"snippets-git-sync\"", "1").pick(random)},")
                2 -> json.replaceFirst("}", listOf(",}", ",\"z\":[1,]}", ",\"z\":\"\\ud800\"}", ",\"z\":{\"a\":nul}}", "}x", "} \n", "}\u000b", "").pick(random))
                3 -> json.replaceFirst("\"schemaVersion\"", listOf("\"\\u0073chemaVersion\"", "\"\uFEFFschemaVersion\"", "\"SchemaVersion\"").pick(random))
                4 -> json.replaceFirst("\"id\"", listOf("\"\\u0069d\"", "\"\uFEFFid\"").pick(random))
                5 -> json.replaceFirst("snippets-git-sync", listOf("\uFEFFsnippets-git-sync", "snippets\\u002dgit-sync", "snippets-git-sync\\u0000").pick(random))
                6 -> json.replaceFirst(Regex("\"(rev|ciphertext|recordProfile)\" ?: ?\"[^\"]*\""), "\"$1\":${listOf("null", "\"\"", "\"a\\/b\"", "\"\\ud83d\\ude42\"", "\"\\ude42\"", "\"\uFEFFr\"", "\"a\tb\"", "[]").pick(random)}")
                7 -> json.replace(dataset.toString(), dataset.toString().uppercase())
                8 -> random.nextInt(json.length + 1).let { json.substring(0, it) + oddities.pick(random) + json.substring(it) }
                else -> json.replace(",", " ,\r\n\t")
            }
            if (json.isEmpty()) json = " "
        }
        return when (random.nextInt(20)) {
            0 -> "\uFEFF".toByteArray() + json.toByteArray()
            1 -> json.toByteArray(Charsets.UTF_16)
            2 -> json.toByteArray(Charsets.UTF_16LE)
            3 -> json.toByteArray().let { it.copyOf(random.nextInt(it.size + 1)) }
            else -> json.toByteArray()
        }
    }

    private fun layoutError(failure: GitSyncLayoutException): String = when (failure.kind) {
        GitSyncLayoutException.Kind.NOT_A_LIBRARY -> "notALibrary"
        GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA -> "incompatibleSchema"
        GitSyncLayoutException.Kind.MALFORMED_RECORD -> "malformedRecord"
        GitSyncLayoutException.Kind.MISSING_OBJECT -> "missingObject"
    }

    @Test fun manifestsAreReadAlike() = compare(count / 2, { random ->
        val manifest = GitSyncManifest(dataset, GitLibraryMode.entries.pick(random), random.nextInt(1, 3))
        damagedJson(manifest.encoded().decodeToString(), random) to arrayOf("do" to "manifest")
    }) { file, _ ->
        try {
            GitSyncManifest.decode(file).let { answer(ok = "${it.datasetId} ${it.mode.recordProfile} ${it.schemaVersion}") }
        } catch (failure: GitSyncLayoutException) {
            answer(error = layoutError(failure))
        }
    }

    @Test fun recordFilesAreReadAlike() = compare(count / 2, { random ->
        val blob = List(random.nextInt(0, 6)) { random.nextInt(256).toByte() }.toByteArray()
        val record = com.khm.snippets.core.wire.WireRecord(dataset, listOf("r1", "a/b\"c\\d", "é🔑", "\u0001").pick(random), random.nextBoolean(), blob)
        damagedJson(GitRecordFile.encode(record).decodeToString(), random) to arrayOf("do" to "record", "id" to dataset)
    }) { file, _ ->
        try {
            val record = GitRecordFile.decode(file, dataset, SyncRecordVersion(ByteArray(0)))
            answer(ok = "${record.deleted} ${Base64Std.encode(record.blob)} ${Base64Std.encode(record.rev.toByteArray())}")
        } catch (failure: GitSyncLayoutException) {
            answer(error = layoutError(failure))
        }
    }

    @Test fun keyFilesAreReadAlike() {
        val material = ByteArray(64) { it.toByte() }
        val kit = GitSyncRecovery.Kit(dataset, ByteArray(16) { (0xa0 + it).toByte() })
        val recovery = GitSyncRecovery.seal(material, kit).decodeToString()
        compare(count / 4, { random -> damagedJson(recovery, random) to arrayOf("do" to "recovery", "dataset" to dataset, "code" to kit.code) }) { file, _ ->
            try {
                answer(ok = Base64Std.encode(GitSyncRecovery.open(file, kit)))
            } catch (failure: GitSyncRecovery.Failure) {
                answer(error = failure.javaClass.simpleName.replaceFirstChar { it.lowercaseChar() })
            }
        }
        val identity = com.khm.snippets.core.vault.LibraryVaultIdentity(
            "k-fixture", Base64Url.encode(ByteArray(32)), com.khm.snippets.core.vault.VaultKdfParameters("pbkdf2", 1, "AAAA"), "v1.x.y",
        )
        val vault = GitSyncVault.seal(identity, material, dataset).decodeToString()
        compare(count / 4, { random -> damagedJson(vault, random) to arrayOf("do" to "vault", "dataset" to dataset, "material" to Base64Std.encode(material)) }) { file, _ ->
            try {
                answer(ok = GitSyncVault.open(file, material, dataset).kid)
            } catch (failure: GitSyncVault.Failure) {
                answer(error = failure.javaClass.simpleName.replaceFirstChar { it.lowercaseChar() })
            }
        }
    }
}
