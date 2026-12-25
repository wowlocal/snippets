package com.khm.snippets.core.git

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.SetupDevice
import com.khm.snippets.core.git.testing.SwiftGitPeer
import com.khm.snippets.core.git.testing.SwiftGitPeer.Companion.text
import com.khm.snippets.core.git.testing.SwiftGitPeer.Companion.textOrNull
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.snippet
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Libraries that `GitSyncSetup` makes and joins, with the shipping Swift code on the other
 * side: `tools/swift-interop/checks/git-transport/run.sh setup`.
 */
class GitSyncSetupInteropTest {
    /** A Swift device that is given nothing but the repository and a recovery code. */
    private class SwiftJoiner(private val peer: SwiftGitPeer, private val fixture: GitFixture, private val mode: GitLibraryMode) {
        private var opened = 0

        private fun open(material: ByteArray, dataset: String? = null): String {
            val name = "swift-${UUID.randomUUID()}-${opened++}"
            peer.ask(
                "do" to "open", "device" to name, "url" to fixture.url, "username" to fixture.username, "password" to fixture.password,
                "cache" to fixture.cacheDirectory(name).path, "material" to Base64Std.encode(material), "mode" to mode.recordProfile,
                "expectedDataset" to dataset,
            )
            return name
        }

        /** Null when Swift says that the code does not open the library. */
        fun join(code: String): Joined? {
            val visitor = open(Bytes.random(64))
            val library = peer.ask("do" to "inspect", "device" to visitor)
            assertEquals(listOf("library", mode.recordProfile), listOf(library.text("state"), library.text("mode")))
            val dataset = library.text("dataset")
            fun file(path: String) = peer.ask("do" to "readFile", "device" to visitor, "path" to path).text("content")
            val recovery = arrayOf("do" to "openRecovery", "dataset" to dataset, "code" to code, "file" to file("keys/recovery.json"))
            if (peer.errorOf(*recovery) != null) return null
            val material = peer.ask(*recovery).text("material")
            val vault = peer.ask(
                "do" to "openVault", "dataset" to dataset, "code" to code, "file" to file("keys/vault.json"), "material" to material,
            )
            return Joined(peer, open(Base64Std.decodeCanonical(material)!!, dataset), vault)
        }
    }

    private class Joined(private val peer: SwiftGitPeer, private val device: String, private val vault: JsonObject) {
        fun envelopes(): List<SyncEnvelope> {
            peer.ask("do" to "preflight", "device" to device)
            return peer.ask("do" to "fetch", "device" to device).getValue("records").jsonArray.map {
                SyncEnvelope.parse(assertNotNull(it.jsonObject.textOrNull("envelope"), "Swift could not open a record").toByteArray())
            }
        }

        /** The secure snippet's body, opened by Swift with the key it got out of `keys/vault.json`. */
        fun secureBody(id: UUID): String {
            val sealed = envelopes().single { it.id == id }.fields!!.content.decodeToString()
            return peer.ask(
                "do" to "secureBody", "vaultKey" to vault.text("vaultKey"), "vaultSalt" to vault.text("vaultSalt"),
                "kid" to vault.text("kid"), "id" to id, "sealed" to sealed,
            ).text("body")
        }

        val isStopped: Boolean get() = peer.errorOf("do" to "preflight", "device" to device)?.contains("git_library_replaced") == true
    }

    private fun forEachMode(body: suspend (GitFixture, SwiftGitPeer, GitLibraryMode) -> Unit) {
        SwiftGitPeer().use { peer ->
            for (mode in GitLibraryMode.entries) withGitFixture { fixture -> body(fixture, peer, mode) }
        }
    }

