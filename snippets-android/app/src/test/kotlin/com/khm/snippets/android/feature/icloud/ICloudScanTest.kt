package com.khm.snippets.android.feature.icloud

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinkStep
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeICloudLinking
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.QrScan
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** `Scan QR Code` on the code screen, with a scanner that a test plays. */
class ICloudScanTest {
    @get:Rule val main = MainDispatcherRule()

    /** Opens, and says what became of it when the test says so, or never. */
    private class ScriptedScanner : QrScanner {
        val scans = mutableListOf<CompletableDeferred<QrScan>>()
        var isInstant: QrScan? = null
        override suspend fun scan(): QrScan {
            isInstant?.let { return it }
            return CompletableDeferred<QrScan>().also(scans::add).await()
        }
    }

    private class Harness(private val scope: TestScope, hasScanner: Boolean = true) {
        private val app = scope.appScope()
        private val clock = scope.testScheduler.monotonicClock()
        val fakes = FakeBackends(app, clock, offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        val linking = fakes.iCloud
        val submitted = mutableListOf<String>()
        private val counting = object : ICloudLinking by linking {
            override suspend fun link(code: String, movesVault: Boolean, onStep: (ICloudLinkStep) -> Unit): Outcome<Unit, ICloudError> {
                submitted += code
                return linking.link(code, movesVault, onStep)
            }
        }
        val overlays = Overlays()
        private val switcher = ProviderSwitcher(fakes.sync, fakes.library, overlays, app)
        val scanner = ScriptedScanner()
        val flow = ICloudFlow(counting, fakes.sync, switcher, overlays, clock, scanner.takeIf { hasScanner }, app)

        fun viewModel(saved: SavedStateHandle) = ICloudViewModel(
            saved, counting, flow, fakes.sync, switcher, FakeTimeFormatter(), ClipboardService(FakeClipboard(), clock, app, RecordingScheduler()),
        )

        fun settle() = scope.advanceTimeBy(2_500)

        fun openCode() {
            linking.setState(ICloudState.NotLinked(isSignedIn = true))
            flow.resume()
            settle()
            assertEquals(ICloudDecision.LinkCode(), decision)
        }

        fun scan(): CompletableDeferred<QrScan> {
            answer(ICloudAnswer.Scan)
            return scanner.scans.last()
        }

        fun end(scan: CompletableDeferred<QrScan>, with: QrScan) {
            scan.complete(with)
            settle()
        }

        fun answer(answer: ICloudAnswer) {
            flow.answer(answer)
            settle()
        }

        val decision get() = flow.state.value.decision
        val isLinked get() = linking.state.value is ICloudState.Linked
    }

    private val address = "snippets://icloud-link?code=${FakeICloudLinking.CODE}"
    private val symbols = FakeICloudLinking.CODE.replace("-", "")

    @Test
    fun aScannedLinkCodeLinksWithoutAnotherTapAndOnce() = runTest {
        val h = Harness(this)
        h.openCode()
        h.fakes.controls.latencyMillis = 500
        val scan = h.scan()
        scan.complete(QrScan.Found(address))
        advanceTimeBy(100)
        assertEquals("the field shows what is being checked", symbols, h.flow.code)
        assertTrue((h.decision as ICloudDecision.LinkCode).isChecking)
        h.flow.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        h.flow.answer(ICloudAnswer.Scan)
        h.settle()
        assertEquals(listOf(FakeICloudLinking.CODE), h.submitted)
        assertEquals("no second scanner", 1, h.scanner.scans.size)
        assertTrue(h.isLinked)
        assertNull(h.decision)
        assertEquals("nothing of the code stays", "", h.flow.code)
    }

    @Test
    fun aScannerThatAnswersAtOnceIsHeard() = runTest {
        val h = Harness(this)
        h.openCode()
        h.scanner.isInstant = QrScan.Found(address)
        h.answer(ICloudAnswer.Scan)
        assertEquals(listOf(FakeICloudLinking.CODE), h.submitted)
        assertTrue(h.isLinked)
    }

    @Test
    fun anythingElseIsAnErrorAtTheFieldAndLinksNothing() = runTest {
        val h = Harness(this)
        h.openCode()
        h.flow.onCodeChange("7k2m")
        val typo = address.dropLast(1) + if (address.last() == '0') '1' else '0'
        val others = listOf("https://example.com", FakeICloudLinking.CODE, "snippets://share?code=${FakeICloudLinking.CODE}", typo, "")
        others.forEachIndexed { index, text ->
            h.end(h.scan(), QrScan.Found(text))
            assertEquals(ICloudDecision.LinkCode(ICloudError.ScannedSomethingElse, refusals = index + 1), h.decision)
        }
        assertEquals(emptyList<String>(), h.submitted)
        assertEquals("what was typed is still there", "7K2M", h.flow.code)
        h.end(h.scan(), QrScan.Found(address))
        assertTrue("and the right one still works", h.isLinked)
    }

    @Test
    fun aCancelledScanIsSilent() = runTest {
        val h = Harness(this)
        h.openCode()
        h.flow.onCodeChange("7K2M")
        h.end(h.scan(), QrScan.Cancelled)
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        assertEquals("7K2M", h.flow.code)
        assertEquals(emptyList<String>(), h.submitted)
        assertNull(h.flow.state.value.outcome)
    }

