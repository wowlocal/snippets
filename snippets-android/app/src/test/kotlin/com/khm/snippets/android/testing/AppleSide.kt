package com.khm.snippets.android.testing

import com.khm.snippets.android.platform.sync.AppICloudSessionStore
import com.khm.snippets.core.crypto.AesGcm
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Hkdf
import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.icloud.CloudKitFailure
import com.khm.snippets.core.icloud.CloudKitHttpEngine
import com.khm.snippets.core.icloud.CloudKitHttpRequest
import com.khm.snippets.core.icloud.CloudKitHttpResponse
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.util.UUID

/**
 * Apple's web service in imitation, and an Apple device with the library's keys that leaves link
 * files sealed as Swift seals them.
 *
 * @param secrets Where the phone keeps its sign-in: whose account a link is for.
 */
class AppleSide(private val secrets: MemorySecretStore) : AutoCloseable {
    val cloud = FakeCloudKit().apply { createZone(CloudKitSchema.LIBRARY_ZONE) }

    /** `K_sync` and `K_lib`. */
    var material: ByteArray = Bytes.random(SyncKeyMaterial.MATERIAL_BYTE_COUNT)
    val vaultKey: ByteArray = Bytes.random(32)
    private val vaultSalt = Bytes.random(32)

    /** The client only ever talks to Apple; this is where its requests go instead. */
    val engine = object : CloudKitHttpEngine {
        override suspend fun execute(request: CloudKitHttpRequest, maximumBodyBytes: Long): CloudKitHttpResponse = withContext(Dispatchers.IO) {
            val connection = URI(request.url.replace("https://api.apple-cloudkit.com", cloud.origin)).toURL().openConnection() as HttpURLConnection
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

    /** The address Apple's page returns to after [user] has signed in. */
    fun callback(user: String = FakeCloudKit.DEVICE_USER): String =
        "cloudkit-icloud.com.khm.snippets://signed-in?ckWebAuthToken=${URLEncoder.encode(cloud.signIn(user), "UTF-8")}"

    /** What an Apple device leaves for the phone. @return the code it shows. */
    fun leaveLink(withVault: Boolean = true, identity: String? = null, modifiedAt: Long = System.currentTimeMillis()): String {
        val secret = RecoveryKey.generate()
        val id = UUID.randomUUID().toString()
        val account = identity ?: Base64Std.encode(AppICloudSessionStore(secrets).load()!!.identity.data)
        val vault = if (withVault) {
            val wrap = KeyWrap.wrap(vaultKey, secret, KeyWrap.Purpose.RECOVERY, VAULT_ID, vaultSalt)
            """{"kdf":{"alg":"pbkdf2-hmac-sha256","iterations":600000,"saltP":"${Base64Url.encode(Bytes.random(16))}"},"keyWrap":"$wrap","kid":"$VAULT_ID","vaultSalt":"${Base64Url.encode(vaultSalt)}","wrapRecovery":null}"""
        } else {
            "null"
        }
        val key = Base64Std.encode(material.copyOf(32))
        val wireSalt = Base64Std.encode(material.copyOfRange(32, 64))
        val plaintext = """{"accountIdentity":"$account","library":{"key":"$key","salt":"$wireSalt","schemaVersion":1,"scopeID":"sync-v1"},"schemaVersion":1,"vault":$vault}"""
        val aad = Utf8.encode("snippets-icloud-link-v1\u0000$id")
        val sealed = AesGcm.sealCombined(Hkdf.deriveKey(secret, Utf8.encode("snippets-icloud-link-salt-v1"), aad), Bytes.random(12), Utf8.encode(plaintext), aad)
        val file = """{"algorithm":"snippets-icloud-link-hkdf-sha256-aes256gcm-v1","ciphertext":"${Base64Std.encode(sealed)}","linkID":"$id","schemaVersion":1}"""
        cloud.createZone(CloudKitSchema.LINK_ZONE)
        cloud.now = { modifiedAt }
        cloud.put(CloudKitSchema.LINK_RECORD, FakeCloudKit.fields(CloudKitSchema.LINK_REV, false, Utf8.encode(file)), CloudKitSchema.LINK_ZONE)
        return RecoveryKey.formatted(secret)
    }

    /** One record of the library, sealed under [key]. */
    fun addRecord(key: ByteArray) {
        val id = UUID.randomUUID()
        val blob = SyncKeyMaterial.sealer(key).seal(ByteArray(64), WireIdentity(id, "r1", false))
        cloud.put(id.toString(), FakeCloudKit.fields("r1", false, blob))
    }

    override fun close() = cloud.close()

    companion object {
        const val VAULT_ID = "k-apple"
    }
}
