package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.icloud.testing.FakeCloudKit.Fault
import com.khm.snippets.core.icloud.testing.ICloudFixture
import com.khm.snippets.core.icloud.testing.live
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The link file as Swift's crypto writes it (vector `I01`), what is refused, and the record it lies in. */
class ICloudLinkFileTest {

    private val vectors = SwiftVectors.cases("I01-icloud-link")
    private val case = vectors.first { it.name == "link-with-vault" }
    private val file = case.string("file")
    private val code = case.string("code")
    private val signedIn = SyncAccountIdentity(case.bytes("identityHex"))

    private fun open(text: String = file, code: String = this.code, account: SyncAccountIdentity = signedIn) =
        ICloudLinkFile.open(Utf8.encode(text), code, account)

    /** [plaintext] sealed as Swift does it, under the code of [case]. */
    private fun sealed(plaintext: String): String {
        val aad = case.bytes("aadHex")
        val key = Hkdf.deriveKey(case.bytes("secretHex"), Utf8.encode("snippets-icloud-link-salt-v1"), aad)
        assertContentEquals(case.bytes("keyHex"), key)
        val combined = AesGcm.sealCombined(key, case.bytes("nonceHex"), Utf8.encode(plaintext), aad)
        return """{"algorithm":"${ICloudLinkFile.ALGORITHM}","ciphertext":"${Base64Std.encode(combined)}","linkID":"${case.string("linkID")}","schemaVersion":1}"""
    }

    @Test fun aLinkFileWrittenBySwiftOpens() {
        val cases = vectors.filter { it.kind == "link-file" }
        assertEquals(3, cases.size)
        for (case in cases) {
            val typed = case.string("code").lowercase().replace('-', ' ')
            ICloudLinkFile.open(Utf8.encode(case.string("file")), typed, SyncAccountIdentity(case.bytes("identityHex"))).use { contents ->
                assertContentEquals(case.bytes("materialHex"), contents.material, case.label)
                if (case.isNull("libraryKeyHex")) {
                    assertNull(contents.vault, case.label)
                    return@use
                }
                val vault = assertNotNull(contents.vault, case.label)
                assertContentEquals(case.bytes("libraryKeyHex"), vault.libraryKey(), case.label)
                // The wrap that stays in `vault.json` answers to the user's own recovery key,
                // never to the one-time code.
                val kept = vault.scope.wrapRecovery
                if (case.isNull("userRecoveryKeyHex")) {
                    assertNull(kept, case.label)
                    return@use
                }
                val (kid, salt) = vault.scope.kid to vault.scope.vaultSaltBytes!!
                assertContentEquals(
                    vault.libraryKey(), KeyWrap.unwrap(kept!!, case.bytes("userRecoveryKeyHex"), KeyWrap.Purpose.RECOVERY, kid, salt),
                )
                assertFailsWith<KeyWrap.Failure.WrongKey> {
                    KeyWrap.unwrap(kept, case.bytes("secretHex"), KeyWrap.Purpose.RECOVERY, kid, salt)
                }
            }
        }
    }

    @Test fun aLinkFileRefusesTyposOtherCodesOtherAccountsAndChanges() {
        assertIs<RecoveryKey.Failure.ChecksumMismatch>(
            assertFailsWith<ICloudLinkFile.Failure.InvalidCode> { open(code = "M2GT-58X4-MPKA-FA59-NANT-SBDE-NWK") }.reason,
        )
        assertIs<RecoveryKey.Failure.WrongLength>(assertFailsWith<ICloudLinkFile.Failure.InvalidCode> { open(code = "M2GT") }.reason)
        assertFailsWith<ICloudLinkFile.Failure.IncorrectCode> { open(code = RecoveryKey.formatted(ByteArray(16) { 7 })) }
        val other = SyncAccountIdentity(vectors.first { it.name == "identity-other-user" }.bytes("identityHex"))
        assertFailsWith<ICloudLinkFile.Failure.OtherAccount> { open(account = other) }
        // The link id is authenticated, a newer version is named as such, and extra keys are refused.
        assertFailsWith<ICloudLinkFile.Failure.IncorrectCode> { open(file.replace("11111111-2222", "11111111-2223")) }
        assertFailsWith<ICloudLinkFile.Failure.UnsupportedVersion> { open(file.replace("\"schemaVersion\":1", "\"schemaVersion\":2")) }
        assertFailsWith<ICloudLinkFile.Failure.InvalidFile> { open(file.replace("{\"algorithm\"", "{\"a\":1,\"algorithm\"")) }
        assertTrue(file.length < ICloudLinkFile.MAXIMUM_FILE_BYTES / 4, "far under the cap: ${file.length}")
    }

