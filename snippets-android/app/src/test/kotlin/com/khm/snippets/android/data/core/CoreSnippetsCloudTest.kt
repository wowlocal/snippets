package com.khm.snippets.android.data.core

import com.khm.snippets.android.app.CloudBuild
import com.khm.snippets.android.app.ProviderBuild
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.testing.CloudDevice
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.cloud.CloudLibraryChooser
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.cloud.testing.CloudTestServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The app's library with a Snippets Cloud account, at the server of the core tests. */
class CoreSnippetsCloudTest {
    private val server = CloudTestServer()
    private val devices = ArrayList<CloudDevice>()

    @After
    fun close() {
        devices.forEach { it.close() }
        server.close()
    }

    private fun device() = CloudDevice(server).also { devices += it }
    private fun relaunched(device: CloudDevice) = device.relaunch().also { devices[devices.indexOf(device)] = it }
    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(60_000) { block() } }
    private val noChoice = CloudLibraryChooser { _, _ -> error("nothing to choose") }
    private suspend fun RealLibrary.awaitStatus(what: (SyncStatus) -> Boolean) = sync.status.first(what)
    private fun RealLibrary.contents() = library.snapshot.value.entries.map { it.snippet.content }.sorted()

    /** Two phones, from the first account to signing out: the way of a user, with everything real but the server. */
    @Test
    fun twoDevicesShareALibrary() = test {
        val first = device()
        assertNull(first.library.sync.status.value.provider)
        val key = checkNotNull(first.account.createAccount(noChoice).newAccountKey).canonical
        val connected = first.library.awaitStatus { it.provider != null }
        assertEquals(SyncProvider.SnippetsCloud(first.account.state.value.library!!.displayId), connected.provider)
        assertFalse("being connected turns nothing on", connected.isEnabled)
        first.library.library.create(NewSnippet(name = "Greeting", content = "hello")).value()
        assertEquals(Outcome.Success(Unit), first.library.sync.switchTo(SyncProviderKind.SnippetsCloud))

        val second = device()
        second.account.signIn(key, noChoice)
        assertEquals(CloudStage.KEY_REQUIRED, second.account.state.value.stage)
        assertNull("nothing to sync with before it is open", second.library.sync.status.value.connections.snippetsCloud)
        val invitation = second.account.beginPairing()
        first.account.approve(first.account.prepareApproval(invitation.payload))
        assertTrue(second.account.checkPairing())
        second.library.awaitStatus { it.connections.snippetsCloud != null }
        assertEquals(Outcome.Success(Unit), second.library.sync.switchTo(SyncProviderKind.SnippetsCloud))
        assertEquals(listOf("hello"), second.library.contents())

        // A new process finds everything where it was, and goes on.
        val again = relaunched(second)
        again.library.awaitStatus { it.state is SyncState.Idle }
        val id = again.library.library.snapshot.value.entries.single().snippet.id
        again.library.library.update(id, SnippetEdit(content = "hello again")).value()
        assertEquals(Outcome.Success(Unit), again.library.sync.syncNow())
        assertEquals(Outcome.Success(Unit), first.library.sync.syncNow())
        assertEquals(listOf("hello again"), first.library.contents())

        again.library.sync.setEnabled(false).value()
        // No kit was ever checked on it.
        again.account.signOut(acceptsLoss = true)
        assertNull(again.library.awaitStatus { it.provider == null }.connections.snippetsCloud)
        assertEquals("the snippets stay", listOf("hello again"), again.library.contents())
        assertEquals(emptySet<String>(), again.secrets.names.filter { "key" in it }.toSet())
    }

    /** No account, no request: also in a build that has everything. */
    @Test
    fun aDeviceWithoutAnAccountContactsNobody() = test {
        val device = device()
        device.library.library.create(NewSnippet(name = "Greeting", content = "hello")).value()
        device.library.sync.connectionsChanged()
        assertTrue(device.library.sync.switchTo(SyncProviderKind.SnippetsCloud) is Outcome.Failure)
        val status = relaunched(device).library.sync.status.value
        assertFalse(status.isEnabled)
        assertNull(status.provider)
        assertEquals(0, server.requests)
        assertEquals(emptySet<String>(), device.secrets.names)
    }

    @Test
    fun aSignInThatCannotBeReadStopsSyncAndIsNotForgotten() = test {
        val device = device()
        device.account.createAccount(noChoice)
        device.library.awaitStatus { it.provider != null }
        device.library.sync.switchTo(SyncProviderKind.SnippetsCloud).value()
        device.secrets.damage()
        val names = device.secrets.names
        val again = relaunched(device)
        again.library.awaitStatus { it.state == SyncState.CannotStart(SyncStartIssue.CloudSignInUnreadable) }
        assertEquals(CloudStage.UNREADABLE, again.account.state.value.stage)
        assertEquals(names, again.secrets.names)
        assertTrue(again.library.sync.status.value.isEnabled)
    }

    /** Whether the library or the device owns the vault is not decided for this provider. Until then there is no second one. */
    @Test
    fun noVaultIsMadeForACloudLibrary() = test {
        val device = device()
        device.account.createAccount(noChoice)
        device.library.awaitStatus { it.provider != null }
        val id = device.library.library.create(NewSnippet(name = "Token", content = "s3cret")).value()
        device.library.sync.switchTo(SyncProviderKind.SnippetsCloud).value()
        assertEquals(VaultResult.Failure(VaultError.CloudVaultUndecided), device.library.vault.makeSecure(id))
        assertEquals(listOf("s3cret"), device.library.contents())
        assertEquals(Outcome.Success(Unit), device.library.sync.syncNow())
    }

    /** With the defaults there is no account, no backend and no server, whatever one of the two settings says alone. */
    @Test
    fun aBuildHasSnippetsCloudOnlyWithBothSettings() {
        val address = "https://cloud.example.com"
        for ((isEnabled, url) in listOf(false to "", false to address, true to "", true to "http://cloud.example.com", true to "$address/path")) {
            assertNull("$isEnabled $url", CloudBuild.of(isEnabled, url))
        }
        val both = checkNotNull(CloudBuild.of(true, address))
        assertNull(ProviderBuild().cloud)
        assertFalse(ProviderBuild().hasSnippetsCloud)
        assertNull("never without the flag", ProviderBuild(hasSnippetsCloud = false, cloud = both).cloud)
        assertNotNull(ProviderBuild(hasSnippetsCloud = true, cloud = both).cloud)
    }

}
