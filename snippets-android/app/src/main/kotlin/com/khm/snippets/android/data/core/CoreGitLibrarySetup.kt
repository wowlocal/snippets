package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.GitRecords
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.core.git.GitConnectionStatus
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRecoveryCode
import com.khm.snippets.core.git.GitRemoteConfigurationException
import com.khm.snippets.core.git.GitRepositoryLocation
import com.khm.snippets.core.git.GitRepositoryVisibility
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSetupOutcome
import com.khm.snippets.core.git.GitSetupStep
import com.khm.snippets.core.git.GitSshHostKeyStore
import com.khm.snippets.core.git.GitSshPresentedHostKey
import com.khm.snippets.core.git.GitSyncSetup
import com.khm.snippets.core.git.OpenSshKeys
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/** Runs a block while no other operation may prompt the owner or use the vault's session. */
fun interface OwnerTurn {
    suspend fun run(block: suspend () -> Unit)
}

/**
 * [GitLibrarySetup] over `GitSyncSetup`, which exists once the library and its vault are open
 * ([open]); every function waits for that.
 *
 * Results pass through without another suspension point: a recovery code must reach the caller.
 *
 * @param ownerTurn Gives an operation that may open the vault its turn among all others that do.
 * @param prompt Knows how the last prompt ended, which `core.vault` reports only as "not confirmed".
 */
class CoreGitLibrarySetup(
    override val allowsLoopback: Boolean,
    private val hostKeys: GitSshHostKeyStore?,
    private val prompt: DeviceVaultAuthenticator,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    records: GitRecords = GitRecords.Intact,
    private val ownerTurn: OwnerTurn = OwnerTurn { it() },
) : GitLibrarySetup, GitRecords by records {
    private val opened = CompletableDeferred<GitSyncSetup>()
    private val currentStep = MutableStateFlow<GitSetupStep?>(null)

    override val step: StateFlow<GitSetupStep?> = currentStep.asStateFlow()

    fun open(setup: GitSyncSetup) {
        if (!opened.complete(setup)) return
        scope.launch { setup.step.collect { currentStep.value = it } }
    }

    override suspend fun inspect(form: GitSetupForm): GitInspection = opened.await().inspect(form)

    override suspend fun repositoryVisibility(form: GitSetupForm): GitRepositoryVisibility = opened.await().repositoryVisibility(form)

    override suspend fun createLibrary(form: GitSetupForm, mode: GitLibraryMode, confirmedPrivate: Boolean): GitRecoveryCode {
        val setup = opened.await()
        return prompting { setup.createLibrary(form, mode, confirmedPrivate).recoveryCode }
    }

    override suspend fun connect(form: GitSetupForm, datasetId: UUID, mode: GitLibraryMode, recoveryCode: CharSequence?) {
        val setup = opened.await()
        prompting { setup.connect(form, datasetId, mode, recoveryCode) }
    }

    override suspend fun needsPlainTextConsent(datasetId: UUID, mode: GitLibraryMode, form: GitSetupForm): Boolean =
        opened.await().needsPlainTextConsent(datasetId, mode, form)

    override suspend fun replacesActiveLibrary(form: GitSetupForm, datasetId: UUID?): Boolean =
        opened.await().replacesActiveLibrary(form, datasetId)

    override suspend fun replaceRecoveryCode(): GitRecoveryCode {
        val setup = opened.await()
        return prompting { setup.replaceRecoveryCode() }
    }

    override suspend fun setUpSecureSnippets(recoveryCode: CharSequence?): GitRecoveryCode? {
        val setup = opened.await()
        return prompting { (setup.setUpSecureSnippets(recoveryCode) as? GitSetupOutcome.Created)?.recoveryCode }
    }

    override suspend fun rotateKeys(): GitRecoveryCode {
        val setup = opened.await()
        return prompting { setup.rotateKeys() }
    }

    override suspend fun disconnect() = opened.await().disconnect()

    override suspend fun status(): GitConnectionStatus? = opened.await().status()

    override suspend fun savedForm(): GitSetupForm? = opened.await().savedForm()

    override suspend fun showsTokenHelp(address: String): Boolean = opened.await().showsTokenHelp(address)

    override suspend fun devicePublicKey(): String? = opened.await().devicePublicKey()

    override fun presentedHostKey(form: GitSetupForm): GitSshPresentedHostKey? =
        if (opened.isCompleted) location(form)?.let { hostKeys?.presentedKey(it.location) } else null

    override suspend fun trustedHostKeyFingerprint(form: GitSetupForm): String? {
        val location = location(form)?.location ?: return null
        return withContext(io) {
            try {
                hostKeys?.trustedKey(location)?.let(OpenSshKeys::fingerprint)
            } catch (_: IOException) {
                null
            }
        }
    }

    override suspend fun trustPresentedHostKey(form: GitSetupForm, fingerprint: String): Boolean =
        opened.await().trustPresentedHostKey(form, fingerprint)

    override suspend fun finish() {
        if (opened.isCompleted) opened.await().finish()
    }

    private fun location(form: GitSetupForm): GitRepositoryLocation.Ssh? = try {
        GitRepositoryLocation.parse(form.repository, allowsLoopback) as? GitRepositoryLocation.Ssh
    } catch (_: GitRemoteConfigurationException) {
        null
    }

    /** Unlocking the vault reports "not confirmed" and no more; whether the user only changed their mind is known here. */
    private suspend fun <T> prompting(operation: suspend () -> T): T = try {
        // Nothing may suspend after the operation: see `GitSyncSetup` on codes and cancelled callers.
        var result: T? = null
        ownerTurn.run { result = operation() }
        @Suppress("UNCHECKED_CAST")
        result as T
    } catch (failure: GitSetupFailure.VaultAuthentication) {
        val cancelled = failure.result == null && prompt.lastResult == AuthResult.Cancelled
        throw if (cancelled) GitSetupFailure.VaultAuthentication(VaultAuthenticationResult.CANCELLED) else failure
    }
}
