package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The Swift vectors G01, G02, G03, G05, G06, V16 and V17: every file and identity but the Markdown ones. */
class GitLayoutSwiftVectorsTest {
    private fun uuid(text: String): UUID = Uuids.parseLowercase(text) ?: error("not a lowercase UUID")
    private fun blobId(content: ByteArray): String = GitObjectId.hash(GitObjectType.BLOB, content).hex

    private fun mode(profile: String): GitLibraryMode = assertNotNull(GitLibraryMode.fromRecordProfile(profile))

    /** The name the vectors use for a layout failure. */
    private fun name(failure: GitSyncLayoutException): String = "GitSyncLayoutError." + when (failure.kind) {
        GitSyncLayoutException.Kind.NOT_A_LIBRARY -> "notALibrary"
        GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA -> "incompatibleSchema"
        GitSyncLayoutException.Kind.MALFORMED_RECORD -> "malformedRecord"
        GitSyncLayoutException.Kind.MISSING_OBJECT -> "missingObject"
    }

    @Test fun manifestsAreWrittenAndReadAsSwiftDoes() {
        val cases = SwiftVectors.cases("G01-git-manifest")
        assertEquals(31, cases.size)
        for (case in cases) {
            if (case.kind == "encode") {
                val manifest = GitSyncManifest(uuid(case.string("datasetID")), mode(case.string("recordProfile")), case.int("schemaVersion"))
                assertContentEquals(case.bytes("fileHex"), manifest.encoded(), case.label)
                assertEquals(case.string("blobID"), blobId(manifest.encoded()), case.label)
                assertEquals(manifest, GitSyncManifest.decode(manifest.encoded()), case.label)
                continue
            }
            assertEquals("decode", case.kind)
            val file = if (case.isNull("fileHex")) oversized(case) else case.bytes("fileHex")
            assertEquals(case.int("fileByteCount"), file.size, case.label)
            val outcome = try {
                val manifest = GitSyncManifest.decode(file)
                assertEquals(uuid(case.obj("ok").string("datasetID")), manifest.datasetId, case.label)
                assertEquals(case.obj("ok").string("recordProfile"), manifest.mode.recordProfile, case.label)
                assertEquals(case.obj("ok").int("schemaVersion"), manifest.schemaVersion, case.label)
                null
            } catch (failure: GitSyncLayoutException) {
                name(failure)
            }
            assertEquals(if (case.has("error")) case.string("error") else null, outcome, case.label)
        }
    }

    /** The two size-limit cases are described, not stored: a manifest padded with spaces. */
    private fun oversized(case: SwiftVectors.Case): ByteArray {
        val manifest = GitSyncManifest(UUID.fromString("617a0001-0000-4000-8000-0000000000aa")).encoded()
        return manifest + ByteArray(case.int("fileByteCount") - manifest.size) { ' '.code.toByte() }
    }

    @Test fun theReadmesAreTheSameBlobsOnEveryPlatform() {
        val cases = SwiftVectors.cases("G02-git-readme")
        assertEquals(2, cases.size)
        for (case in cases) {
            val readme = GitSyncLayout.readme(mode(case.string("recordProfile"))).toByteArray()
            assertContentEquals(case.bytes("hex"), readme, case.label)
            assertEquals(case.string("blobID"), blobId(readme), case.label)
        }
    }

