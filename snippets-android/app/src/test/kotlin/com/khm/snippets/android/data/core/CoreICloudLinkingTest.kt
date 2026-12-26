package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinkStep
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.FakeDeviceAuthenticator
import com.khm.snippets.android.platform.security.SecretRead
import com.khm.snippets.android.platform.sync.AppICloudSessionStore
import com.khm.snippets.android.testing.MemorySecretStore
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.icloud.CloudKitEnvironment
import com.khm.snippets.core.icloud.CloudKitFailure
import com.khm.snippets.core.icloud.CloudKitHttpEngine
import com.khm.snippets.core.icloud.CloudKitHttpRequest
import com.khm.snippets.core.icloud.CloudKitHttpResponse
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.CloudKitWebClient
import com.khm.snippets.core.icloud.ICloudFailureCode
import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireIdentity
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import com.khm.snippets.core.vault.VaultKeyStoreException

/** Linking against an imitation of Apple's web service, with a real vault and a link file sealed as Swift seals it. */
class CoreICloudLinkingTest {
    private val apple = FakeCloudKit().apply { createZone(CloudKitSchema.LIBRARY_ZONE) }
    private val root = Files.createTempDirectory("library").toFile()
    private val owner = FakeDeviceAuthenticator()
    private val secrets = MemorySecretStore()

    /** The client only ever talks to Apple; this is where its requests go instead. */
    private val engine = object : CloudKitHttpEngine {
        override suspend fun execute(request: CloudKitHttpRequest, maximumBodyBytes: Long): CloudKitHttpResponse = withContext(Dispatchers.IO) {
            val connection = URI(request.url.replace("https://api.apple-cloudkit.com", apple.origin)).toURL().openConnection() as HttpURLConnection
            connection.requestMethod = request.method
            val status = try {
                request.body?.let {
                    connection.doOutput = true
                    connection.outputStream.use { out -> out.write(it) }
                }
                connection.responseCode
            } catch (_: IOException) {
                throw CloudKitFailure.Unreachable("network")
            }
            val body = (if (status < 400) connection.inputStream else connection.errorStream)?.readBytes()
            CloudKitHttpResponse(status, connection.headerFields.filterKeys { it != null }.map { (name, values) -> name.lowercase() to values.first() }.toMap(), body)
        }
    }

    private fun unopened() = CoreICloudLinking(
        CloudKitWebClient(CloudKitEnvironment.PRODUCTION, FakeCloudKit.API_TOKEN, AppICloudSessionStore(secrets), engine),
        secrets, File(root, "ICloud"), DeviceVaultAuthenticator(owner), { "Move" }, Dispatchers.IO,
    )

    private val linking = unopened()
    private val library = RealLibrary(root, backends = listOf(linking.backend), owner = owner).open()

    init {
        linking.open(library.secure)
    }

    /** Another process on the same files. */
    private fun linking() = unopened().also { it.open(library.secure) }
    private val material = Bytes.random(SyncKeyMaterial.MATERIAL_BYTE_COUNT)
    private val vaultKey = Bytes.random(32)
    private val steps = ArrayList<ICloudLinkStep>()

    @After
    fun close() {
        apple.close()
        library.close()
    }

    private suspend fun signIn(user: String = FakeCloudKit.DEVICE_USER): Outcome<Unit, ICloudError> {
        assertTrue(linking.signInPage() is Outcome.Success)
        val token = URLEncoder.encode(apple.signIn(user), "UTF-8")
        return linking.finishSignIn("cloudkit-icloud.com.khm.snippets://signed-in?ckWebAuthToken=$token")
    }