    @Test fun aDamagedFileIsNeverMistakenForAWrongCode() {
        for (damaged in listOf(
            "", "{", "[]", "null", file.dropLast(1), "$file ".repeat(20), file + " ".repeat(ICloudLinkFile.MAXIMUM_FILE_BYTES),
            file.replace("\"schemaVersion\":1", "\"schemaVersion\":0"), file.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
            file.replace("aes256gcm-v1", "aes256gcm-v0"), file.replace("\"linkID\":\"1", "\"linkID\":\"A"),
            file.replace("\"ciphertext\":\"", "\"ciphertext\":\"!"), file.replace("{\"algorithm\"", "{\"linkID\":\"x\",\"algorithm\""),
        )) assertFailsWith<ICloudLinkFile.Failure.InvalidFile>(damaged.take(60)) { open(damaged) }
        // A newer version is told apart before anything else about it is judged.
        assertFailsWith<ICloudLinkFile.Failure.UnsupportedVersion> { open("""{"schemaVersion":2,"somethingNew":true}""") }
        // Every single changed byte of the ciphertext is noticed; the seal cannot say why it fails.
        val start = file.indexOf("\"ciphertext\":\"") + 14
        for (index in listOf(0, 20, 400)) {
            val changed = StringBuilder(file).also { it[start + index] = if (it[start + index] == 'A') 'B' else 'A' }.toString()
            assertFailsWith<ICloudLinkFile.Failure.IncorrectCode> { open(changed) }
        }
    }

    /** Sealed correctly, and still not what a link file holds. */
    @Test fun whatIsInsideIsCheckedToo() {
        val plaintext = case.string("plaintext")
        assertContentEquals(case.bytes("materialHex"), open(sealed(plaintext)).material)
        assertFailsWith<ICloudLinkFile.Failure.UnsupportedVersion> { open(sealed(plaintext.replace("},\"schemaVersion\":1,\"vault\"", "},\"schemaVersion\":2,\"vault\""))) }
        val kid = Regex("\"kid\":\"([^\"]+)\"").find(plaintext)!!.groupValues[1]
        for ((what, changed) in mapOf(
            "not an object" to "[]",
            "an extra key" to plaintext.replaceFirst("{", "{\"a\":1,"),
            "a short identity" to plaintext.replace(Regex("\"accountIdentity\":\"[^\"]+\""), "\"accountIdentity\":\"AAAA\""),
            "another scope" to plaintext.replace("sync-v1", "sync-v2"),
            "a missing key" to plaintext.replace(Regex("\"key\":\"[^\"]+\",\"salt\""), "\"salt\""),
            "another vault's wrap" to plaintext.replace("\"kid\":\"$kid\"", "\"kid\":\"k-other\""),
            "an unprintable id" to plaintext.replace("\"kid\":\"$kid\"", "\"kid\":\"k\\n\""),
            "no iterations" to plaintext.replace(Regex("\"iterations\":\\d+"), "\"iterations\":0"),
            "a short salt" to plaintext.replace(Regex("\"vaultSalt\":\"[^\"]+\""), "\"vaultSalt\":\"AAAA\""),
            "a wrap that is no text" to plaintext.replace(Regex("\"wrapRecovery\":\"[^\"]+\""), "\"wrapRecovery\":1"),
            "a wrap without end" to plaintext.replace(Regex("\"wrapRecovery\":\"[^\"]+\""), "\"wrapRecovery\":\"${"x".repeat(1_025)}\""),
        )) {
            assertTrue(changed != plaintext, what)
            assertFailsWith<ICloudLinkFile.Failure.InvalidFile>(what) { open(sealed(changed)) }
        }
    }

