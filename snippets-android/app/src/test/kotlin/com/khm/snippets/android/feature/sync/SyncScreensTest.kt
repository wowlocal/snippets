package com.khm.snippets.android.feature.sync

import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.DeletionReview
import com.khm.snippets.android.data.HeldSnippet
import com.khm.snippets.android.data.LibraryCounts
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeSnippetsCloud
import com.khm.snippets.android.feature.cloud.CloudMaintenance
import com.khm.snippets.android.feature.shared.LibrarySyncUi
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.nav.SettingsSyncICloudRoute
import com.khm.snippets.android.nav.SyncReviewRoute
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.core.icloud.ICloudFailureCode
import com.khm.snippets.core.sync.engine.SyncHoldReason
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The Sync pane, the provider chooser, the switch and the Review screen. */
class SyncScreensTest {
    @get:Rule val main = MainDispatcherRule()

    private val time = FakeTimeFormatter()
    private val git = SyncProvider.Git("github.com/me/library", "main")

    private inner class Harness(val scope: TestScope, val offer: SyncOffer = SyncOffer(hasICloud = false, hasSnippetsCloud = false)) {
        val app = scope.appScope()
        val fakes = FakeBackends(app, scope.testScheduler.monotonicClock(), offer = offer).apply { seed(listOf(seed(snippet(1)), seed(snippet(2)))) }
        val sync = fakes.sync
        val overlays = Overlays()
        val switcher = ProviderSwitcher(sync, fakes.library, overlays, app)
        val effects = mutableListOf<SyncSettingsEffect>()
        val viewModel = SyncSettingsViewModel(
            sync, offer, if (SyncProviderKind.ICloud in offer) fakes.iCloud.state else null, fakes.library, switcher, time, overlays,
            fakes.snippetsCloud.state.takeIf { SyncProviderKind.SnippetsCloud in offer },
        )

        init {
            app.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
            scope.advanceUntilIdle()
        }

        val state get() = viewModel.uiState.value
    }

    private fun halted(reason: SyncHaltReason, action: SyncRecoveryAction?, provider: SyncProvider = git, deletion: DeletionReview? = null) =
        SyncStatus(isEnabled = true, provider = provider, state = SyncState.Halted(reason, deletion), hasFetchedLibrary = true, recoveryAction = action)

    // region The pane

    @Test
    fun aFreshDeviceLeadsToTheGitScreen() = runTest {
        val h = Harness(this)
        assertEquals("Not set up", SourceStrings.resolve(h.state.provider))
        assertEquals("Sync is optional. Everything works on this device without an account.", SourceStrings.resolve(h.state.enabledDetail))
        assertEquals(SyncActionRow.None, h.state.action)
        h.viewModel.onEnabledChange(true)
        h.viewModel.onProvider()
        assertEquals(List(2) { SyncSettingsEffect.Open(SettingsSyncGitRoute) }, h.effects)
        assertFalse(h.state.isEnabled)
    }

    @Test
    fun turningSyncOnAsksFirstAndMovesTheSwitchAfterwards() = runTest {
        val h = Harness(this)
        h.sync.connect(git, enabled = false)
        advanceUntilIdle()
        assertEquals("Git · github.com/me/library", SourceStrings.resolve(h.state.provider))
        h.viewModel.onEnabledChange(true)
        assertEquals(SwitchState.Confirm(git, from = null, snippetCount = 2), h.switcher.state.value)
        assertFalse(h.state.isEnabled)
        h.switcher.confirm()
        advanceUntilIdle()
        assertNull(h.switcher.state.value)
        assertTrue(h.state.isEnabled)
        assertEquals(SyncActionRow.SyncNow, h.state.action)
        h.viewModel.onEnabledChange(false)
        advanceUntilIdle()
        assertEquals("Off. Your snippets stay on this device.", SourceStrings.resolve(h.state.status))
    }

