package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.DeletionReview
import com.khm.snippets.android.data.HeldSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.VaultWait
import com.khm.snippets.core.sync.app.SyncActionResult
import com.khm.snippets.core.sync.app.SyncCoordinatorStatus
import com.khm.snippets.core.sync.app.SyncProviderId
import com.khm.snippets.core.sync.app.SyncRunState
import com.khm.snippets.core.sync.app.SyncSelection
import com.khm.snippets.core.sync.app.SyncVaultWait
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID
import com.khm.snippets.core.sync.app.SyncStartIssue as CoreStartIssue
import com.khm.snippets.core.state.SyncRecoveryAction as CoreRecoveryAction

class SyncStatesTest {
    private val git = SyncProvider.Git("example.com/me/library", "main")

    private fun core(state: SyncRunState, provider: SyncProviderId? = SyncProviderId.GIT, isEnabled: Boolean = true, wait: SyncVaultWait? = null) =
        SyncCoordinatorStatus(SyncSelection(provider, isEnabled), state, vaultWait = wait)

    private fun shown(state: SyncRunState, provider: SyncProviderId? = SyncProviderId.GIT, wait: SyncVaultWait? = null) =
        SyncStates.statusOf(core(state, provider, wait = wait), SyncConnections(git = git), offersChoice = true).state

    private fun engine(state: SyncEngineState) = SyncRunState.Engine(state)

    @Test
    fun everyEngineStateHasItsScreenState() {
        assertEquals(SyncState.Off, shown(SyncRunState.Off))
        assertEquals(SyncState.Starting, shown(engine(SyncEngineState.Disabled)))
        assertEquals(SyncState.Syncing, shown(engine(SyncEngineState.Syncing)))
        assertEquals(SyncState.Idle(5.0), shown(engine(SyncEngineState.Idle(5.0))))
        assertEquals(SyncState.Offline(9.0), shown(engine(SyncEngineState.Offline(9.0))))
        assertEquals(SyncState.NeedsAuthentication(SyncFailureCode("git_http_401")), shown(engine(SyncEngineState.NeedsAuthentication("git_http_401"))))
        assertEquals(
            SyncState.NeedsAttention(SyncFailureCode("git_push_rejected")),
            shown(engine(SyncEngineState.NeedsAttention(SyncEngineState.NeedsAttention.Cause.BackendRefused("git_push_rejected")))),
        )
    }

    @Test
    fun aWaitSaysWhichVaultIsMissing() {
        val waiting = engine(SyncEngineState.WaitingForVault(1))
        assertEquals(SyncState.WaitingForVault(VaultWait.SecureConflict), shown(waiting, wait = SyncVaultWait.LOCKED))
        assertEquals(SyncState.WaitingForVault(VaultWait.GitVaultNotSetUp), shown(waiting, wait = SyncVaultWait.NO_VAULT))
        assertEquals(SyncState.WaitingForVault(VaultWait.ICloudVaultNotLinked), shown(waiting, SyncProviderId.ICLOUD, SyncVaultWait.NO_VAULT))
        assertEquals(SyncState.WaitingForVault(VaultWait.CloudVaultUndecided), shown(waiting, SyncProviderId.SNIPPETS_CLOUD, SyncVaultWait.NO_VAULT))
    }

    @Test
    fun aStopHasItsNumbersOnlyWhenTheyAreKnown() {
        val counted = HaltDetail.of("mass_deletion", mapOf("live" to "20", "deletions" to "15", "allowed" to "5"))
        assertEquals(
            SyncState.Halted(SyncHaltReason.MassDeletion, DeletionReview(deleting = 15, total = 20, keeps = 5, allowedWithoutConfirmation = 5)),
            shown(engine(SyncEngineState.Halted(HaltReason.MASS_DELETION, counted))),
        )
        for (reason in HaltReason.entries) {
            val state = shown(engine(SyncEngineState.Halted(reason, HaltDetail.of("x")))) as SyncState.Halted
            assertNull(state.deletion)
            assertEquals(reason.name.lowercase(), state.reason.code)
        }
    }

