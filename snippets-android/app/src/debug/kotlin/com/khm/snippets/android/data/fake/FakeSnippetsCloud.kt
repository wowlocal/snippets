package com.khm.snippets.android.data.fake

import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudAccountKey
import com.khm.snippets.core.cloud.CloudAccountOperations
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudApproval
import com.khm.snippets.core.cloud.CloudInvitation
import com.khm.snippets.core.cloud.CloudKit
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudLibraryChooser
import com.khm.snippets.core.cloud.CloudLibraryOption
import com.khm.snippets.core.cloud.CloudLibraryRole
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudSignIn
import com.khm.snippets.core.cloud.CloudStage
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** [CloudAccountOperations] without a server and without a prompt, for what is about screens. All codes are made up. */
class FakeSnippetsCloud(private val controls: FakeControls = FakeControls()) : CloudAccountOperations {
    private val current = MutableStateFlow(SIGNED_OUT)

    /** Set by [FakeBackends]. */
    var connectionChanged: suspend () -> Unit = {}

    /** The clock that invitations are dated by. */
    var epochSeconds: () -> Long = { System.currentTimeMillis() / 1_000 }

    /** What the next operation fails with; consumed by it. */
    var nextFailure: CloudAccountFailure? = null

    /** What the way to another library costs; asked about once. */
    var nextLoss: CloudAccountFailure? = null
    var offersDevice = true

    /** What a sign-in with a key finds; the first one is this device's unless more than one can be used. */
    var libraries = listOf(LIBRARY)

    /** Another device has let this one in. */
    var isApproved = false
    var approvalKind = CloudApproval.Kind.PAIRING

    /** The user signed out although it was refused. */
    var hasAcceptedLoss = false
        private set

    override val state: StateFlow<CloudAccountState> = current.asStateFlow()

    fun setState(state: CloudAccountState) {
        current.value = state
    }

    private suspend fun <T> operation(work: suspend () -> T): T {
        controls.pause()
        nextFailure?.let {
            nextFailure = null
            throw it
        }
        val before = current.value
        return work().also { if (before.stage != current.value.stage || before.library != current.value.library) connectionChanged() }
    }

    override suspend fun refresh() = operation { }
    override suspend fun cleanUp() = Unit
    override suspend fun offersDeviceSignIn(): Boolean = offersDevice

    override suspend fun createAccount(chooser: CloudLibraryChooser): CloudSignIn = operation {
        askAboutLoss(chooser)
        current.value = ready(kit = CloudKitStatus.NOT_SAVED).copy(hasUnsavedKit = true, isAccountKeyUnsaved = true)
        CloudSignIn(CloudAccountKey.typed(ACCOUNT_KEY), setupFailure = null)
    }

    override suspend fun signIn(typedKey: String, chooser: CloudLibraryChooser, resumesSetup: Boolean): CloudSignIn = operation {
        val key = CloudAccountKey.typed(typedKey) ?: throw CloudAccountFailure(CloudProblem.ACCOUNT_KEY_MALFORMED)
        if (key.canonical != ACCOUNT_KEY) throw CloudAccountFailure(CloudProblem.ACCOUNT_KEY_NOT_ACCEPTED)
        choose(chooser)
        CloudSignIn(newAccountKey = null, setupFailure = null)
    }

    private suspend fun choose(chooser: CloudLibraryChooser) {
        val before = current.value.library
        val library = if (libraries.size == 1 && before == null) {
            libraries.single()
        } else {
            val id = chooser.choose(before, libraries) ?: throw CloudAccountFailure(CloudProblem.CANCELLED)
            libraries.first { it.id == id }
        }
        if (library != before) {
            askAboutLoss(chooser)
            current.value = ready().copy(stage = CloudStage.KEY_REQUIRED, library = library)
        }
    }

    private suspend fun askAboutLoss(chooser: CloudLibraryChooser) {
        val loss = nextLoss ?: return
        nextLoss = null
        if (!chooser.acceptsLoss(loss)) throw loss
    }

    override suspend fun changeLibrary(chooser: CloudLibraryChooser) = operation { choose(chooser) }
    override suspend fun beginDeviceSignIn(): CloudInvitation = operation { invitation(600) }

