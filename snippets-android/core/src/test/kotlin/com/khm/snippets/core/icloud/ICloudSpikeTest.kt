package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.icloud.CloudKitWebSpike.Failure
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.wire.SnippetCryptoSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireFixtures
import com.khm.snippets.core.wire.WireRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The format questions of `docs/spec/05-icloud.md` that need no Apple account. */
class ICloudSpikeTest {

    private val vectors = SwiftVectors.cases("I01-icloud-link")
    private val sealer = SnippetCryptoSealer(
        SnippetCrypto.Keyring(WireFixtures.filled(0x51, 32), WireFixtures.filled(0x52, 32)), SyncKeyMaterial.SCOPE_ID,
    )

    private fun sealed(index: Int, deleted: Boolean = false): WireRecord {
        val live = SyncEnvelope.plain(
            WireFixtures.snippet(index, content = "record $index"),
            hlc = WireFixtures.clock(1_000L, counter = index), origin = WireFixtures.THIS_DEVICE,
        )
        val envelope = if (deleted) live.tombstoned(WireFixtures.clock(2_000L, counter = index), WireFixtures.THIS_DEVICE) else live
        return WireCodec.seal(envelope, sealer)
    }

    // The scope

    @Test fun theAccountIdentityIsTheOneAppleDevicesDerive() {
        val cases = vectors.filter { it.kind == "account-identity" }
        assertEquals(3, cases.size)
        for (case in cases) {
            assertEquals(CloudKitWebSpike.CONTAINER, case.string("container"))
            assertContentEquals(
                case.bytes("identityHex"),
                CloudKitWebSpike.accountIdentity(case.string("environment"), case.string("userRecordName")), case.label,
            )
        }
    }

    // The link file

    @Test fun aLinkFileWrittenBySwiftOpens() {
        val cases = vectors.filter { it.kind == "link-file" }
        assertEquals(3, cases.size)
        for (case in cases) {
            val contents = ICloudLinkSpike.open(
                Utf8.encode(case.string("file")), case.string("code").lowercase().replace('-', ' '), case.bytes("identityHex"),
            )
            assertContentEquals(case.bytes("materialHex"), contents.material, case.label)
            if (case.isNull("libraryKeyHex")) {
                assertNull(contents.vault, case.label)
                continue
            }
            val vault = assertNotNull(contents.vault, case.label)
            assertContentEquals(case.bytes("libraryKeyHex"), vault.libraryKey, case.label)
            // The wrap that stays in `vault.json` answers to the user's own recovery key,
            // never to the one-time code.
            val kept = vault.wrapRecovery
            if (case.isNull("userRecoveryKeyHex")) {
                assertNull(kept, case.label)
            } else {
                assertNotNull(kept)
                assertContentEquals(
                    vault.libraryKey,
                    KeyWrap.unwrap(kept, case.bytes("userRecoveryKeyHex"), KeyWrap.Purpose.RECOVERY, vault.kid, vault.vaultSalt),
                )
                assertFailsWith<KeyWrap.Failure.WrongKey> {
                    KeyWrap.unwrap(kept, case.bytes("secretHex"), KeyWrap.Purpose.RECOVERY, vault.kid, vault.vaultSalt)
                }
            }
        }
    }

    @Test fun aLinkFileRefusesTyposOtherCodesOtherAccountsAndChanges() {
        val case = vectors.first { it.name == "link-with-vault" }
        val file = case.string("file")
        val identity = case.bytes("identityHex")
        fun open(text: String = file, code: String = case.string("code"), account: ByteArray = identity) =
            ICloudLinkSpike.open(Utf8.encode(text), code, account)

        assertFailsWith<ICloudLinkSpike.Failure.InvalidCode> { open(code = "M2GT-58X4-MPKA-FA59-NANT-SBDE-NWK") }
        assertFailsWith<ICloudLinkSpike.Failure.IncorrectCode> {
            open(code = com.khm.snippets.core.crypto.RecoveryKey.formatted(ByteArray(16) { 7 }))
        }
        val other = vectors.first { it.name == "identity-other-user" }.bytes("identityHex")
        assertFailsWith<ICloudLinkSpike.Failure.OtherAccount> { open(account = other) }
        // The link id is authenticated, a newer version is named as such, and extra keys are refused.
        assertFailsWith<ICloudLinkSpike.Failure.IncorrectCode> { open(file.replace("11111111-2222", "11111111-2223")) }
        assertFailsWith<ICloudLinkSpike.Failure.UnsupportedVersion> { open(file.replace("\"schemaVersion\":1", "\"schemaVersion\":2")) }
        assertFailsWith<ICloudLinkSpike.Failure.InvalidFile> { open(file.replace("{\"algorithm\"", "{\"a\":1,\"algorithm\"")) }
        assertTrue(file.length < ICloudLinkSpike.MAXIMUM_FILE_BYTES / 4, "far under the cap: ${file.length}")
    }