    /** What an Apple device leaves for this phone. @return the code it shows. */
    private suspend fun leaveLink(withVault: Boolean = true, identity: String? = null, modifiedAt: Long = System.currentTimeMillis()): String {
        val secret = RecoveryKey.generate()
        val id = UUID.randomUUID().toString()
        val account = identity ?: Base64Std.encode(AppICloudSessionStore(secrets).load()!!.identity.data)
        val salt = Bytes.random(32)
        val vault = if (withVault) {
            val wrap = KeyWrap.wrap(vaultKey, secret, KeyWrap.Purpose.RECOVERY, "k-apple", salt)
            """{"kdf":{"alg":"pbkdf2-hmac-sha256","iterations":600000,"saltP":"${Base64Url.encode(Bytes.random(16))}"},"keyWrap":"$wrap","kid":"k-apple","vaultSalt":"${Base64Url.encode(salt)}","wrapRecovery":null}"""
        } else {
            "null"
        }
        val key = Base64Std.encode(material.copyOf(32))
        val wireSalt = Base64Std.encode(material.copyOfRange(32, 64))
        val plaintext = """{"accountIdentity":"$account","library":{"key":"$key","salt":"$wireSalt","schemaVersion":1,"scopeID":"sync-v1"},"schemaVersion":1,"vault":$vault}"""
        val aad = Utf8.encode("snippets-icloud-link-v1\u0000$id")
        val sealed = AesGcm.sealCombined(Hkdf.deriveKey(secret, Utf8.encode("snippets-icloud-link-salt-v1"), aad), Bytes.random(12), Utf8.encode(plaintext), aad)
        val file = """{"algorithm":"snippets-icloud-link-hkdf-sha256-aes256gcm-v1","ciphertext":"${Base64Std.encode(sealed)}","linkID":"$id","schemaVersion":1}"""
        apple.createZone(CloudKitSchema.LINK_ZONE)
        apple.now = { modifiedAt }
        apple.put(CloudKitSchema.LINK_RECORD, FakeCloudKit.fields(CloudKitSchema.LINK_REV, false, Utf8.encode(file)), CloudKitSchema.LINK_ZONE)
        return RecoveryKey.formatted(secret)
    }

    /** One record of the library, sealed under [key]. */
    private fun addRecord(key: ByteArray) {
        val id = UUID.randomUUID()
        val blob = SyncKeyMaterial.sealer(key).seal(ByteArray(64), WireIdentity(id, "r1", false))
        apple.put(id.toString(), FakeCloudKit.fields("r1", false, blob))
    }

    private suspend fun link(code: String, moves: Boolean = false) = linking.link(code, moves) { steps += it }

    /** What another device with the same key reads. */
    private suspend fun recordsAtApple(): Map<UUID, SyncEnvelope> {
        val key = checkNotNull(linking.backend.locationKey())
        val connection = linking.backend.open(library.locations.protocolLocations(key)!!)
        return connection.transport.fetchChanges(null).records.associate { it.id to WireCodec.open(it, connection.sealer) }
    }

    /** The whole way: a phone is linked, syncs both kinds of snippets, loses its sign-in and is unlinked. */
    @Test
    fun aLinkedPhoneSyncsOrdinaryAndSecureSnippets() = runBlocking {
        signIn()
        assertTrue(link(leaveLink()) is Outcome.Success)
        library.connections = SyncConnections(iCloud = SyncProvider.ICloud)
        library.sync.connectionsChanged()
        val ordinary = library.library.create(NewSnippet(name = "Greeting", content = "hello")).value()
        assertEquals(Outcome.Success(Unit), library.sync.switchTo(SyncProviderKind.ICloud))
        assertEquals("the vault is the Apple devices' own", VaultOwner.ICloudLibrary, library.sync.vaultOwner.value)
        val secure = library.library.create(NewSnippet(name = "Token", content = "s3cret")).value()
        library.vault.makeSecure(secure).value()
        assertEquals(Outcome.Success(Unit), library.sync.syncNow())
        val records = recordsAtApple()
        assertEquals("hello", String(records.getValue(ordinary).fields!!.content, Charsets.UTF_8))
        assertTrue(records.getValue(secure).secure)
        assertFalse("s3cret" in String(records.getValue(secure).fields!!.content, Charsets.ISO_8859_1))

        // Apple ends the sign-in: nothing is lost, and the same account goes on.
        apple.endSessions()
        library.library.update(ordinary, SnippetEdit(content = "hello again")).value()
        assertTrue(library.sync.syncNow() is Outcome.Failure)
        assertEquals(SyncState.NeedsAuthentication(SyncFailureCode(ICloudFailureCode.SIGN_IN)), library.sync.status.value.state)
        assertTrue(signIn() is Outcome.Success)
        library.sync.connectionsChanged()
        assertEquals(Outcome.Success(Unit), library.sync.syncNow())
        assertEquals("hello again", String(recordsAtApple().getValue(ordinary).fields!!.content, Charsets.UTF_8))

        // Off, then unlinked: sync cannot be turned on with the key that may still be here.
        library.sync.setEnabled(false).value()
        secrets.isAvailable = false
        assertTrue(linking.unlink() is Outcome.Failure)
        secrets.isAvailable = true
        assertTrue("the key is still here", linking.keyName in secrets.names)
        library.connections = SyncConnections()
        library.sync.connectionsChanged()
        assertEquals(null, library.sync.status.value.provider)
        assertTrue(library.sync.switchTo(SyncProviderKind.ICloud) is Outcome.Failure)
        assertFalse(library.sync.status.value.isEnabled)
        assertEquals(2, library.library.snapshot.value.entries.size)
    }