    @Test
    fun aSnippetThatCannotSyncIsNamedAndCanBeOpened() = runTest {
        val h = Harness(this)
        val own = h.fakes.library.snapshot.value.entries.first()
        h.sync.setStatus(
            SyncStatus(
                isEnabled = true, provider = git, state = SyncState.Idle(5.0), hasFetchedLibrary = true,
                heldSnippets = listOf(HeldSnippet(own.id, SyncHoldReason.RECORD_TOO_LARGE), HeldSnippet(UUID(1, 1), SyncHoldReason.CONFLICT_TOO_LARGE)),
            ),
        )
        advanceUntilIdle()
        assertTrue("sync_sentence_held(2)" in SourceStrings.resolve(h.state.status))
        assertEquals(listOf(own.displayName, "A snippet from another device"), h.state.held.map { SourceStrings.resolve(it.name) })
        assertEquals("nothing to open that is not here", listOf(own.id.toString(), null), h.state.held.map { it.snippetId })
        h.viewModel.onHeldSnippet(own.id.toString())
        assertEquals(SyncSettingsEffect.OpenSnippet(own.id.toString()), h.effects.last())
        val row = SyncPresentation.libraryRow(h.sync.status.value, libraryIsEmpty = false, time) as LibrarySyncUi.Quiet
        assertEquals("sync_row_held(2)", SourceStrings.resolve(row.text))
    }

    @Test
    fun aRefusedSwitchSpeaksOfTheProviderThatRefused() = runTest {
        val h = Harness(this)
        val now = SyncStatus(isEnabled = true, provider = git, state = SyncState.Idle(null))
        fun text(error: SyncError) = SourceStrings.resolve(SyncPresentation.switchFailure(error, SyncProvider.ICloud, now, time))
        assertEquals("Cannot reach iCloud.", text(SyncError.DestinationRefused(SyncState.Offline(null))))
        assertTrue("link it again with a new code" in text(SyncError.DestinationRefused(SyncState.CannotStart(SyncStartIssue.ICloudKeyRequired))))
        assertTrue("nothing has changed" in text(SyncError.NotSaved))
        assertEquals("On. Nothing synced yet.", text(SyncError.RoundFailed))
    }

    @Test
    fun aChoiceThatCannotBeReadIsNotJustOff() {
        val status = SyncStatus(isEnabled = false, provider = git, state = SyncState.CannotStart(SyncStartIssue.SelectionUnreadable))
        assertTrue("Choose the provider again" in SourceStrings.resolve(SyncPresentation.sentence(status, FakeTimeFormatter())))
        assertTrue(SyncPresentation.libraryRow(status, libraryIsEmpty = false, FakeTimeFormatter()) is LibrarySyncUi.Card)
    }

    @Test
    fun theActionRowIsTheRecoveryOrSyncNowOrNothing() = runTest {
        val h = Harness(this)
        h.sync.setStatus(halted(SyncHaltReason.MassDeletion, SyncRecoveryAction.ApplyRemoteDeletions))
        advanceUntilIdle()
        assertEquals("Confirm Deletions", SourceStrings.resolve((h.state.action as SyncActionRow.Recovery).title))
        h.viewModel.onAction()
        assertEquals(SyncSettingsEffect.Open(SyncReviewRoute), h.effects.last())
        assertEquals(emptyList<SyncRecoveryAction>(), h.sync.performedRecoveries)

        h.sync.setStatus(halted(SyncHaltReason.CheckpointUnreadable, SyncRecoveryAction.RepairCheckpoint))
        advanceUntilIdle()
        h.viewModel.onAction()
        advanceUntilIdle()
        assertEquals(listOf(SyncRecoveryAction.RepairCheckpoint), h.sync.performedRecoveries)

        h.sync.setStatus(SyncStatus(isEnabled = true, provider = git, state = SyncState.NeedsAttention(SyncFailureCode("git_push_rejected"))))
        advanceUntilIdle()
        assertEquals(SyncActionRow.None, h.state.action)
        assertTrue(h.state.statusNeedsAttention)
    }

