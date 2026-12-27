package com.khm.snippets.core.icloud

import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import java.io.IOException

/** A sign-in: the web token that the next request will use up, and whose it is. */
class ICloudSession(val webToken: String, val identity: SyncAccountIdentity) {
    override fun toString(): String = "ICloudSession(redacted)"
}

/**
 * Keeps the one [ICloudSession] of this device, token and identity together, encrypted and
 * outside every backup (`docs/spec/05-icloud.md` §9). The app implements it on its secret
 * store; background rounds need it without the owner present.
 *
 * The functions block and are called off the main thread. Only [CloudKitWebClient] calls
 * [save] and [clear], one at a time.
 */
interface ICloudSessionStore {

    /**
     * The stored session; `null` when there is none, or when what is stored can never be
     * read again.
     *
     * @throws IOException when the store cannot answer now. That is never "signed out".
     */
    @Throws(IOException::class)
    fun load(): ICloudSession?

    /**
     * Replaces the session in one step. It is **durable when this returns**: the token it
     * replaces is already worthless.
     */
    @Throws(IOException::class)
    fun save(session: ICloudSession)

    @Throws(IOException::class)
    fun clear()
}
