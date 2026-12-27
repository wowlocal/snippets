package com.khm.snippets.android.feature.cloud

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.ShareSheet
import com.khm.snippets.android.testing.CloudDevice
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.cloud.testing.CloudTestServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Second review: the screens when the user taps twice, leaves in the middle, or the process ends between two steps. */
@OptIn(ExperimentalCoroutinesApi::class)
class CloudInterruptionReviewTest {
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

    private inner class Hands(var device: CloudDevice = CloudDevice(server)) {
        val overlays = Overlays()
        val saved = SavedStateHandle()
        lateinit var switcher: ProviderSwitcher
        private lateinit var flow: CloudFlow
        lateinit var viewModel: CloudViewModel
        val account get() = device.account.state.value
        val overlay get() = flow.state.value.overlay

        init {
            hands += this
            show()
        }

        private fun show() {
            val library = device.library
            switcher = ProviderSwitcher(library.sync, library.library, overlays, library.scope)
            flow = CloudFlow(device.account, library.sync, switcher, { QrScan.Unavailable }, overlays, library.scope, device.prompt::lastResult)
            val sheet = object : ShareSheet {
                override fun shareText(text: String, title: String?) = Unit
                override fun shareDocument(uri: String, mimeType: String) = Unit
            }
            viewModel = CloudViewModel(
                saved, device.account, flow, library.sync, library.library, FakeTimeFormatter(),
                ClipboardService(FakeClipboard(), library.clock, library.scope, RecordingScheduler()), sheet,
            )
        }

        fun relaunch() {
            device = device.relaunch()
            show()
        }

        suspend fun tap(action: CloudAction, times: Int = 1) {
            until("$action") { action in viewModel.uiState.value.actions && !flow.state.value.isWorking }
            touch { repeat(times) { viewModel.onAction(action) } }
        }

        suspend fun touch(work: () -> Unit) = device.library.scope.async { work() }.await()

        suspend inline fun <reified T : CloudOverlay> on(times: Int = 1, crossinline isRight: (T) -> Boolean = { true }, noinline answer: (T) -> CloudAnswer?): T {
            var found: T? = null
            until(T::class.java.simpleName) {
                val state = flow.state.value
                found = (state.overlay as? T)?.takeIf { !state.isWorking && isRight(it) }
                found != null
            }
            answer(found!!)?.let { touch { repeat(times) { _ -> flow.answer(it) } } }
            return found!!
        }

        suspend fun until(what: String, isSo: () -> Boolean) {
            withTimeoutOrNull(15_000) { while (!isSo()) delay(5) }
                ?: throw AssertionError("$what: ${flow.state.value}, ${account.stage}, card ${viewModel.uiState.value.card?.code}")
        }

        suspend fun agreeToSync() {
            until("switch") { switcher.state.value is SwitchState.Confirm }
            touch { switcher.confirm() }
            until("sync") { device.library.sync.status.value.let { it.isActive(SyncProviderKind.SnippetsCloud) && it.state is SyncState.Idle } }
        }

        suspend fun newAccount(times: Int = 1): String {
            tap(CloudAction.SignIn, times)
            on<CloudOverlay.Choose>(times) { CloudAnswer.CreateAccount }
            return on<CloudOverlay.SaveKey> { CloudAnswer.Confirm }.key.canonical
        }

        suspend fun saveKit(): String {
            val kit = on<CloudOverlay.ShowKit> { CloudAnswer.Confirm }.kit.code
            on<CloudOverlay.CheckKit> { CloudAnswer.Text(kit.takeLast(9)) }
            return kit
        }

        suspend fun createAccount() = newAccount().also {
            saveKit()
            agreeToSync()
        }

        suspend fun signIn(key: String) {
            tap(CloudAction.SignIn)
            on<CloudOverlay.Choose> { CloudAnswer.UseKey }
            on<CloudOverlay.EnterKey> { CloudAnswer.Text(key) }
        }

        suspend fun letIn(request: String) {
            tap(CloudAction.PasteInvitation)
            on<CloudOverlay.Paste> { CloudAnswer.Text(request) }
            on<CloudOverlay.Approve> { CloudAnswer.Confirm }
            until("approved") { overlay == null && !flow.state.value.isWorking }
        }
    }