    @Test fun recordFilesAreWrittenAndReadAsSwiftDoes() {
        val cases = SwiftVectors.cases("G03-git-record-file")
        assertEquals(89, cases.size)
        for (case in cases) when (case.kind) {
            "encode" -> {
                val wire = case.obj("wire")
                val rev = if (case.has("decodedRev")) wire.text("rev") else wire.string("rev")
                val blob = assertNotNull(Base64Std.decodeCanonical(wire.string("blobBase64")))
                val record = WireRecord(uuid(wire.string("id")), rev, wire.boolean("deleted"), blob)
                val file = GitRecordFile.encode(record)
                assertContentEquals(case.bytes("fileHex"), file, case.label)
                assertEquals(case.string("gitBlobID"), blobId(file), case.label)
                val id = GitObjectId.hash(GitObjectType.BLOB, file)
                if (case.has("path")) {
                    assertEquals(case.string("path"), GitSyncLayout.recordPath(record.id).components.joinToString("/"), case.label)
                    assertEquals(case.string("recordVersionText"), GitRecordFile.version(id).data.decodeToString(), case.label)
                    assertEquals(case.string("markdownVersionText"), GitRecordFile.markdownVersion(id).data.decodeToString(), case.label)
                }
                val version = GitRecordFile.version(id)
                assertEquals(record.copy(recordVersion = version), GitRecordFile.decode(file, record.id, version), case.label)
            }
            "decode" -> {
                val file = case.bytes("fileHex")
                val version = GitRecordFile.version(GitObjectId.hash(GitObjectType.BLOB, file))
                val outcome = try {
                    val record = GitRecordFile.decode(file, uuid(case.string("expectedID")), version)
                    val ok = case.obj("ok")
                    assertEquals(ok.string("rev"), record.rev, case.label)
                    assertEquals(ok.boolean("deleted"), record.deleted, case.label)
                    assertContentEquals(ok.bytes("blobHex"), record.blob, case.label)
                    assertEquals(ok.string("recordVersionText"), record.recordVersion!!.data.decodeToString(), case.label)
                    null
                } catch (failure: GitSyncLayoutException) {
                    name(failure)
                }
                assertEquals(if (case.has("error")) case.string("error") else null, outcome, case.label)
            }
            "path" -> {
                val path = GitSyncLayout.recordPath(uuid(case.string("id")))
                assertEquals(case.string("fanout"), path.prefix, case.label)
                assertEquals(case.string("fileName"), path.name, case.label)
                assertEquals(case.string("path"), path.components.joinToString("/"), case.label)
            }
            "isFanoutName" ->
                assertEquals(case.boolean("isFanoutName"), GitSyncLayout.isFanoutName(case.text("input")), case.label)
            "recordID" ->
                assertEquals(
                    case.stringOrNull("recordID")?.let(::uuid),
                    GitSyncLayout.recordId(case.string("fileName"), case.string("fanout")), case.label,
                )
            // What Foundation's lenient reader accepts beside the canonical spelling is refused.
            "foundation-base64" -> {
                val decoded = Base64Std.decodeCanonical(case.text("input"))
                if (case.boolean("canonical")) assertContentEquals(case.bytes("decodedHex"), decoded, case.label)
                else assertNull(decoded, case.label)
            }
            else -> error("unknown kind in ${case.label}")
        }
    }

    /** The wire layer's own tests list the addresses Android refuses on purpose; none is among these. */
    @Test fun locationsBranchesAndCredentialsAreReadAsSwiftReadsThem() {
        fun parse(text: String, loopback: Boolean): GitRepositoryLocation? = try {
            GitRepositoryLocation.parse(text, loopback)
        } catch (_: GitRemoteConfigurationException) {
            null
        }
        val cases = SwiftVectors.cases("G05-git-location")
        assertEquals(161, cases.size)
        for (case in cases) when (case.kind) {
            "parse" -> {
                val input = if (case.has("inputUtf8Hex")) case.bytes("inputUtf8Hex").decodeToString() else case.text("input")
                for ((outcome, loopback) in listOf(case to false, case.obj("withInsecureLoopbackAllowed") to true)) {
                    val location = parse(input, loopback)
                    if (outcome.has("error")) {
                        // Swift compares the loopback host with its brackets and so never admits
                        // `[::1]` on the test seam; Kotlin does. No release build has the seam.
                        if (input != "http://[::1]/repo.git" || !loopback) assertNull(location, case.label)
                        continue
                    }
                    assertNotNull(location, case.label)
                    val expected = outcome.obj("ok")
                    assertEquals(expected.string("spec"), location.spec, case.label)
                    assertEquals(expected.string("canonicalIdentity"), location.canonicalIdentity, case.label)
                    assertEquals(expected.boolean("isSSH"), location is GitRepositoryLocation.Ssh, case.label)
                }
            }
            "isValidBranch" -> {
                val branch = spelledOut(case.text("branch"))
                assertEquals(case.int("branchByteCount"), branch.toByteArray().size, case.label)
                assertEquals(case.boolean("isValid"), GitRemote.isValidBranch(branch), case.label)
            }
            "credential" -> {
                assertEquals(case.boolean("isValidUsername"), GitRemote.isValidUsername(spelledOut(case.text("username"))), case.label)
                assertEquals(case.boolean("isValidToken"), GitRemote.isValidToken(spelledOut(case.text("token"))), case.label)
            }
            else -> error("unknown kind in ${case.label}")
        }
    }

    /** The vectors shorten a repeated character to `b×200`. */
    private fun spelledOut(text: String): String =
        Regex("(.)×(\\d+)").matchEntire(text)?.let { it.groupValues[1].repeat(it.groupValues[2].toInt()) } ?: text