    private fun error(outcome: Outcome<Unit, ICloudError>) = (outcome as Outcome.Failure).error

    @Test
    fun aLinkStoresTheKeysAndUsesTheCodeUp() = runBlocking {
        addRecord(material)
        linking.refresh()
        assertEquals(ICloudState.NotLinked(isSignedIn = false), linking.state.value)
        assertTrue(signIn() is Outcome.Success)
        assertEquals(ICloudState.NotLinked(isSignedIn = true), linking.state.value)
        assertTrue(linking.findLibrary() is Outcome.Success)
        val code = leaveLink()
        assertEquals(ICloudError.CodeInvalid, error(link("7K2M")))
        assertEquals(ICloudError.CodeIncorrect, error(link(RecoveryKey.formatted(RecoveryKey.generate()))))
        assertTrue(link(code.lowercase()) is Outcome.Success)
        assertEquals(ICloudLinkStep.entries, steps.takeLast(3))
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = true), linking.state.value)
        assertArrayEquals(material, (secrets.read(linking.keyName) as SecretRead.Found).value)
        assertEquals("k-apple", library.secure.document!!.kid)
        assertTrue(apple.recordNames(CloudKitSchema.LINK_ZONE).isEmpty())
        assertEquals(ICloudError.CodeMissing, error(link(code)))

        // Another process finds the link; no key is in the file that says so.
        val next = linking()
        next.refresh()
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = true), next.state.value)
        val record = File(library.root, "ICloud/link.json").readText()
        assertFalse(record.contains(Base64Std.encode(material.copyOf(32))) || record.contains(code))
    }

    @Test
    fun nothingIsStoredWhenTheKeyOpensNothing() = runBlocking {
        addRecord(Bytes.random(64))
        signIn()
        assertEquals(ICloudError.KeyMismatch, error(link(leaveLink())))
        assertEquals(SecretRead.Absent, secrets.read(linking.keyName))
        assertEquals(null, library.secure.document)
        assertTrue(linking.state.value is ICloudState.NotLinked)
    }

    @Test
    fun whatAppleSaysIsToldApart() = runBlocking {
        assertEquals(ICloudError.SignInIncomplete, error(linking.finishSignIn("cloudkit-icloud.com.khm.snippets://signed-in")))
        signIn()
        assertEquals(ICloudError.CodeExpired, error(link(leaveLink(modifiedAt = System.currentTimeMillis() - 700_000))))
        assertEquals(ICloudError.CodeOtherAccount, error(link(leaveLink(identity = Base64Std.encode(Bytes.random(32))))))
        apple.deleteZone(CloudKitSchema.LIBRARY_ZONE)
        assertEquals(ICloudError.LibraryMissing, error(linking.findLibrary()))
        apple.privateDatabaseBlocked = true
        assertEquals(ICloudError.Blocked, error(linking.findLibrary()))
        apple.privateDatabaseBlocked = false
        apple.endSessions()
        assertEquals(ICloudError.SignInRequired, error(linking.findLibrary()))
        apple.apiTokenRevoked = true
        assertEquals(ICloudError.AppToken, (linking.signInPage() as Outcome.Failure).error)
        apple.close()
        assertEquals(ICloudError.Offline, (linking().signInPage() as Outcome.Failure).error)
    }

    @Test
    fun anotherAccountIsRefusedAndUnlinkingForgetsEverythingButTheVault() = runBlocking {
        signIn()
        assertTrue(link(leaveLink(withVault = false)) is Outcome.Success)
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = false), linking.state.value)
        assertEquals(ICloudError.OtherAccount, error(signIn(FakeCloudKit.OTHER_USER)))
        assertTrue(signIn() is Outcome.Success)
        assertTrue(linking.unlink() is Outcome.Success)
        assertEquals(ICloudState.NotLinked(isSignedIn = false), linking.state.value)
        assertEquals(emptySet<String>(), secrets.names)
    }

    @Test
    fun secureSnippetsOfThisDeviceMoveOnlyWhenAsked() = runBlocking {
        val pending = library.vault.prepareVaultSetup()
        library.vault.commitVaultSetup((pending as com.khm.snippets.android.data.VaultResult.Success).value!!)
        library.vault.session.unlock(com.khm.snippets.core.vault.VaultAuthenticationReason.MakeSecure).fill(0)
        library.secure.addSecure("Token", "token", "body".toByteArray(), emptyList(), true, false)
        signIn()
        val code = leaveLink()
        assertEquals(ICloudError.VaultMoveRequired(1), error(link(code)))
        assertFalse(library.secure.document!!.kid == "k-apple")
        assertTrue(link(code, moves = true) is Outcome.Success)
        assertEquals("k-apple", library.secure.document!!.kid)
        assertEquals(1, library.secure.count)
    }

    // region Defects found in review. Each case fails until its defect is fixed.

    /** The record goes first, and only a linked device is offered Unlink: what stays then stays for good. */
    @Test
    fun anInterruptedUnlinkCanBeFinished() = runBlocking {
        signIn()
        assertTrue(link(leaveLink()) is Outcome.Success)
        secrets.isAvailable = false
        assertTrue(linking.unlink() is Outcome.Failure)
        secrets.isAvailable = true

        val next = linking()
        next.refresh()
        assertTrue("${next.state.value} with ${secrets.names}", next.state.value is ICloudState.Linked || secrets.names.isEmpty())
    }

    /** For example because the screen lock was removed, or the secure snippets were removed from this device. */
    @Test
    fun aLostVaultKeyIsNotReportedAsReady() = runBlocking {
        signIn()
        assertTrue(link(leaveLink()) is Outcome.Success)
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = true), linking.state.value)
        library.keys.delete("k-apple")
        linking.refresh()
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = false), linking.state.value)
    }

    @Test
    fun aDamagedRecordIsNotADeadEnd() = runBlocking {
        File(library.root, "ICloud").mkdirs()
        File(library.root, "ICloud/link.json").writeText("{")
        linking.refresh()
        assertEquals(ICloudState.NotLinked(isSignedIn = false), linking.state.value)
        assertTrue(signIn() is Outcome.Success)
    }

    @Test
    fun aCancelledMoveLeavesNoKeyBehind() = runBlocking {
        val pending = library.vault.prepareVaultSetup()
        library.vault.commitVaultSetup((pending as com.khm.snippets.android.data.VaultResult.Success).value!!)
        library.vault.session.unlock(com.khm.snippets.core.vault.VaultAuthenticationReason.MakeSecure).fill(0)
        library.secure.addSecure("Token", "token", "body".toByteArray(), emptyList(), true, false)
        library.vault.session.lock()
        signIn()
        val code = leaveLink()
        owner.answer = com.khm.snippets.android.platform.AuthResult.Cancelled
        assertTrue(link(code, moves = true) is Outcome.Failure)
        assertEquals(SecretRead.Absent, secrets.read(linking.keyName))
    }

    // endregion

    // region Unlinking, half done

    private val record get() = File(library.root, "ICloud/link.json")

    private suspend fun linkAndFailToUnlink() {
        signIn()
        assertTrue(link(leaveLink()) is Outcome.Success)
        secrets.isAvailable = false
        assertTrue(linking.unlink() is Outcome.Failure)
        assertEquals("a store that is silent proves nothing", ICloudState.NotLinked(needsReset = true), linking.state.value)
        secrets.isAvailable = true
    }

    @Test
    fun theNextStartFinishesAnUnlink() = runBlocking {
        linkAndFailToUnlink()
        assertFalse("the secrets are still there", secrets.names.isEmpty())
        val next = linking()
        next.refresh()
        assertEquals(ICloudState.NotLinked(), next.state.value)
        assertEquals(emptySet<String>(), secrets.names)
        assertFalse(record.exists())
    }

    /** Otherwise the old unlink would later take the new sign-in and the new key with it. */
    @Test
    fun aNewSignInComesAfterTheOldUnlink() = runBlocking {
        linkAndFailToUnlink()
        assertTrue(signIn() is Outcome.Success)
        assertEquals(ICloudState.NotLinked(isSignedIn = true), linking.state.value)
        assertTrue(link(leaveLink()) is Outcome.Success)
        linking.refresh()
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = true), linking.state.value)
    }

    /** The key is of no use without the record, but it is a key: it is offered for removal, and a new link replaces it. */
    @Test
    fun aDamagedRecordOfALinkedDeviceOffersAReset() = runBlocking {
        signIn()
        assertTrue(link(leaveLink()) is Outcome.Success)
        record.writeText("{")
        val next = linking()
        next.refresh()
        assertEquals(ICloudState.NotLinked(isSignedIn = true, needsReset = true), next.state.value)
        assertTrue(next.unlink() is Outcome.Success)
        assertEquals(ICloudState.NotLinked(), next.state.value)
        assertEquals(emptySet<String>(), secrets.names)

        record.writeText("{")
        assertTrue(signIn() is Outcome.Success)
        assertTrue(link(leaveLink()) is Outcome.Success)
        assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = true), linking.state.value)
    }

    // endregion

    /** A record without its keys would call this device linked and leave it without a way to read anything. */
    @Test
    fun theRecordIsWrittenAfterBothKeys() = runBlocking {
        signIn()
        val code = leaveLink()
        val hadRecord = ArrayList<Boolean>()
        secrets.onWrite = { name ->
            if (name == linking.keyName) {
                hadRecord += record.exists()
                library.keys.failEveryOperation(VaultKeyStoreException.Unavailable("test"))
            }
        }
        assertTrue("the vault's key cannot be saved", link(code) is Outcome.Failure)
        library.keys.failEveryOperation(null)
        assertEquals(listOf(false), hadRecord)
        assertFalse(record.exists())
        assertEquals(SecretRead.Absent, secrets.read(linking.keyName))
        assertEquals(ICloudState.NotLinked(isSignedIn = true), linking.state.value)

        secrets.onWrite = {}
        assertTrue(link(code) is Outcome.Success)
        assertTrue(record.exists())
    }

    /** Linking again must not take away the key that works. */
    @Test
    fun aLinkThatFailsKeepsTheKeyThatWasThere() = runBlocking {
        signIn()
        assertTrue(link(leaveLink()) is Outcome.Success)
        val before = Bytes.random(SyncKeyMaterial.MATERIAL_BYTE_COUNT)
        secrets.write(linking.keyName, before)
        secrets.onWrite = { library.keys.failEveryOperation(VaultKeyStoreException.Unavailable("test")) }
        assertTrue(link(leaveLink()) is Outcome.Failure)
        library.keys.failEveryOperation(null)
        assertArrayEquals(before, (secrets.read(linking.keyName) as SecretRead.Found).value)
    }
}