    // Records

    @Test fun aSealedRecordSurvivesTheWebRepresentationBitForBit() {
        for (deleted in listOf(false, true)) {
            val record = sealed(3, deleted).copy(recordVersion = SyncRecordVersion(Utf8.encode("jfy3kbz2")))
            val operation = CloudKitWebSpike.modifyBody(listOf(record)).getValue("operations").jsonArray.single().jsonObject
            assertEquals("update", operation.getValue("operationType").jsonPrimitive.content)

            // What the service gives back for it in a feed, with the keys Apple documents.
            val written = operation.getValue("record").jsonObject
            val page = CloudKitWebSpike.parseChanges(feed(written).toString())
            val (name, read) = page.records.single()
            assertEquals(record.id.toString(), name)
            assertEquals(record, read)
            assertEquals(WireCodec.open(record, sealer), WireCodec.open(read, sealer))
        }
    }

    @Test fun theFieldsAreTheOnesTheShippingMapperWrites() {
        for (case in vectors.filter { it.kind == "record-fields" }) {
            val deleted = case.name == "record-tombstone"
            val written = CloudKitWebSpike.modifyBody(listOf(sealed(1, deleted)))
                .getValue("operations").jsonArray.single().jsonObject.getValue("record").jsonObject
            val fields = written.getValue("fields").jsonObject
            assertEquals(case.strings("fields"), fields.keys.sorted())
            assertEquals(case.string("recordType"), written.getValue("recordType").jsonPrimitive.content)
            assertEquals(case.int("deletedAsInt64").toString(), fields.getValue("deleted").jsonObject.getValue("value").jsonPrimitive.content)
            assertEquals(deleted, case.boolean("webInt64ReadsAs"), "a shipped Apple app reads the INT64 as the flag")
        }
    }

    @Test fun aCreateCarriesNoTagAndNothingIsEverForcedOrDeleted() {
        val body = CloudKitWebSpike.modifyBody(listOf(sealed(1), sealed(2, deleted = true)))
        val operations = body.getValue("operations").jsonArray.map { it.jsonObject }
        assertEquals(listOf("create", "create"), operations.map { it.getValue("operationType").jsonPrimitive.content })
        assertTrue(operations.none { "recordChangeTag" in it.getValue("record").jsonObject })
        assertFalse(body.toString().contains("force"))
    }

    @Test fun theLargestRecordFitsTheDocumentedShape() {
        val largest = WireRecord(id = WireFixtures.id(1), rev = "r", deleted = false, blob = ByteArray(900_000) { it.toByte() })
        val bytes = CloudKitWebSpike.modifyBody(listOf(largest)).toString().length
        // Base64 adds a third. Whether the service takes it is experiment E8.
        assertTrue(bytes in 1_200_000..1_201_000, "$bytes")
    }

    @Test fun anUnknownRecordStopsTheFeedAsItDoesOnAppleDevices() {
        val good = CloudKitWebSpike.modifyBody(listOf(sealed(1).copy(recordVersion = SyncRecordVersion(Utf8.encode("1")))))
            .getValue("operations").jsonArray.single().jsonObject.getValue("record").jsonObject
        for (bad in listOf(
            JsonObject(good + ("recordType" to kotlinx.serialization.json.JsonPrimitive("Other"))),
            JsonObject(good + ("recordName" to kotlinx.serialization.json.JsonPrimitive("link"))),
            JsonObject(good - "recordChangeTag"),
        )) assertFailsWith<Failure.Unmappable> { CloudKitWebSpike.parseChanges(feed(bad).toString()) }

        val removed = """{"zones":[{"zoneID":{"zoneName":"SnippetLibrary"},"syncToken":"t","moreComing":false,
            "records":[{"recordName":"${WireFixtures.id(1)}","deleted":true}]}]}"""
        assertEquals(listOf(WireFixtures.id(1).toString()), CloudKitWebSpike.parseChanges(removed).removed)
    }

