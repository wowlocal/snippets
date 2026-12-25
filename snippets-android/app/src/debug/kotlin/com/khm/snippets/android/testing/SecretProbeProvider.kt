package com.khm.snippets.android.testing

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Process
import com.khm.snippets.android.platform.security.KeystoreSecretStore
import com.khm.snippets.android.platform.security.SecretRead

/**
 * Debug builds: the secret store in a process of its own (`:probe`), so an instrumented test can
 * write in one process, kill it, and read in another. Not exported.
 */
class SecretProbeProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val store = KeystoreSecretStore(requireNotNull(context))
        val name = requireNotNull(arg)
        val result = Bundle().apply { putInt(KEY_PID, Process.myPid()) }
        when (method) {
            METHOD_WRITE -> store.write(name, requireNotNull(extras?.getByteArray(KEY_VALUE)))
            METHOD_READ -> result.putByteArray(KEY_VALUE, (store.read(name) as? SecretRead.Found)?.value)
        }
        return result
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0

    companion object {
        const val METHOD_WRITE = "write"
        const val METHOD_READ = "read"
        const val KEY_VALUE = "value"
        const val KEY_PID = "pid"
    }
}