    private fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(90_000) { block() } }

    @Test
    fun twoTapsMakeOneAccount() = test {
        val device = Hands()
        device.newAccount(times = 2)
        device.saveKit()
        device.agreeToSync()
        assertEquals(1, server.count("POST accounts"))
        assertEquals(1, server.liveSessions())
        assertEquals("nothing but that the screen was opened", setOf("cloud.opened"), device.saved.keys())
    }

    /** The round's request is given up, the round ends, and only then the session and the key go. */
    @Test
    fun disconnectingEndsTheRoundThatRuns() = test {
        val device = Hands()
        device.createAccount()
        server.hold("POST batch").use { held ->
            val adding = launch(Dispatchers.Default) {
                device.device.library.library.create(NewSnippet(name = "Note", content = "hello")).value()
                device.device.library.sync.syncNow()
            }
            assertTrue(held.reached.await(10, TimeUnit.SECONDS))
            device.tap(CloudAction.Disconnect)
            device.on<CloudOverlay.Disconnect>(times = 2) { CloudAnswer.Confirm }
            device.until("signed out") { device.account.stage == CloudStage.SIGNED_OUT }
            adding.join()
        }
        // The server counts the request it held when it lets go of it.
        device.until("counted") { server.count("POST batch") == 1 }
        val requests = server.requests
        assertFalse(device.device.library.sync.status.value.isEnabled)
        assertEquals(0, server.liveSessions())
        assertEquals(1, server.count("POST revoke"))
        assertEquals(listOf("hello"), device.device.library.library.snapshot.value.entries.map { it.snippet.content })
        delay(300)
        assertEquals("nothing is asked after the end", requests, server.requests)
    }

    @Test
    fun theProcessEndsWhileTheKitIsChecked() = test {
        val device = Hands()
        device.newAccount()
        val kit = device.on<CloudOverlay.ShowKit> { CloudAnswer.Confirm }.kit.code
        device.on<CloudOverlay.CheckKit> { null }
        device.relaunch()
        device.tap(CloudAction.SaveKit)
        assertEquals(kit, device.saveKit())
        device.until("saved") { device.account.kit == CloudKitStatus.VERIFIED }
    }

    /** The other device answers while this one is not running. */
    @Test
    fun theProcessEndsWhileAnotherDeviceIsAsked() = test {
        val first = Hands()
        val key = first.createAccount()
        val second = Hands()
        second.signIn(key)
        second.on<CloudOverlay.Unlock> { CloudAnswer.UseApprovedDevice }
        val request = second.on<CloudOverlay.Pairing>(isRight = { it.invitation != null }) { null }.invitation!!
        second.relaunch()
        first.letIn(request.payload)
        second.tap(CloudAction.ReturnToApproval)
        second.agreeToSync()
        assertEquals(CloudStage.READY, second.account.stage)
    }

    @Test
    fun theProcessEndsWhileASignInIsAskedFor() = test {
        val first = Hands()
        first.createAccount()
        val second = Hands()
        suspend fun ask(): String {
            second.tap(CloudAction.SignIn)
            second.on<CloudOverlay.Choose>(isRight = { it.offersDevice }) { CloudAnswer.UseDevice }
            return second.on<CloudOverlay.SignInRequest>(isRight = { it.invitation != null }) { null }.invitation!!.payload
        }
        val request = ask()
        second.relaunch()
        first.letIn(request)
        second.tap(CloudAction.SignIn)
        second.on<CloudOverlay.Choose>(isRight = { it.offersDevice }) { CloudAnswer.UseDevice }
        second.agreeToSync()
        assertEquals(CloudStage.READY, second.account.stage)
        assertEquals(2, server.liveSessions())
    }

    /** `Save Later` means the same on both steps of the kit: the new library is used for sync all the same. */
    @Test
    fun saveLaterAtTheCheckGoesOnToSync() = test {
        val device = Hands()
        device.newAccount()
        device.on<CloudOverlay.ShowKit> { CloudAnswer.Confirm }
        // What the button of CheckKit sends.
        device.on<CloudOverlay.CheckKit> { CloudAnswer.Dismiss }
        device.agreeToSync()
    }

    /** The library was deleted, or this account was taken out of it. The kit can never be confirmed again. */
    @Test
    fun aLibraryThatIsGoneCanBeLeft() = test {
        val device = Hands()
        device.createAccount()
        device.until("saved") { device.account.kit == CloudKitStatus.VERIFIED }
        server.refuse("GET recovery-envelope", 404, "not_found", times = 20)
        device.tap(CloudAction.Disconnect)
        device.on<CloudOverlay.Disconnect> { CloudAnswer.Confirm }
        device.on<CloudOverlay.DisconnectAnyway> { CloudAnswer.Confirm }
        device.until("signed out") { device.account.stage == CloudStage.SIGNED_OUT }
    }
}