    @Test
    fun withoutAScannerOnTheDeviceTheCodeIsTyped() = runTest {
        val h = Harness(this)
        h.openCode()
        h.end(h.scan(), QrScan.Downloading)
        assertEquals(ICloudDecision.LinkCode(ICloudError.ScannerDownloading, refusals = 1), h.decision)
        h.end(h.scan(), QrScan.Unavailable)
        assertEquals(ICloudDecision.LinkCode(ICloudError.ScannerUnavailable, refusals = 2), h.decision)
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertTrue(h.isLinked)
    }

    /** The code is right in form, and it is not the one the Apple device shows. */
    @Test
    fun aRefusedScanLeavesTheCodeInTheField() = runTest {
        val h = Harness(this)
        h.openCode()
        h.linking.nextLinkError = ICloudError.CodeExpired
        h.end(h.scan(), QrScan.Found(address))
        assertEquals(ICloudDecision.LinkCode(ICloudError.CodeExpired, refusals = 1), h.decision)
        assertEquals(symbols, h.flow.code)
        assertFalse(h.isLinked)
    }

    @Test
    fun twoTapsOpenOneScanner() = runTest {
        val h = Harness(this)
        h.openCode()
        h.flow.answer(ICloudAnswer.Scan)
        h.flow.answer(ICloudAnswer.Scan)
        advanceTimeBy(300)
        h.flow.answer(ICloudAnswer.Scan)
        advanceTimeBy(300)
        assertEquals(1, h.scanner.scans.size)
        h.end(h.scanner.scans.single(), QrScan.Found(address))
        assertEquals(1, h.submitted.size)
    }

    /** Left through the app's icon, the scanner never says anything again. The screen can still be used, and the button too. */
    @Test
    fun aScannerThatNeverAnswersBlocksNothing() = runTest {
        val h = Harness(this)
        h.openCode()
        val lost = h.scan()
        val second = h.scan()
        assertEquals(2, h.scanner.scans.size)
        h.end(lost, QrScan.Found("https://example.com"))
        assertEquals("the first one is over", ICloudDecision.LinkCode(), h.decision)
        h.answer(ICloudAnswer.Dismiss)
        assertNull(h.decision)
        h.end(second, QrScan.Found(address))
        assertEquals("closed is closed", emptyList<String>(), h.submitted)
        assertFalse(h.isLinked)
    }

    /** What was begun with a scan goes on to its next question, which a late tap on the code screen does not answer. */
    @Test
    fun aLateTapOnTheCodeScreenDoesNotAnswerTheNextQuestion() = runTest {
        val h = Harness(this)
        h.linking.secureToMove = 2
        h.openCode()
        h.end(h.scan(), QrScan.Found(address))
        assertEquals(ICloudDecision.MoveVault(2), h.decision)
        h.answer(ICloudAnswer.Scan)
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertEquals(ICloudDecision.MoveVault(2), h.decision)
        assertEquals(1, h.scanner.scans.size)
        h.answer(ICloudAnswer.Confirm)
        assertTrue(h.isLinked)
    }

    /** Another app's link closes the screen while the scanner is open. What the scanner finds then is not used. */
    @Test
    fun contentFromOutsideEndsTheScan() = runTest {
        val h = Harness(this)
        h.openCode()
        val scan = h.scan()
        h.overlays.dismissAll()
        h.settle()
        assertNull(h.decision)
        h.end(scan, QrScan.Found(address))
        assertEquals(emptyList<String>(), h.submitted)
    }

    @Test
    fun anActivityMadeAgainDuringTheScanLosesNothingAndSavesNothing() = runTest {
        val h = Harness(this)
        h.openCode()
        val saved = SavedStateHandle()
        val before = h.viewModel(saved)
        before.onCodeChange("7k2m-9q")
        val scan = h.scan()
        // The process lives on; the screen and its view model are new.
        val after = h.viewModel(saved)
        h.settle()
        assertEquals("7K2M9Q", after.code)
        assertEquals(ICloudDecision.LinkCode(), after.uiState.value.flow.decision)
        assertEquals("no second scanner", 1, h.scanner.scans.size)
        h.end(scan, QrScan.Found(address))
        assertEquals(listOf(FakeICloudLinking.CODE), h.submitted)
        assertTrue(after.uiState.value.linked != null)
        for (key in saved.keys()) assertFalse(key, "7K2M" in saved.get<Any>(key).toString())
    }

    @Test
    fun nothingThatIsPrintedHoldsTheCode() = runTest {
        val h = Harness(this)
        h.openCode()
        h.flow.onCodeChange(FakeICloudLinking.CODE)
        for (text in listOf(QrScan.Found(address), ICloudAnswer.Code(FakeICloudLinking.CODE), h.flow.state.value, h.decision, h.flow)) {
            assertFalse("7K2M" in text.toString())
        }
    }

    @Test
    fun aBuildWithoutAScannerOffersNone() = runTest {
        val h = Harness(this, hasScanner = false)
        assertFalse(h.flow.canScan)
        h.openCode()
        h.answer(ICloudAnswer.Scan)
        assertEquals(ICloudDecision.LinkCode(), h.decision)
        h.answer(ICloudAnswer.Code(FakeICloudLinking.CODE))
        assertTrue(h.isLinked)
    }
}