    @Test fun swiftJoinsWhatTheKotlinSetupMade() = forEachMode { fixture, peer, mode ->
        SetupDevice(fixture, "kotlin").use { kotlin ->
            kotlin.snippets = listOf(snippet())
            val firstCode = kotlin.create(mode)
            kotlin.switchToGit()
            val secret = kotlin.addSecure("Server Password", SECRET)
            kotlin.syncFully()
            val swift = SwiftJoiner(peer, fixture, mode)
            fun assertReads(joined: Joined?) {
                assertEquals(SECRET, assertNotNull(joined).secureBody(secret))
                assertEquals(snippet().content, joined.envelopes().single { !it.secure }.fields!!.content.decodeToString())
            }
            val first = swift.join(firstCode)
            assertReads(first)
            assertNull(swift.join(GitSyncRecovery.Kit.generate(UUID.randomUUID()).code))

            // New Recovery Code: the old one is dead, the new one opens everything, and a device
            // that had joined goes on.
            val secondCode = kotlin.setup.replaceRecoveryCode().text
            assertNull(swift.join(firstCode))
            assertReads(swift.join(secondCode))
            assertReads(first)

            // Replace Keys: the joined device stops as Swift devices do, and the new code opens the new library.
            val thirdCode = kotlin.setup.rotateKeys().text
            kotlin.syncFully()
            assertTrue(first!!.isStopped)
            assertNull(swift.join(secondCode))
            assertReads(swift.join(thirdCode))
            fixture.assertStrictlyValid()
        }
    }

    @Test fun theKotlinSetupJoinsWhatSwiftMade() = forEachMode { fixture, peer, mode ->
        val dataset = UUID.randomUUID()
        val material = Bytes.random(64)
        val recovery = peer.ask("do" to "sealRecovery", "dataset" to dataset, "material" to Base64Std.encode(material))
        val code = recovery.text("code")
        val vault = peer.ask("do" to "sealVault", "dataset" to dataset, "material" to Base64Std.encode(material), "code" to code)
        val files = mapOf(GitSyncRecovery.PATH to recovery.text("file"), GitSyncVault.PATH to vault.text("file"))
        peer.ask(
            "do" to "open", "device" to "creator", "url" to fixture.url, "username" to fixture.username, "password" to fixture.password,
            "cache" to fixture.cacheDirectory("swift-creator").path, "material" to Base64Std.encode(material), "mode" to mode.recordProfile,
        )
        peer.ask("do" to "initialize", "device" to "creator", "dataset" to dataset, "mode" to mode.recordProfile, "files" to files)
        val identity = GitSyncVault.open(Base64Std.decodeCanonical(vault.text("file"))!!, material, dataset)
        val id = UUID.randomUUID()
        val sealed = peer.ask(
            "do" to "secureBody", "vaultKey" to vault.text("vaultKey"), "vaultSalt" to identity.vaultSalt, "kid" to identity.kid, "id" to id,
            "body" to SECRET,
        )
        val envelope = SyncEnvelope(
            id = id, hlc = Hlc.of(1_786_579_200_000, 0, "a1b2c3d4"), origin = "a1b2c3d4", secure = true, deleted = false,
            fields = SyncEnvelope.Fields(
                "Server Password", "srvpw", sealed.text("sealed").toByteArray(), emptyList(), isEnabled = true, isPinned = false,
                createdAt = 800_000_000.0, updatedAt = 800_000_000.0,
            ),
            x = mapOf(
                SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY to JsonValue.Text(sealed.text("hash")),
                SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY to JsonValue.Text(identity.kid),
            ),
        )
        peer.ask(
            "do" to "submit", "device" to "creator",
            "records" to listOf(mapOf("envelope" to envelope.canonicalBytes().decodeToString(), "version" to null)),
        )

        SetupDevice(fixture, "kotlin").use { kotlin ->
            kotlin.snippets = listOf(snippet())
            assertEquals(mode, kotlin.join(code.lowercase()).mode)
            assertEquals(identity.kid, kotlin.vault.store.document?.kid)
            kotlin.switchToGit()
            assertEquals(SECRET, kotlin.secureContent(id))
            // And its keys can be replaced from here: Swift then opens the re-sealed snippet.
            val newCode = kotlin.setup.rotateKeys().text
            kotlin.syncFully()
            val joined = assertNotNull(SwiftJoiner(peer, fixture, mode).join(newCode))
            assertEquals(SECRET, joined.secureBody(id))
            fixture.assertStrictlyValid()
        }
    }

    private companion object {
        const val SECRET = "correct horse battery staple"
    }
}