    @Test fun identitiesAndCursorsAreTheSameOnEveryPlatform() {
        val cases = SwiftVectors.cases("G06-git-identities")
        assertEquals(18, cases.size)
        for (case in cases) when (case.kind) {
            "identities" -> {
                val identity = case.string("canonicalIdentity")
                val ref = case.string("refName")
                val dataset = uuid(case.string("datasetID"))
                assertContentEquals(case.bytes("accountIdentityHex"), GitSyncIdentities.account(identity, ref).data, case.label)
                assertContentEquals(case.bytes("datasetIdentityHex"), GitSyncIdentities.dataset(identity, ref, dataset).data, case.label)
                assertEquals(case.string("cacheScope"), GitSyncIdentities.cacheScope(identity, ref), case.label)
                assertEquals(case.string("keyStoreAccount"), GitSyncIdentities.keyStoreAccount(identity, ref, dataset), case.label)
                assertEquals(case.string("syncStateFolderKey"), GitSyncIdentities.syncStateFolderKey(identity, ref, dataset), case.label)
            }
            "cursor" -> {
                val commit = assertNotNull(GitObjectId.fromHex(case.string("commit")))
                assertEquals(case.string("cursor"), GitSyncCursor(uuid(case.string("datasetID")), commit).cursor.rawValue)
                assertEquals(case.string("recordVersionText"), GitRecordFile.version(commit).data.decodeToString())
                assertEquals(case.string("markdownVersionText"), GitRecordFile.markdownVersion(commit).data.decodeToString())
                assertEquals(commit, GitRecordFile.markdownBlob(GitRecordFile.markdownVersion(commit)))
                assertNull(GitRecordFile.markdownBlob(GitRecordFile.version(commit)))
            }
            "cursor-parse" -> {
                val cursor = SyncCursor(case.text("input"))
                val parsed = GitSyncCursor.parse(cursor)
                assertEquals(case.stringOrNull("datasetID"), parsed?.datasetId?.toString(), case.label)
                assertEquals(case.stringOrNull("commit"), parsed?.commit?.hex, case.label)
                val dataset = uuid("617a0001-0000-4000-8000-0000000000aa")
                assertEquals(case.stringOrNull("commitForExpectedDataset"), GitSyncTransport.commitOf(cursor, dataset)?.hex, case.label)
                assertNull(GitSyncTransport.commitOf(cursor, UUID(1, 2)), case.label)
            }
            else -> error("unknown kind in ${case.label}")
        }
        for (case in SwiftVectors.cases("V17-git-key-account")) {
            assertEquals(
                case.string("account"),
                GitSyncIdentities.keyStoreAccount(case.string("location"), case.string("refName"), uuid(case.string("datasetID"))),
                case.label,
            )
        }
    }

    @Test fun recoveryEnvelopesAreWrittenAndOpenedAsSwiftDoes() {
        fun outcome(block: () -> String): String = try {
            block()
        } catch (failure: GitSyncRecovery.Failure) {
            "GitSyncRecovery.Failure." + failure.javaClass.simpleName.replaceFirstChar { it.lowercaseChar() }
        }
        val cases = SwiftVectors.cases("V16-git-recovery")
        assertEquals(30, cases.size)
        for (case in cases) when (case.kind) {
            "seal" -> {
                val kit = GitSyncRecovery.Kit(uuid(case.string("datasetID")), case.bytes("recoverySecretHex"))
                assertEquals(case.string("recoveryCode"), kit.code, case.label)
                val file = case.string("fileText")
                val material = case.bytes("materialHex")
                assertEquals(file, GitSyncRecovery.seal(material, kit, WireFixtures.fixedNonce(case.bytes("nonceHex"))).decodeToString(), case.label)
                assertContentEquals(material, GitSyncRecovery.open(file.toByteArray(), kit), case.label)
            }
            "open" -> {
                val kit = GitSyncRecovery.Kit(uuid(case.string("datasetID")), case.bytes("recoverySecretHex"))
                val file = case.string("fileText").toByteArray()
                assertEquals(case.int("fileByteCount"), file.size, case.label)
                val expected = case.string(if (case.has("error")) "error" else "ok")
                assertEquals(expected, outcome { Bytes.toHex(GitSyncRecovery.open(file, kit)) }, case.label)
            }
            "kit" -> {
                val expected = case.string(if (case.has("error")) "error" else "ok")
                val dataset = UUID(1, 2)
                assertEquals(expected, outcome { Bytes.toHex(GitSyncRecovery.Kit.fromCode(case.string("code"), dataset).secret()) }, case.label)
            }
            else -> error("unknown kind in ${case.label}")
        }
    }
}
