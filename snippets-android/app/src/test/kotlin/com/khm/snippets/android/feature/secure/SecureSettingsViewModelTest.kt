package com.khm.snippets.android.feature.secure

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.VaultDetails
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.core.crypto.RecoveryKey
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SecureSettingsViewModelTest {
    @get:Rule val main = MainDispatcherRule()

    private class Harness(val scope: TestScope) {
        val fakes = FakeBackends(scope.backgroundScope, scope.testScheduler.monotonicClock())
        val presenter = RecoveryKeyPresenter()
        val effects = mutableListOf<SecureSettingsEffect>()

        fun viewModel(saved: SavedStateHandle = SavedStateHandle()): SecureSettingsViewModel {
            val viewModel = SecureSettingsViewModel(saved, fakes.vault, fakes.sync, presenter, Overlays(), fakes.diagnostics)
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
            scope.advanceUntilIdle()
            return viewModel
        }

        fun snackbars() = effects.filterIsInstance<SecureSettingsEffect.ShowSnackbar>().map { it.request }
    }

    private val git = SyncStatus(isEnabled = true, provider = SyncProvider.Git("h/p", "main"))

    @Test
    fun theRowsOfEveryVaultState() {
        fun rows(vault: VaultState, sync: SyncStatus = SyncStatus()) = SecureSettingsViewModel.rows(vault, sync)
        rows(VaultState.NoVault).run {
            assertEquals(uiText(R.string.vault_status_none), status)
            assertNull(lockNow)
            assertTrue(!showRestore && !showRemove && !showGitSetup && !showAddRecoveryKey)
        }
        assertTrue(rows(VaultState.NoVault, git).showGitSetup)
        rows(VaultState.Locked(VaultDetails(hasRecoveryKey = false))).run {
            assertEquals(false, lockNow)
            assertTrue(showAddRecoveryKey && showRestore && showRemove && !removeBlockedBySync)
        }
        assertEquals(true, rows(VaultState.Unlocked(deadlineMillis = 1)).lockNow)
        rows(VaultState.Locked(VaultDetails(VaultOwner.GitLibrary, hasRecoveryKey = false)), git).run {
            assertTrue(showGitRecovery && !showAddRecoveryKey && !showRestore && showRemove && removeBlockedBySync)
            assertEquals(uiText(R.string.vault_key_storage_git), keyStorage)
        }
        rows(VaultState.KeyMissing(VaultOwner.Device)).run { assertTrue(showRestore && !showGitSetup) }
        rows(VaultState.KeyMissing(VaultOwner.GitLibrary), git).run { assertTrue(!showRestore && showGitSetup) }
        val iCloud = SyncStatus(isEnabled = true, provider = SyncProvider.ICloud)
        rows(VaultState.NoVault, iCloud).run { assertTrue(showICloudSetup && !showGitSetup && !showRestore) }
        rows(VaultState.KeyMissing(VaultOwner.ICloudLibrary), iCloud).run { assertTrue(showICloudSetup && showRestore) }
        rows(VaultState.Locked(VaultDetails(VaultOwner.ICloudLibrary, hasRecoveryKey = false)), iCloud).run {
            assertTrue(!showAddRecoveryKey && showRestore && !showGitRecovery && showRemove)
            assertEquals(uiText(R.string.vault_key_storage_icloud), keyStorage)
        }
        assertEquals(uiText(R.string.vault_status_no_screen_lock), rows(VaultState.Unavailable(VaultUnavailableCause.NoScreenLock)).status)
        assertTrue(!rows(VaultState.Unavailable(VaultUnavailableCause.Unreadable)).showRemove)
        rows(VaultState.Unavailable(VaultUnavailableCause.NoScreenLock, VaultOwner.GitLibrary), git).run {
            assertEquals(uiText(R.string.vault_key_storage_git), keyStorage)
            assertTrue("its recovery code is in Sync", showGitRecovery && !showRestore && showRemove)
        }
        rows(VaultState.Unavailable(VaultUnavailableCause.NoScreenLock, VaultOwner.ICloudLibrary), iCloud).run {
            assertEquals(uiText(R.string.vault_key_storage_icloud), keyStorage)
            assertTrue(!showGitRecovery && showRestore)
        }
    }

    @Test
    fun addingARecoveryKeyAuthenticatesShowsItOnceAndStoresItOnAcknowledgement() = runTest {
        val h = Harness(this)
        h.fakes.vault.setVault(exists = true, details = VaultDetails(hasRecoveryKey = false))
        val viewModel = h.viewModel()
        viewModel.onAddRecoveryKey()
        advanceUntilIdle()
        assertEquals(listOf<AuthReason>(AuthReason.CreateRecoveryKey), h.fakes.authenticator.requests)
        assertTrue(viewModel.uiState.value.showAddRecoveryKey)
        h.presenter.request.value!!.cancel()
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.showAddRecoveryKey)
        viewModel.onAddRecoveryKey()
        advanceUntilIdle()
        h.presenter.request.value!!.acknowledge()
        advanceUntilIdle()
        assertTrue(!viewModel.uiState.value.showAddRecoveryKey)
        assertEquals(listOf(SnackbarRequest(uiText(R.string.vault_recovery_added))), h.snackbars())
    }

    @Test
    fun aRecoveryKeyLostWithTheProcessIsReported() = runTest {
        val h = Harness(this)
        h.fakes.vault.setVault(exists = true, details = VaultDetails(hasRecoveryKey = false))
        val saved = SavedStateHandle()
        h.viewModel(saved).onAddRecoveryKey()
        advanceUntilIdle()
        val after = h.viewModel(saved)
        assertEquals(uiText(R.string.vault_error_add_lost), (after.uiState.value.dialog as AppDialog.Error).message)
        assertNull(h.viewModel(saved).uiState.value.dialog)
    }

    @Test
    fun aCancelledPromptIsSilent() = runTest {
        val h = Harness(this)
        h.fakes.vault.setVault(exists = true, details = VaultDetails(hasRecoveryKey = false))
        h.fakes.authenticator.answer = AuthResult.Cancelled
        val viewModel = h.viewModel()
        viewModel.onAddRecoveryKey()
        advanceUntilIdle()
        assertTrue(h.effects.isEmpty())
        assertNull(viewModel.uiState.value.dialog)
        assertNull(h.presenter.request.value)
    }

    @Test
    fun restoringKeepsTheTextOnAWrongKeyAndClosesOnTheRightOne() = runTest {
        val h = Harness(this)
        h.fakes.vault.setVault(exists = true, keyOnDevice = false)
        val saved = SavedStateHandle()
        val viewModel = h.viewModel(saved)
        viewModel.onRestore()
        viewModel.onRecoveryKeyPasted("abc-d")
        assertEquals("ABCD", viewModel.recoveryKey)
        viewModel.onSubmitRecoveryKey()
        advanceUntilIdle()
        assertEquals(uiText(R.string.error_recovery_key_length, 27, 4), viewModel.uiState.value.restore!!.error)
        assertEquals("ABCD", viewModel.recoveryKey)
        assertTrue(saved.keys().none { saved.get<Any>(it).toString().contains("ABCD") })
        viewModel.onRecoveryKeyPasted(RecoveryKey.grouped(h.fakes.vault.nextRecoveryKey))
        assertNull(viewModel.uiState.value.restore!!.error)
        viewModel.onSubmitRecoveryKey()
        advanceUntilIdle()
        assertNull(viewModel.uiState.value.restore)
        assertEquals("", viewModel.recoveryKey)
        assertEquals(listOf(SnackbarRequest(uiText(R.string.vault_restored))), h.snackbars())
        assertTrue(h.fakes.vault.state.value is VaultState.Locked)
    }

    @Test
    fun removingDeletesTheSecureEntries() = runTest {
        val h = Harness(this)
        h.fakes.seed(listOf(seed(snippet(1)), seed(snippet(2), secureBody = "s")))
        val viewModel = h.viewModel()
        viewModel.onRemove()
        viewModel.onConfirmRemove()
        advanceUntilIdle()
        assertEquals(VaultState.NoVault, h.fakes.vault.state.value)
        assertEquals(1, h.fakes.library.snapshot.value.entries.size)
        assertEquals(listOf(SnackbarRequest(uiText(R.string.vault_removed))), h.snackbars())
    }
}