    @Test
    fun theEncryptionLineIsTrueForTheProvider() = runTest {
        val h = Harness(this, SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        fun detail(provider: SyncProvider): String {
            h.sync.connect(provider)
            advanceUntilIdle()
            return SourceStrings.resolve(h.state.enabledDetail)
        }
        assertEquals("Encrypted before it is sent to your Git repository.", detail(git))
        assertTrue(detail(git.copy(isPlainText = true)).startsWith("Ordinary snippets are saved as readable Markdown files"))
        assertEquals("Encrypted before it is sent to iCloud.", detail(SyncProvider.ICloud))
    }

    // endregion

    // region The chooser and the switch

    /** Neither a row nor a way to sign out of something the build does not have, whatever is left from another one. */
    @Test
    fun snippetsCloudIsOnlyInABuildThatHasIt() = runTest {
        for (isOffered in listOf(false, true)) {
            val h = Harness(this, SyncOffer(hasICloud = true, hasSnippetsCloud = isOffered))
            h.fakes.snippetsCloud.setState(FakeSnippetsCloud.ready())
            h.viewModel.onEnabledChange(true)
            advanceUntilIdle()
            assertEquals(isOffered, SyncProviderKind.SnippetsCloud in h.state.options!!.map { it.kind })
            assertEquals(CloudMaintenance.SignOut.takeIf { isOffered }, h.state.maintenance)
        }
    }

    @Test
    fun theChooserListsWhatTheBuildOffers() = runTest {
        val h = Harness(this, SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        h.viewModel.onEnabledChange(true)
        advanceUntilIdle()
        assertEquals(listOf(SyncProviderKind.ICloud, SyncProviderKind.Git), h.state.options!!.map { it.kind })
        assertEquals(listOf("The library on your Mac, iPhone or iPad", "Not connected"), h.state.options!!.map { SourceStrings.resolve(it.detail) })
        h.viewModel.onChoose(SyncProviderKind.ICloud)
        advanceUntilIdle()
        assertNull(h.state.options)
        assertEquals(SyncSettingsEffect.Open(SettingsSyncICloudRoute), h.effects.last())

        // Both connected, Git in use: the other one is a switch, this one its screen.
        h.sync.connect(SyncProvider.ICloud, enabled = false)
        h.sync.connect(git)
        h.viewModel.onProvider()
        advanceUntilIdle()
        assertEquals(listOf(false, true), h.state.options!!.map { it.isCurrent })
        h.viewModel.onChoose(SyncProviderKind.ICloud)
        assertEquals(SwitchState.Confirm(SyncProvider.ICloud, from = git, snippetCount = 2), h.switcher.state.value)
        h.switcher.dismiss()
        h.viewModel.onChoose(SyncProviderKind.Git)
        assertEquals(SyncSettingsEffect.Open(SettingsSyncGitRoute), h.effects.last())
    }

    @Test
    fun aSwitchShowsItsPhasesAndCannotBeDismissed() = runTest {
        val h = Harness(this)
        h.sync.connect(git, enabled = false)
        h.fakes.controls.latencyMillis = 100
        h.switcher.request(SyncProviderKind.Git)
        h.switcher.confirm()
        val phases = SyncSwitchPhase.entries.map {
            runCurrent()
            h.overlays.dismissAll()
            runCurrent()
            (h.switcher.state.value as SwitchState.Running).phase.also { advanceTimeBy(100) }
        }
        assertEquals(SyncSwitchPhase.entries, phases)
        advanceUntilIdle()
        assertNull(h.switcher.state.value)
    }

    @Test
    fun aSwitchThatDoesNotEndInSyncSaysSo() = runTest {
        val h = Harness(this)
        h.sync.connect(git, enabled = false)
        h.sync.nextSwitchState = SyncState.NeedsAuthentication(SyncFailureCode("git_http_401"))
        h.switcher.request(SyncProviderKind.Git)
        h.switcher.confirm()
        advanceUntilIdle()
        assertEquals(SwitchState.NeedsAttention(git, SyncError.RoundFailed), h.switcher.state.value)
        h.switcher.dismiss()
        assertNull(h.switcher.state.value)
        // What syncs already is not switched to.
        h.switcher.request(SyncProviderKind.Git)
        assertNull(h.switcher.state.value)
    }

    // endregion

    // region Review

    private fun review(status: SyncStatus) = SyncReviewContent.of(status, LibraryCounts(total = 12, secure = 3), time)

    /** screens-settings-data.md §6: every halt with its heading and its button. */
    @Test
    fun everyHaltHasItsReview() {
        val table = listOf(
            Triple(SyncHaltReason.MassDeletion, SyncRecoveryAction.ApplyRemoteDeletions, "Apply These Deletions?" to "Apply Deletions"),
            Triple(SyncHaltReason.MassDeletion, SyncRecoveryAction.RefreshDeletionReview, "Refresh Deletion Details" to "Refresh Deletion Details"),
            Triple(SyncHaltReason.AccountChanged, SyncRecoveryAction.UseCurrentAccount, "Use the Current Cloud Account?" to "Use This Account"),
            Triple(SyncHaltReason.CheckpointUnreadable, SyncRecoveryAction.RepairCheckpoint, "Repair Sync" to "Repair Sync"),
            Triple(
                SyncHaltReason.RemoteDataReset, SyncRecoveryAction.RestoreCloudFromThisDevice,
                "Restore Cloud from This Device?" to "Restore from This Device",
            ),
            Triple(SyncHaltReason.BackendRefused, SyncRecoveryAction.RetrySync, "Try Again" to "Try Again"),
            Triple(SyncHaltReason.LocalLibraryQuarantined, SyncRecoveryAction.CheckAgain, "Check Again" to "Check Again"),
            Triple(SyncHaltReason.LocalLibraryMissing, SyncRecoveryAction.CheckAgain, "Check Again" to "Check Again"),
            Triple(SyncHaltReason.VaultUnreadable, SyncRecoveryAction.CheckAgain, "Check Again" to "Check Again"),
            Triple(SyncHaltReason.ManifestIntegrityFailed, SyncRecoveryAction.CheckAgain, "Check Again" to "Check Again"),
            Triple(SyncHaltReason.SchemaTooNew, null, "Update Snippets" to null),
            Triple(SyncHaltReason.MassDeletion, SyncRecoveryAction.ReclaimRecovery, "Take Over Interrupted Recovery?" to "Take Over"),
        )
        assertEquals("every reason is here", SyncHaltReason.entries.toSet(), table.map { it.first }.toSet())
        assertEquals("every action is here", SyncRecoveryAction.entries.toSet(), table.mapNotNull { it.second }.toSet())
        for ((reason, action, words) in table) {
            val review = review(halted(reason, action))!!
            assertEquals(words.first, SourceStrings.resolve(review.heading))
            assertEquals(words.second, review.confirm?.let(SourceStrings::resolve))
            assertEquals("Sync Stopped", SourceStrings.resolve(review.title))
            assertEquals(reason.code, review.code)
            assertEquals(action != null, review.explanation != null)
            assertTrue(SourceStrings.resolve(review.happened).startsWith("Stopped because "))
            assertEquals("review_on_device(12, 3)", SourceStrings.resolve(review.onDevice))
            assertEquals(action == SyncRecoveryAction.ApplyRemoteDeletions, review.isDestructive)
        }
    }

    @Test
    fun aLibraryGoneFromICloudIsNeverRestoredFromHere() {
        val status = halted(SyncHaltReason.RemoteDataReset, SyncRecoveryAction.CheckAgain, SyncProvider.ICloud)
        val review = review(status)!!
        assertEquals("The Library in iCloud Is Gone", SourceStrings.resolve(review.heading))
        assertEquals(
            "Restore it from the Apple device with the most complete library. Then choose Check Again here.",
            SourceStrings.resolve(review.explanation!!),
        )
        assertFalse(SourceStrings.resolve(review.happened).contains("Choose Restore"))
    }

    @Test
    fun aReviewClosesWhenItsActionWorkedAndStaysWhenNot() = runTest {
        val h = Harness(this)
        h.sync.setStatus(halted(SyncHaltReason.AccountChanged, SyncRecoveryAction.UseCurrentAccount))
        val viewModel = SyncReviewViewModel(h.sync, h.fakes.library, time, h.overlays)
        var closes = 0
        h.app.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.closes.collect { closes += 1 } }
        h.fakes.controls.latencyMillis = 1_000
        h.sync.failNextRecovery = true
        viewModel.onConfirm()
        runCurrent()
        assertTrue(viewModel.uiState.value.isRunning)
        viewModel.onDismiss()
        assertEquals("a running action is not left", 0, closes)
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.hasFailed)
        assertEquals(0, closes)
        viewModel.onConfirm()
        advanceUntilIdle()
        assertTrue(closes > 0)
        assertEquals(List(2) { SyncRecoveryAction.UseCurrentAccount }, h.sync.performedRecoveries)
    }

