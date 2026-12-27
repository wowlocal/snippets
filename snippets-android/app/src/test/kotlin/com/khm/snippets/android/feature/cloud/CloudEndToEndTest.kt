package com.khm.snippets.android.feature.cloud

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.BodyPurpose
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.VaultWait
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.ShareSheet
import com.khm.snippets.android.testing.CloudDevice
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.GitMemory
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.cloud.testing.CloudTestServer
import com.khm.snippets.core.git.testing.GitFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors

/** What a user does on the screens, down to the library on the disk and a server on this machine. */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudEndToEndTest {
    private val mainThread = Executors.newSingleThreadExecutor { Thread(it, "view-models") }.asCoroutineDispatcher()

    @Before
    fun setMain() = Dispatchers.setMain(mainThread)

    private val server = CloudTestServer()
    private val hands = ArrayList<Hands>()

    @After
    fun close() {
        hands.forEach { it.device.close() }
        server.close()
        Dispatchers.resetMain()
        mainThread.close()
    }

    /** The screens of one device, and somebody in front of them. */
    private inner class Hands(var device: CloudDevice = CloudDevice(server)) {
        private val overlays = Overlays()
        private lateinit var switcher: ProviderSwitcher
        private lateinit var flow: CloudFlow
        lateinit var viewModel: CloudViewModel
            private set
        var scan: QrScan = QrScan.Unavailable
        val library get() = device.library
        val account get() = device.account.state.value

        init {
            hands += this
            show()
        }

        private fun show() {
            val scope = library.scope
            switcher = ProviderSwitcher(library.sync, library.library, overlays, scope)
            flow = CloudFlow(device.account, library.sync, switcher, { scan }, overlays, scope, device.prompt::lastResult)
            val sheet = object : ShareSheet {
                override fun shareText(text: String, title: String?) = Unit
                override fun shareDocument(uri: String, mimeType: String) = Unit
            }
            viewModel = CloudViewModel(
                SavedStateHandle(), device.account, flow, library.sync, library.library, FakeTimeFormatter(),
                ClipboardService(FakeClipboard(), library.clock, scope, RecordingScheduler()), sheet,
            )
        }

        suspend fun relaunch() {
            device = device.relaunch()
            show()
        }

        suspend fun tap(action: CloudAction) {
            until("$action") { action in viewModel.uiState.value.actions && !flow.state.value.isWorking }
            touch { viewModel.onAction(action) }
        }

        suspend fun tap(action: CloudCardAction) = touch { viewModel.onCardAction(action) }

        /** On the thread of the screens, as a tap is. */
        suspend fun touch(work: () -> Unit) = library.scope.async { work() }.await()

        /** Waits until the overlay is a [T] that can be answered, and answers it. */
        suspend inline fun <reified T : CloudOverlay> on(crossinline isRight: (T) -> Boolean = { true }, noinline answer: (T) -> CloudAnswer): T {
            var found: T? = null
            until(T::class.java.simpleName) {
                val state = flow.state.value
                found = (state.overlay as? T)?.takeIf { !state.isWorking && isRight(it) }
                found != null
            }
            return found!!.also { touch { flow.answer(answer(it)) } }
        }

        suspend fun until(what: String, isSo: () -> Boolean) {
            withTimeoutOrNull(20_000) { while (!isSo()) delay(5) }
                ?: throw AssertionError("$what: ${flow.state.value}, ${account.stage}, card ${viewModel.uiState.value.card?.code}")
        }

        suspend fun chooseTheOnlyOther() {
            until("choice") { flow.state.value.choice != null }
            touch { flow.choose(flow.state.value.choice!!.switchTo!!.id) }
        }

        suspend fun saveKey(): String = on<CloudOverlay.SaveKey> { CloudAnswer.Confirm }.key.canonical

        /** Writes the kit down and types its end. */
        suspend fun saveKit(): String {
            val kit = on<CloudOverlay.ShowKit> { CloudAnswer.Confirm }.kit.code
            on<CloudOverlay.CheckKit> { CloudAnswer.Text(kit.takeLast(9)) }
            return kit
        }

        suspend fun agreeToSync() {
            until("switch") { switcher.state.value is SwitchState.Confirm }
            touch { switcher.confirm() }
            until("sync") { library.sync.status.value.let { it.isActive(SyncProviderKind.SnippetsCloud) && it.state is SyncState.Idle } }
        }

        suspend fun createAccount(): Pair<String, String> {
            tap(CloudAction.SignIn)
            on<CloudOverlay.Choose> { CloudAnswer.CreateAccount }
            return (saveKey() to saveKit()).also { agreeToSync() }
        }

        suspend fun signIn(key: String) {
            tap(CloudAction.SignIn)
            on<CloudOverlay.Choose> { CloudAnswer.UseKey }
            on<CloudOverlay.EnterKey> { CloudAnswer.Text(key) }
        }

        suspend fun letIn(request: String, code: String) {
            tap(CloudAction.PasteInvitation)
            on<CloudOverlay.Paste> { CloudAnswer.Text(request) }
            assertEquals(code, on<CloudOverlay.Approve> { CloudAnswer.Confirm }.approval.confirmationCode)
        }

        suspend fun add(content: String) {
            library.library.create(NewSnippet(name = "Note", content = content)).value()
            library.sync.syncNow().value()
        }

        private fun id(content: String) = library.library.snapshot.value.entries.first { it.snippet.content == content }.snippet.id

        suspend fun edit(from: String, to: String) {
            library.library.update(id(from), SnippetEdit(content = to)).value()
            library.sync.syncNow().value()
        }

        suspend fun delete(content: String) {
            library.library.delete(id(content)).value()
            library.sync.syncNow().value()
        }

        suspend fun switchTo(kind: SyncProviderKind) {
            touch { switcher.request(kind) }
            until("switch") { switcher.state.value is SwitchState.Confirm }
            touch { switcher.confirm() }
            until("sync") { library.sync.status.value.let { it.isActive(kind) && it.state is SyncState.Idle } }
        }

        fun contents() = library.library.snapshot.value.entries.map { it.snippet.content }.sorted()
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(90_000) { block() } }

    @Test
    fun aSecondDeviceIsLetInAndBothShareTheLibrary() = test {
        val first = Hands()
        val (key, _) = first.createAccount()
        first.add("hello")

        val second = Hands()
        second.signIn(key)
        second.on<CloudOverlay.Unlock> { CloudAnswer.UseApprovedDevice }
        val request = second.on<CloudOverlay.Pairing>({ it.invitation != null }) { CloudAnswer.CheckNow }.invitation!!
        first.letIn(request.payload, request.confirmationCode)
        second.agreeToSync()
        assertEquals(listOf("hello"), second.contents())

        second.tap(CloudAction.Disconnect)
        second.on<CloudOverlay.Disconnect> { CloudAnswer.Confirm }
        // Nobody has proven a kit here, and whether the first device still opens the library is not known.
        val question = second.on<CloudOverlay.DisconnectAnyway> { CloudAnswer.Confirm }
        assertEquals(CloudProblem.KIT_NOT_SAVED, question.reason)
        assertFalse(question.hasKit)
        second.until("signed out") { second.account.stage == CloudStage.SIGNED_OUT }
        assertFalse(second.library.sync.status.value.isEnabled)
        assertEquals(listOf("hello"), second.contents())
        assertEquals(1, server.liveSessions())
    }

    /** The server refuses everything the account asks for, and does not say for how long. The kit is saved. */
    @Test
    fun aDeviceLeavesAnAccountThatIsRefused() = test {
        val device = Hands()
        val (key, _) = device.createAccount()
        device.add("hello")
        server.refuseAccount(key)
        device.tap(CloudAction.Disconnect)
        device.on<CloudOverlay.Disconnect> { CloudAnswer.Confirm }
        val question = device.on<CloudOverlay.DisconnectAnyway> { CloudAnswer.Confirm }
        assertTrue(question.isRefused)
        assertFalse(question.isGone)
        device.until("signed out") { device.account.stage == CloudStage.SIGNED_OUT }
        assertEquals(listOf("hello"), device.contents())
        assertEquals(0, server.liveSessions())
    }

    /** This device was let in and may be the last one. Going to another account asks before the key goes. */
    @Test
    fun anotherAccountAsksBeforeTheKeyOfTheLibraryGoes() = test {
        val first = Hands()
        val (key, _) = first.createAccount()
        val second = Hands()
        second.signIn(key)
        second.on<CloudOverlay.Unlock> { CloudAnswer.UseApprovedDevice }
        val request = second.on<CloudOverlay.Pairing>({ it.invitation != null }) { CloudAnswer.CheckNow }.invitation!!
        first.letIn(request.payload, request.confirmationCode)
        second.agreeToSync()
        val library = second.account.library!!.id
        for (answer in listOf(CloudAnswer.Dismiss, CloudAnswer.Confirm)) {
            second.tap(CloudAction.ChangeAccount)
            second.on<CloudOverlay.ChangeAccount> { CloudAnswer.Confirm }
            second.on<CloudOverlay.Choose> { CloudAnswer.CreateAccount }
            val question = second.on<CloudOverlay.DisconnectAnyway> { answer }
            assertTrue(question.isSwitch)
            if (answer == CloudAnswer.Dismiss) {
                second.until("card") { second.viewModel.uiState.value.card?.action == CloudCardAction.SaveFirstKit }
                assertEquals(library, second.account.library?.id)
                assertEquals(CloudStage.READY, second.account.stage)
            }
        }
        second.chooseTheOnlyOther()
        second.on<CloudOverlay.SaveKey> { CloudAnswer.Confirm }
        assertTrue(second.account.library!!.id != library)
    }

    /** Without typing a key: the other device sends the session and the library together. */
    @Test
    fun aRequestForAnotherDeviceSignsInAndOpensTheLibrary() = test {
        val first = Hands()
        first.createAccount()
        first.add("hello")

        val second = Hands()
        second.tap(CloudAction.SignIn)
        second.on<CloudOverlay.Choose>({ it.offersDevice }) { CloudAnswer.UseDevice }
        var request: Pair<String, String>? = null
        second.until("request") {
            val overlay = second.viewModel.uiState.value.flow.overlay as? CloudOverlay.SignInRequest
            request = overlay?.invitation?.let { it.payload to it.confirmationCode }
            request != null
        }
        first.letIn(request!!.first, request!!.second)
        second.agreeToSync()
        assertEquals(listOf("hello"), second.contents())
        second.tap(CloudAction.ShowAccountKey)
        second.on<CloudOverlay.KeyElsewhere> { CloudAnswer.Dismiss }
    }

    /** Every device is gone. What was written down is enough, and the scanner reads it too. */
    @Test
    fun theKeyAndTheKitBringALibraryBack() = test {
        val lost = Hands()
        val (key, kit) = lost.createAccount()
        lost.add("hello")

        val typed = Hands()
        typed.signIn(key)
        typed.on<CloudOverlay.Unlock> { CloudAnswer.EnterCode }
        typed.on<CloudOverlay.EnterKit> { CloudAnswer.Text("A".repeat(kit.count(Char::isLetterOrDigit))) }
        typed.on<CloudOverlay.EnterKit>({ it.failure != null }) { CloudAnswer.Text(kit.lowercase()) }
        typed.agreeToSync()
        assertEquals(listOf("hello"), typed.contents())

        val scanned = Hands()
        scanned.scan = QrScan.Found(kit)
        scanned.signIn(key)
        scanned.on<CloudOverlay.Unlock> { CloudAnswer.Scan }
        scanned.agreeToSync()
        assertEquals(listOf("hello"), scanned.contents())
    }

    /** The key of the library is here only. It is said, sync goes on after a no, and a yes is obeyed. */
    @Test
    fun leavingWithoutASavedKitIsRefusedUntilItIsAgreedTo() = test {
        val only = Hands()
        only.tap(CloudAction.SignIn)
        only.on<CloudOverlay.Choose> { CloudAnswer.CreateAccount }
        only.saveKey()
        only.on<CloudOverlay.ShowKit> { CloudAnswer.Back }
        only.agreeToSync()
        only.relaunch()
        only.until("running again") { only.library.sync.status.value.state is SyncState.Idle }

        only.tap(CloudAction.Disconnect)
        only.on<CloudOverlay.Disconnect> { CloudAnswer.Confirm }
        assertEquals(CloudProblem.KIT_NOT_SAVED, only.on<CloudOverlay.DisconnectAnyway> { CloudAnswer.Dismiss }.reason)
        only.until("card") { only.viewModel.uiState.value.card?.action == CloudCardAction.SaveKit }
        assertEquals(CloudStage.READY, only.account.stage)
        assertTrue(only.library.sync.status.value.isEnabled)

        only.tap(CloudCardAction.SaveKit)
        only.saveKit()
        only.until("saved") { only.account.kit == CloudKitStatus.VERIFIED }
        assertNull(only.viewModel.uiState.value.card)
        only.tap(CloudAction.ReplaceKit)
        only.on<CloudOverlay.ShowKit> { CloudAnswer.Back }
        only.tap(CloudAction.Disconnect)
        only.on<CloudOverlay.Disconnect> { CloudAnswer.Confirm }
        only.on<CloudOverlay.DisconnectAnyway> { CloudAnswer.Confirm }
        only.until("signed out") { only.account.stage == CloudStage.SIGNED_OUT }
        assertEquals(0, server.liveSessions())
        assertEquals(emptyList<String>(), only.device.secrets.names.filter { "key" in it })
    }

    /** The answer to the first upload never came. A new process asks, and finishes what was begun. */
    @Test
    fun aSetupThatWasCutShortGoesOnInTheNextProcess() = test {
        val device = Hands()
        server.loseAnswer("POST key-bootstrap")
        device.tap(CloudAction.SignIn)
        device.on<CloudOverlay.Choose> { CloudAnswer.CreateAccount }
        device.saveKey()
        device.until("unfinished") { device.account.stage == CloudStage.SETUP_UNFINISHED && device.viewModel.uiState.value.card != null }
        device.relaunch()
        device.on<CloudOverlay.Interrupted> { CloudAnswer.Confirm }
        device.saveKit()
        device.agreeToSync()
        device.add("hello")
        assertNull(device.viewModel.uiState.value.card)
    }

    @Test
    fun aSessionTheServerEndedIsSignedInToAgain() = test {
        val device = Hands()
        val (key, _) = device.createAccount()
        server.endSessions(key)
        device.tap(CloudAction.SyncNow)
        device.until("card") { device.viewModel.uiState.value.card?.action == CloudCardAction.ContinueSignIn }
        device.tap(CloudCardAction.ContinueSignIn)
        device.on<CloudOverlay.Choose> { CloudAnswer.UseKey }
        device.on<CloudOverlay.EnterKey> { CloudAnswer.Text(key) }
        device.until("syncing again") { !device.account.isSignInEnded && device.library.sync.status.value.state is SyncState.Idle }
        device.add("hello")
        assertNull(device.viewModel.uiState.value.card)
    }

    // Cloud and Git

    /**
     * One device goes from Cloud to a Git library and back, and then once more. What it did meanwhile
     * and what the others did meet as edits of the same library: nothing is lost, doubled or undone, no
     * deleted snippet comes back, and the service that is not in use hears nothing.
     */
    @Test
    fun aDeviceGoesFromCloudToGitAndBack() = GitFixture().use { fixture ->
        test {
            val here = Hands(CloudDevice(server, git = GitMemory(fixture)))
            val (key, _) = here.createAccount()
            for (content in listOf("kept", "edited here", "edited there", "deleted here", "deleted there")) here.add(content)
            val there = Hands()
            there.signIn(key)
            there.on<CloudOverlay.Unlock> { CloudAnswer.UseApprovedDevice }
            val request = there.on<CloudOverlay.Pairing>({ it.invitation != null }) { CloudAnswer.CheckNow }.invitation!!
            here.letIn(request.payload, request.confirmationCode)
            there.agreeToSync()
            assertEquals(here.contents(), there.contents())

            // To Git.
            val code = here.device.createGitLibrary()
            here.switchTo(SyncProviderKind.Git)
            val before = server.requests
            here.edit("edited here", "edited here, on Git")
            here.delete("deleted here")
            here.add("new on Git")
            there.edit("edited there", "edited there, on Cloud")
            there.delete("deleted there")
            there.add("new on Cloud")
            val asked = server.requests
            here.library.sync.syncNow().value()
            assertEquals("Cloud hears nothing while Git is in use", asked, server.requests)
            assertTrue("the other device is still there", before < asked)
            assertEquals(CloudStage.READY, here.account.stage)

            // A second device of the Git library, which has never been at Cloud.
            val reader = Hands(CloudDevice(server, git = GitMemory(fixture)))
            reader.device.joinGitLibrary(code)
            reader.switchTo(SyncProviderKind.Git)
            assertEquals(here.contents(), reader.contents())

            // The process ends, and Git goes on. Then back to Cloud.
            here.relaunch()
            here.until("Git again") { here.library.sync.status.value.let { it.isActive(SyncProviderKind.Git) && it.state is SyncState.Idle } }
            val pushed = fixture.head()
            here.tap(CloudAction.UseCloud)
            here.agreeToSync()
            val askedGit = fixture.server.requests.size
            here.add("back on Cloud")
            there.library.sync.syncNow().value()
            here.library.sync.syncNow().value()
            val all = listOf("back on Cloud", "edited here, on Git", "edited there, on Cloud", "kept", "new on Cloud", "new on Git")
            assertEquals(all, here.contents())
            assertEquals(all, there.contents())
            assertEquals("Git hears nothing while Cloud is in use", askedGit, fixture.server.requests.size)
            assertEquals(pushed, fixture.head())

            // And once more to the same Git library, without connecting again.
            here.switchTo(SyncProviderKind.Git)
            reader.library.sync.syncNow().value()
            assertEquals(all, here.contents())
            assertEquals(all, reader.contents())
            // Every library is still what it was: another round changes nothing anywhere.
            val head = fixture.head()
            for (device in listOf(here, there, reader)) device.library.sync.syncNow().value()
            assertEquals(head, fixture.head())
            assertEquals(listOf(all, all, all), listOf(here, there, reader).map { it.contents() })
        }
    }

    /** A Git library brings a vault along. Its snippets stay readable here wherever sync goes, and leave this device only sealed. */
    @Test
    fun aSecureSnippetOfTheGitLibrarySurvivesTheWayThroughCloud() = GitFixture().use { fixture ->
        test {
            val here = Hands(CloudDevice(server, git = GitMemory(fixture)))
            val (key, _) = here.createAccount()
            here.add("plain")
            val code = here.device.createGitLibrary()
            here.switchTo(SyncProviderKind.Git)
            here.add("s3cret")
            val id = here.library.library.snapshot.value.entries.first { it.snippet.content == "s3cret" }.snippet.id
            here.library.vault.makeSecure(id).value()
            here.library.sync.syncNow().value()

            here.switchTo(SyncProviderKind.SnippetsCloud)
            here.add("on Cloud")
            assertEquals(emptyList<Any>(), here.library.sync.status.value.heldSnippets)
            assertEquals("two plain ones and a sealed one", 3, server.recordCount(server.libraries(key).single()))
            assertEquals("s3cret", here.library.vault.withBodyOnce(id, BodyPurpose.Copy) { it }.value())

            here.switchTo(SyncProviderKind.Git)
            val reader = Hands(CloudDevice(server, git = GitMemory(fixture)))
            reader.device.joinGitLibrary(code)
            reader.switchTo(SyncProviderKind.Git)
            assertEquals("it is shown without its text", listOf("", "on Cloud", "plain"), reader.contents())
            assertEquals("s3cret", reader.library.vault.withBodyOnce(id, BodyPurpose.Copy) { it }.value())
        }
    }

    // Third review

    private suspend fun joined(here: Hands, key: String): Hands {
        val there = Hands()
        there.signIn(key)
        there.on<CloudOverlay.Unlock> { CloudAnswer.UseApprovedDevice }
        val request = there.on<CloudOverlay.Pairing>({ it.invitation != null }) { CloudAnswer.CheckNow }.invitation!!
        here.letIn(request.payload, request.confirmationCode)
        there.agreeToSync()
        return there
    }

    /** The same snippets change on both sides meanwhile. Both texts stay, and an edit outlives a deletion. */
    @Test
    fun whatBothSidesChangedMeanwhileIsKeptFromBoth() = GitFixture().use { fixture ->
        test {
            val here = Hands(CloudDevice(server, git = GitMemory(fixture)))
            val (key, _) = here.createAccount()
            for (content in listOf("both", "edited here", "edited there", "gone")) here.add(content)
            val there = joined(here, key)
            here.device.createGitLibrary()
            here.switchTo(SyncProviderKind.Git)
            here.edit("both", "both, on Git")
            there.edit("both", "both, on Cloud")
            here.edit("edited here", "edited here, on Git")
            there.delete("edited here")
            here.delete("edited there")
            there.edit("edited there", "edited there, on Cloud")
            here.delete("gone")
            there.delete("gone")
            here.switchTo(SyncProviderKind.SnippetsCloud)
            for (device in listOf(there, here, there, here)) device.library.sync.syncNow().value()
            val all = listOf("both, on Cloud", "both, on Git", "edited here, on Git", "edited there, on Cloud")
            assertEquals(all, here.contents())
            assertEquals(all, there.contents())
        }
    }

    /**
     * Another device at Cloud has no key for it, and never shows its text. Which vault a Cloud library
     * has is not decided (`docs/spec/04-snippets-cloud.md`, open question 12), so it says that it waits,
     * and goes on with everything else.
     */
    @Test
    fun theOtherCloudDeviceWaitsForTheVaultOfTheGitLibraryAndGoesOn() = GitFixture().use { fixture ->
        test {
            val here = Hands(CloudDevice(server, git = GitMemory(fixture)))
            val (key, _) = here.createAccount()
            here.add("plain")
            val there = joined(here, key)
            here.device.createGitLibrary()
            here.switchTo(SyncProviderKind.Git)
            here.add("s3cret")
            val id = here.library.library.snapshot.value.entries.first { it.snippet.content == "s3cret" }.snippet.id
            here.library.vault.makeSecure(id).value()
            here.library.sync.syncNow().value()
            here.switchTo(SyncProviderKind.SnippetsCloud)
            here.add("later")
            there.library.sync.syncNow()
            assertEquals(SyncState.WaitingForVault(VaultWait.CloudVaultUndecided), there.library.sync.status.value.state)
            assertEquals(listOf("later", "plain"), there.contents())
            there.library.library.create(NewSnippet(name = "Note", content = "from there")).value()
            there.library.sync.syncNow()
            here.library.sync.syncNow().value()
            assertEquals(listOf("", "from there", "later", "plain"), here.contents())
        }
    }
}