    @Test
    fun aStartThatFailsNamesTheProvidersOwnProblem() {
        fun issue(issue: CoreStartIssue, provider: SyncProviderId) = (shown(SyncRunState.CannotStart(issue), provider) as SyncState.CannotStart).issue
        assertEquals(SyncStartIssue.GitNotConnected, issue(CoreStartIssue.NOT_CONNECTED, SyncProviderId.GIT))
        assertEquals(SyncStartIssue.ICloudNotLinked, issue(CoreStartIssue.NOT_CONNECTED, SyncProviderId.ICLOUD))
        assertEquals(SyncStartIssue.GitKeyRequired, issue(CoreStartIssue.KEY_REQUIRED, SyncProviderId.GIT))
        assertEquals(SyncStartIssue.ICloudKeyRequired, issue(CoreStartIssue.KEY_REQUIRED, SyncProviderId.ICLOUD))
        assertEquals(SyncStartIssue.GitKeyUnverified, issue(CoreStartIssue.KEY_UNREADABLE, SyncProviderId.GIT))
        assertEquals(SyncStartIssue.ICloudKeyUnverified, issue(CoreStartIssue.KEY_UNREADABLE, SyncProviderId.ICLOUD))
        assertEquals(SyncStartIssue.CloudNotConnected, issue(CoreStartIssue.NOT_CONNECTED, SyncProviderId.SNIPPETS_CLOUD))
        assertEquals(SyncStartIssue.CloudSignInRequired, issue(CoreStartIssue.CREDENTIAL_REQUIRED, SyncProviderId.SNIPPETS_CLOUD))
        assertEquals(SyncStartIssue.CloudKeyRequired, issue(CoreStartIssue.KEY_REQUIRED, SyncProviderId.SNIPPETS_CLOUD))
        assertEquals(SyncStartIssue.CloudSignInUnreadable, issue(CoreStartIssue.KEY_UNREADABLE, SyncProviderId.SNIPPETS_CLOUD))
    }

    /** Only an Apple device can restore a library in iCloud, so the action has another name there. */
    @Test
    fun theActionsAreTheOnesOffered() {
        for (action in CoreRecoveryAction.entries) SyncStates.actionOf(action, SyncProviderId.GIT)
        assertEquals(
            SyncRecoveryAction.RestoreCloudFromThisDevice,
            SyncStates.actionOf(CoreRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE, SyncProviderId.GIT),
        )
        assertEquals(SyncRecoveryAction.CheckAgain, SyncStates.actionOf(CoreRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE, SyncProviderId.ICLOUD))
    }

    @Test
    fun theProviderIsTheSelectedOneElseTheConnectedOne() {
        fun provider(id: SyncProviderId?, isEnabled: Boolean, connections: SyncConnections) =
            SyncStates.statusOf(core(SyncRunState.Off, id, isEnabled), connections, offersChoice = true).provider
        assertNull(provider(null, false, SyncConnections()))
        assertEquals(git, provider(null, false, SyncConnections(git = git)))
        assertEquals(git, provider(SyncProviderId.GIT, true, SyncConnections(SyncProvider.ICloud, git)))
        assertEquals("the link is gone", git, provider(SyncProviderId.ICLOUD, false, SyncConnections(git = git)))
        assertEquals("sync is still on with it", SyncProvider.ICloud, provider(SyncProviderId.ICLOUD, true, SyncConnections(git = git)))
        assertEquals(SyncProvider.SnippetsCloud(libraryId = null), provider(SyncProviderId.SNIPPETS_CLOUD, true, SyncConnections(git = git)))
        SyncProviderKind.entries.forEach { assertEquals(it, SyncStates.kindOf(SyncStates.idOf(it))) }
    }

    @Test
    fun whatIsHeldIsNamed() {
        val id = UUID.randomUUID()
        val status = core(engine(SyncEngineState.Idle(1.0))).copy(heldRecords = mapOf(id to SyncHoldReason.RECORD_TOO_LARGE))
        assertEquals(listOf(HeldSnippet(id, SyncHoldReason.RECORD_TOO_LARGE)), SyncStates.statusOf(status, SyncConnections(), false).heldSnippets)
    }

    @Test
    fun aRefusedDestinationSaysWhatItWouldShow() {
        fun refused(failure: SyncTransportFailure?, issue: CoreStartIssue? = null) =
            ((SyncStates.outcomeOf(SyncActionResult.DestinationRefused(issue, failure), true, SyncProviderId.GIT) as Outcome.Failure).error
                as SyncError.DestinationRefused).state
        assertEquals(SyncState.Offline(null), refused(SyncTransportFailure.Unreachable("x")))
        assertEquals(
            SyncState.NeedsAuthentication(SyncFailureCode("git_http_401")),
            refused(SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired("git_http_401"))),
        )
        assertEquals(
            SyncState.NeedsAttention(SyncFailureCode("git_library_replaced")),
            refused(SyncTransportFailure.Rejected(SyncRejection.Permanent("git_library_replaced"))),
        )
        assertEquals(SyncState.CannotStart(SyncStartIssue.GitTokenMissing), refused(null, CoreStartIssue.CREDENTIAL_REQUIRED))
        assertEquals(Outcome.Failure(SyncError.NotEnabled), SyncStates.outcomeOf(SyncActionResult.NotRunning, isEnabled = false))
        assertEquals(Outcome.Failure(SyncError.RoundFailed), SyncStates.outcomeOf(SyncActionResult.NotRunning, isEnabled = true))
    }
}