    @Test
    fun aReviewClosesWhenSyncHealsByItself() = runTest {
        val h = Harness(this)
        h.sync.setStatus(halted(SyncHaltReason.MassDeletion, SyncRecoveryAction.ApplyRemoteDeletions))
        val viewModel = SyncReviewViewModel(h.sync, h.fakes.library, time, h.overlays)
        var closes = 0
        h.app.launch(UnconfinedTestDispatcher(testScheduler)) { viewModel.closes.collect { closes += 1 } }
        advanceUntilIdle()
        assertEquals(0, closes)
        h.sync.connect(git)
        advanceUntilIdle()
        assertTrue(closes > 0)
    }

    // endregion

    // region iCloud words

    @Test
    fun theICloudCodesHaveTheirOwnWords() {
        fun on(state: SyncState) = SyncStatus(isEnabled = true, provider = SyncProvider.ICloud, state = state, hasFetchedLibrary = true)
        fun sentence(state: SyncState) = SourceStrings.resolve(SyncPresentation.sentence(on(state), time))
        assertEquals(
            "iCloud needs attention: Apple ended your sign-in. Your changes are kept on this device until you sign in again.",
            sentence(SyncState.NeedsAuthentication(SyncFailureCode(ICloudFailureCode.SIGN_IN))),
        )
        assertTrue(sentence(SyncState.NeedsAttention(SyncFailureCode(ICloudFailureCode.BLOCKED))).startsWith("iCloud needs attention: This Apple Account"))
        for (code in listOf(ICloudFailureCode.KEY_CHANGED, ICloudFailureCode.UNKNOWN_RECORD, ICloudFailureCode.APP_TOKEN, "quota_exceeded", "record_too_large")) {
            assertFalse(code, sentence(SyncState.NeedsAttention(SyncFailureCode(code))).contains("cloud service"))
        }
        // An ended sign-in is a quiet row, never a card (D48).
        val row = SyncPresentation.libraryRow(on(SyncState.NeedsAuthentication(SyncFailureCode(ICloudFailureCode.SIGN_IN))), false, time)
        assertEquals("Sign in to iCloud again", SourceStrings.resolve((row as LibrarySyncUi.Quiet).text))
    }

    @Test
    fun gitWordsFollowWhatTheBuildOffers() {
        val status = SyncStatus(isEnabled = true, provider = git, state = SyncState.NeedsAttention(SyncFailureCode("git_configuration_required")))
        fun text(status: SyncStatus) = SourceStrings.resolve(SyncPresentation.sentence(status, time))
        assertTrue(text(status).endsWith("or turn off sync."))
        assertTrue(text(status.copy(offersChoice = true)).endsWith("or choose another provider."))
        assertNotNull(SyncPresentation.libraryRow(status, false, time) as LibrarySyncUi.Card)
    }

    // endregion
}