    override suspend fun awaitDeviceSignIn(chooser: CloudLibraryChooser): CloudSignIn {
        if (!isApproved) awaitCancellation()
        current.value = ready().copy(hasAccountKey = false)
        connectionChanged()
        return CloudSignIn(newAccountKey = null, setupFailure = null)
    }

    override suspend fun cancelDeviceSignIn() = Unit
    override suspend fun resumeSetup() = operation { current.value = ready() }

    override suspend fun beginPairing(): CloudInvitation = operation {
        current.value = current.value.copy(stage = CloudStage.WAITING_FOR_APPROVAL)
        invitation(300)
    }

    override suspend fun checkPairing(): Boolean = operation {
        if (isApproved) current.value = ready()
        isApproved
    }

    override suspend fun cancelPairing() = operation { current.value = current.value.copy(stage = CloudStage.KEY_REQUIRED) }

    override suspend fun prepareApproval(payload: String): CloudApproval = operation {
        if (payload != REQUEST) throw CloudAccountFailure(CloudProblem.PAIRING_MISSING)
        CloudApproval(approvalKind, CONFIRMATION).also { current.value = current.value.copy(approval = it) }
    }

    override suspend fun approve(approval: CloudApproval) = operation { current.value = current.value.copy(approval = null) }
    override suspend fun cancelApproval() = operation { current.value = current.value.copy(approval = null) }

    override suspend fun restore(kitText: String) = operation {
        if (kitText.filter { it.isLetterOrDigit() } != KIT) throw CloudAccountFailure(CloudProblem.KEY_NOT_VERIFIED)
        current.value = ready()
    }

    override suspend fun replaceKit() = operation {
        current.value = current.value.copy(kit = CloudKitStatus.REPLACEMENT_NOT_SAVED, hasUnsavedKit = true)
    }

    override suspend fun revealKit(): CloudKit = operation { CloudKit(KIT.chunked(4).joinToString("-"), "snippets-fake-recovery-kit:$KIT") }

    override suspend fun confirmKit(finalCharacters: String) = operation {
        if (finalCharacters != KIT.takeLast(8)) throw CloudAccountFailure(CloudProblem.KIT_CHECK_MISMATCH)
        current.value = current.value.copy(kit = CloudKitStatus.VERIFIED, hasUnsavedKit = false)
    }

    override suspend fun refreshKitStatus() = Unit
    override suspend fun revealAccountKey(): CloudAccountKey? = operation {
        if (current.value.hasAccountKey) CloudAccountKey.typed(ACCOUNT_KEY) else null
    }

    override suspend fun confirmAccountKey() {
        current.value = current.value.copy(isAccountKeyUnsaved = false)
    }

    override suspend fun checkSignOut() = operation { }
    override suspend fun signOut(acceptsLoss: Boolean) = operation {
        hasAcceptedLoss = acceptsLoss
        current.value = SIGNED_OUT
    }

    override suspend fun resetUnreadable() = operation { current.value = SIGNED_OUT }

    private fun invitation(seconds: Long) = CloudInvitation(REQUEST, CONFIRMATION, epochSeconds() + seconds)

    companion object {
        const val ACCOUNT_KEY = "FAKE0ACC0VNT0KEY0F0R0TESTSFN"
        const val KIT = "FAKEKTFAKEKTFAKEKTFAKEKTFAKEKTFAKEKTFAKEKTFAKEKTFAKE"
        const val CONFIRMATION = "4F7K-2QXM"
        const val REQUEST = "snippets-fake-request:4F7K2QXM"
        const val ACCOUNT_ID = "4F7K-2QXM-9D3H"
        val LIBRARY = CloudLibraryOption(UUID(0, 1), "9QXD-7K2M-4FTR", CloudLibraryRole.OWNER)
        val OTHER_LIBRARY = CloudLibraryOption(UUID(0, 2), "HV3N-P8WC-6YJA", CloudLibraryRole.WRITER)
        val READ_ONLY_LIBRARY = CloudLibraryOption(UUID(0, 3), "B5G2-T6RN-XW4E", CloudLibraryRole.READER)
        val SIGNED_OUT = CloudAccountState(CloudStage.SIGNED_OUT)

        fun ready(kit: CloudKitStatus = CloudKitStatus.NOT_SAVED) =
            CloudAccountState(CloudStage.READY, ACCOUNT_ID, LIBRARY, hasAccountKey = true, kit = kit)
    }
}