    // The record it lies in

    private fun ICloudFixture.leaveLink(text: String = file, rev: String = "link-v1", deleted: Boolean = false, ageMillis: Long = 0) {
        fake.createZone(CloudKitSchema.LINK_ZONE)
        fake.now = { System.currentTimeMillis() - ageMillis }
        fake.put("link", FakeCloudKit.fields(rev, deleted, Utf8.encode(text)), CloudKitSchema.LINK_ZONE)
        fake.now = System::currentTimeMillis
    }

    @Test fun aLinkIsReadOpenedAndUsedUp() = live {
        val phone = phone()
        val mailbox = ICloudLinkMailbox(phone.client)
        assertNull(mailbox.read(), "no zone")
        leaveLink()
        val letter = mailbox.read()!!
        ICloudLinkFile.open(letter.file, code, phone.client.signedInIdentity()!!).close()

        // A wrong code leaves the file where it is.
        assertFailsWith<ICloudLinkFile.Failure.IncorrectCode> { open(code = RecoveryKey.formatted(ByteArray(16) { 7 })) }
        assertNotNull(mailbox.read())
        mailbox.consume(letter)
        assertNull(mailbox.read(), "a code works once")
        mailbox.consume(letter)
        // The library itself is untouched by all of this.
        assertEquals(emptySet(), fake.recordNames())
        assertTrue(fake.calls.none { "SnippetLibrary" in it.body.toString() })
    }

    @Test fun anExpiredLinkIsRefusedByTheServersClocks() = live {
        val mailbox = ICloudLinkMailbox(phone().client)
        for ((age, isFresh) in listOf(0L to true, 590_000L to true, 605_000L to false, 86_400_000L to false, -30_000L to true, -65_000L to false)) {
            leaveLink(ageMillis = age)
            if (isFresh) assertNotNull(mailbox.read(), "$age") else assertFailsWith<ICloudLinkMailbox.Expired>("$age") { mailbox.read() }
        }
        assertEquals(false, ICloudLinkMailbox.isFresh(null, 1L))
        assertEquals(false, ICloudLinkMailbox.isFresh(1L, null))
    }

    /** An old file put back is fresh by the server's clock, and still opens only with the code it was made for. */
    @Test fun aFileThatIsPutBackIsUselessWithoutItsCode() = live {
        val phone = phone()
        val mailbox = ICloudLinkMailbox(phone.client)
        leaveLink()
        val used = mailbox.read()!!
        mailbox.consume(used)

        leaveLink(sealed(case.string("plaintext")))
        val replayed = mailbox.read()!!
        val newCode = RecoveryKey.formatted(ByteArray(16) { 9 })
        assertFailsWith<ICloudLinkFile.Failure.IncorrectCode> { ICloudLinkFile.open(replayed.file, newCode, signedIn) }
        // And using up the first one again does not touch what has taken its place.
        mailbox.consume(used)
        assertNotNull(mailbox.read())
    }

    @Test fun whatIsNoLinkIsToldApart() = live {
        val mailbox = ICloudLinkMailbox(phone().client)
        leaveLink(rev = "link-v2")
        assertFailsWith<ICloudLinkFile.Failure.UnsupportedVersion> { mailbox.read() }
        leaveLink(deleted = true)
        assertNull(mailbox.read())
        for ((fault, failure) in listOf(
            Fault.LostRequest to CloudKitFailure.Unreachable::class, Fault.Refuse(503, null) to CloudKitFailure.Refused::class,
            Fault.Answer("{}") to CloudKitFailure.InvalidAnswer::class, Fault.Refuse(421, null) to CloudKitFailure.SignInRequired::class,
        )) {
            fake.plan(fault, "records/lookup")
            assertEquals<Any>(failure, assertFailsWith<CloudKitFailure> { mailbox.read() }::class)
        }
        leaveLink()
        val letter = mailbox.read()!!
        fake.plan(Fault.Refuse(500, "INTERNAL_ERROR"), "records/modify")
        mailbox.consume(letter)   // Not worth a failure: the keys are stored already.
        assertNotNull(mailbox.read())
    }
}