    private fun feed(record: JsonObject): JsonObject = buildJsonObject {
        putJsonArray("zones") {
            addJsonObject {
                putJsonObject("zoneID") { put("zoneName", "SnippetLibrary"); put("ownerRecordName", "_0123") }
                put("syncToken", "HwoECJGaGRgAIhYI/ZL516KyxaXfARDm2sbu7KeQiZABKAA=")
                put("moreComing", false)
                putJsonArray("records") { add(record) }
            }
        }
    }

    // Sign-in

    @Test fun theCallbackTokenKeepsItsPlusSigns() {
        val token = "54__ab+cd/ef==__x"
        val scheme = CloudKitWebSpike.CALLBACK_SCHEME
        val encoded = CloudKitWebSpike.encode(token)
        assertEquals("54__ab%2Bcd%2Fef%3D%3D__x", encoded)
        for (address in listOf(
            "$scheme://signed-in?ckWebAuthToken=$encoded&ckSession=$encoded",
            "$scheme://signed-in?ckWebAuthToken=$token&ckSession=$token",
            "$scheme://signed-in#ckWebAuthToken=$encoded",
        )) assertEquals(token, CloudKitWebSpike.callbackToken(address), address)
        for (address in listOf(
            "$scheme://signed-in", "$scheme://signed-in?ckWebAuthToken=", "$scheme://signed-in?ckWebAuthToken=a&ckWebAuthToken=b",
            "https://example.com/?ckWebAuthToken=a", "$scheme://signed-in?ckWebAuthToken=a%20b",
        )) assertNull(CloudKitWebSpike.callbackToken(address), address)
        assertTrue(CloudKitWebSpike.url("production", "private", "changes/zone", "k", token).endsWith("&ckWebAuthToken=$encoded"))
    }

    // Errors: bodies observed from Apple's servers (2026-12-25), printed in Apple's reference, or reported by developers

    @Test fun everyKnownRefusalHasItsOwnClass() {
        // Observed.
        assertIs<Failure.ApiTokenRefused>(
            CloudKitWebSpike.classify(401, """{"uuid":"u","reason":"Authentication failed, please check you have the correct API Token for this container","serverErrorCode":"AUTHENTICATION_FAILED"}"""),
        )
        assertIs<Failure.ApiTokenRefused>(
            CloudKitWebSpike.classify(401, """{"uuid" : "u", "serverErrorCode" : "AUTHENTICATION_FAILED", "reason" : "no auth method found"}"""),
        )
        // Documented.
        val signIn = CloudKitWebSpike.classify(
            421, """{"uuid":"u","serverErrorCode":"AUTHENTICATION_REQUIRED","reason":"request needs authorization","redirectURL":"https://idmsa.apple.com/x"}""",
        )
        assertEquals("https://idmsa.apple.com/x", assertIs<Failure.SignInRequired>(signIn).redirectUrl)
        assertIs<Failure.ZoneMissing>(CloudKitWebSpike.classify(404, """{"serverErrorCode":"ZONE_NOT_FOUND"}"""))
        assertEquals(30.0, assertIs<Failure.Busy>(CloudKitWebSpike.classify(429, """{"serverErrorCode":"THROTTLED","retryAfter":30}""")).retryAfter)
        assertIs<Failure.Quota>(CloudKitWebSpike.classify(413, """{"serverErrorCode":"QUOTA_EXCEEDED"}"""))
        // Reported by developers.
        assertIs<Failure.PrivateDatabaseBlocked>(
            CloudKitWebSpike.classify(403, """{"serverErrorCode":"ACCESS_DENIED","reason":"private db access disabled for this account"}"""),
        )
        assertIs<Failure.Busy>(CloudKitWebSpike.classify(409, """{"serverErrorCode":"TRY_AGAIN_LATER","reason":"Sync zone CAS Op-Lock failed"}"""))
        // Not JSON at all: a gateway page.
        assertIs<Failure.Busy>(CloudKitWebSpike.classify(503, "<html>"))
        assertIs<Failure.Other>(CloudKitWebSpike.classify(502, "<html>"))
        assertIs<Failure.SignInRequired>(CloudKitWebSpike.classify(421, ""))
    }

    @Test fun aZoneErrorInsideASuccessfulAnswerIsNotAnEmptyFeed() {
        val body = """{"zones":[{"zoneID":{"zoneName":"SnippetLibrary"},"reason":"Zone does not exist","serverErrorCode":"ZONE_NOT_FOUND"}]}"""
        assertFailsWith<Failure.ZoneMissing> { CloudKitWebSpike.parseChanges(body) }
    }
}
