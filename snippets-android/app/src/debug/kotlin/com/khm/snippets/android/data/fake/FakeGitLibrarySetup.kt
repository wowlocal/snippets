package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.GitLibrarySetup
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.core.git.GitConnectionStatus
import com.khm.snippets.core.git.GitCoordinates
import com.khm.snippets.core.git.GitHostGuide
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitRecoveryCode
import com.khm.snippets.core.git.GitRepositoryLocation
import com.khm.snippets.core.git.GitRepositoryVisibility
import com.khm.snippets.core.git.GitSecureSnippetsStatus
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSetupStep
import com.khm.snippets.core.git.GitSshHost
import com.khm.snippets.core.git.GitSshPresentedHostKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/** The functions of [GitLibrarySetup] a test can fail or hold up. */
enum class GitCall { Inspect, Visibility, Create, Connect, NewCode, SecureSetup, Rotate, Disconnect, PublicKey, Status }

/**
 * [GitLibrarySetup] without a repository: one branch per name whose content a test sets, and
 * failures on demand. For tests about the screens; `LiveGitTest` has the real one against a real
 * `git http-backend`.
 */
class FakeGitLibrarySetup(private val controls: FakeControls = FakeControls()) : GitLibrarySetup {
    sealed interface Branch {
        data object Empty : Branch
        data object Foreign : Branch

        /** @param code Opens it. @param keyHere This device holds the key already. */
        data class Library(
            val code: String = CODE,
            val mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
            val datasetId: UUID = DATASET,
            val keyHere: Boolean = false,
            val hasEnvelope: Boolean = true,
        ) : Branch
    }

    /** What the branches hold; a name that is not here is empty. */
    val branches = HashMap<String, Branch>()
    var visibility = GitRepositoryVisibility.PRIVATE
    var secureSnippets = GitSecureSnippetsStatus.READY
    var needsReconnect = false
    var hasKey = true
    var hasCredential = true

    /** The next code handed out. */
    var nextCode = CODE
    var saved: GitCoordinates? = null

    /** Asked for by [status]; the app's sync controller. */
    var sync: SyncController? = null

    /** An SSH host whose key is not trusted yet; trusting it clears this. */
    var hostKey: GitSshPresentedHostKey? = null
    var trustedFingerprint: String? = null
    var publicKey: String? = "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBExampleExampleExampleExample9f3Q= snippets-android"

    override var isConnectionLost = false
    override var areHostKeysLost = false

    private val failures = HashMap<GitCall, ArrayDeque<GitSetupFailure>>()

    /** Runs at the start of a call, for example to hold it. */
    var before: suspend (GitCall) -> Unit = {}
    val calls = ArrayList<GitCall>()
    val forms = ArrayList<GitSetupForm>()
    private val currentStep = MutableStateFlow<GitSetupStep?>(null)

    override val step: StateFlow<GitSetupStep?> = currentStep.asStateFlow()
    override val allowsLoopback: Boolean get() = false

    /** The next [call] fails with [failure]; several wait their turn. */
    fun fail(call: GitCall, vararg failure: GitSetupFailure) {
        failures.getOrPut(call) { ArrayDeque() } += failure
    }

    private suspend fun <T> call(call: GitCall, form: GitSetupForm? = null, step: GitSetupStep? = null, result: () -> T): T {
        calls += call
        if (form != null) forms += form
        currentStep.value = step
        try {
            before(call)
            controls.pause()
            failures[call]?.removeFirstOrNull()?.let { throw it }
            return result()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } finally {
            currentStep.value = null
        }
    }

    override suspend fun inspect(form: GitSetupForm): GitInspection = call(GitCall.Inspect, form, GitSetupStep.CHECKING_REPOSITORY) {
        hostKey?.let { key ->
            val host = GitSshHost((GitRepositoryLocation.parse(form.repository) as GitRepositoryLocation.Ssh).location)
            throw if (key.replacesTrustedKey) GitSetupFailure.SshHostKeyChanged(host) else GitSetupFailure.SshHostKeyUnknown(host)
        }
        when (val branch = branches[form.branch] ?: Branch.Empty) {
            Branch.Empty -> GitInspection.Empty
            Branch.Foreign -> GitInspection.Foreign
            is Branch.Library -> GitInspection.Library(branch.datasetId, branch.mode, branch.keyHere, branch.keyHere || branch.hasEnvelope)
        }
    }

    override suspend fun repositoryVisibility(form: GitSetupForm): GitRepositoryVisibility =
        call(GitCall.Visibility, form, GitSetupStep.CHECKING_VISIBILITY) { visibility }

    override suspend fun createLibrary(form: GitSetupForm, mode: GitLibraryMode, confirmedPrivate: Boolean): GitRecoveryCode =
        call(GitCall.Create, form, GitSetupStep.WRITING_REPOSITORY) {
            branches[form.branch] = Branch.Library(nextCode, mode, keyHere = true)
            save(form, DATASET, mode)
            GitRecoveryCode(nextCode)
        }

    override suspend fun connect(form: GitSetupForm, datasetId: UUID, mode: GitLibraryMode, recoveryCode: CharSequence?) =
        call(GitCall.Connect, form, GitSetupStep.SAVING) {
            val library = branches[form.branch] as? Branch.Library ?: throw GitSetupFailure.LibraryChanged()
            if (!library.keyHere) {
                val code = recoveryCode?.toString() ?: throw GitSetupFailure.RecoveryCodeRequired()
                if (code.length != CODE.length) throw GitSetupFailure.InvalidRecoveryCode()
                if (code != library.code) throw GitSetupFailure.IncorrectRecoveryCode()
            }
            branches[form.branch] = library.copy(keyHere = true)
            save(form, datasetId, mode)
        }

    private fun save(form: GitSetupForm, datasetId: UUID, mode: GitLibraryMode) {
        val location = GitRepositoryLocation.parse(form.repository)
        saved = GitCoordinates(location, form.branch, if (location.isSsh) "" else form.username.ifEmpty { "x-access-token" }, datasetId, mode)
        hasKey = true
        hasCredential = true
        needsReconnect = false
    }

    override suspend fun needsPlainTextConsent(datasetId: UUID, mode: GitLibraryMode, form: GitSetupForm): Boolean =
        mode == GitLibraryMode.PLAIN_TEXT && saved?.datasetId != datasetId

    override suspend fun replacesActiveLibrary(form: GitSetupForm, datasetId: UUID?): Boolean =
        sync?.status?.value?.isActive(SyncProviderKind.Git) == true && saved?.let { it.branch == form.branch && it.datasetId != datasetId } == true

    override suspend fun replaceRecoveryCode(): GitRecoveryCode = call(GitCall.NewCode, step = GitSetupStep.WRITING_REPOSITORY) { GitRecoveryCode(nextCode) }

    override suspend fun setUpSecureSnippets(recoveryCode: CharSequence?): GitRecoveryCode? =
        call(GitCall.SecureSetup, step = GitSetupStep.CHECKING_REPOSITORY) {
            val mints = secureSnippets == GitSecureSnippetsStatus.NEEDS_SETUP
            if (!mints) {
                val code = recoveryCode?.toString() ?: throw GitSetupFailure.RecoveryCodeRequired()
                if (code.length != CODE.length) throw GitSetupFailure.InvalidRecoveryCode()
                if (code != nextCode) throw GitSetupFailure.IncorrectVaultRecoveryCode()
            }
            secureSnippets = GitSecureSnippetsStatus.READY
            if (mints) GitRecoveryCode(nextCode) else null
        }

    override suspend fun rotateKeys(): GitRecoveryCode = call(GitCall.Rotate, step = GitSetupStep.WRITING_REPOSITORY) { GitRecoveryCode(nextCode) }

    override suspend fun disconnect() = call(GitCall.Disconnect) { saved = null }

    override suspend fun status(): GitConnectionStatus? {
        failures[GitCall.Status]?.removeFirstOrNull()?.let { throw it }
        return saved?.let {
            GitConnectionStatus(it, sync?.status?.value?.isActive(SyncProviderKind.Git) == true, hasKey, hasCredential, secureSnippets, needsReconnect || !hasKey)
        }
    }

    override suspend fun savedForm(): GitSetupForm? = saved?.let { GitSetupForm(it.repository.spec, it.branch, it.username) }

    override suspend fun showsTokenHelp(address: String): Boolean =
        saved?.let { !hasCredential || GitHostGuide.hostName(address) != GitHostGuide.hostName(it.repository.spec) } ?: true

    override suspend fun devicePublicKey(): String? = call(GitCall.PublicKey) { publicKey }

    override fun presentedHostKey(form: GitSetupForm): GitSshPresentedHostKey? = hostKey

    override suspend fun trustedHostKeyFingerprint(form: GitSetupForm): String? = trustedFingerprint

    override suspend fun trustPresentedHostKey(form: GitSetupForm, fingerprint: String): Boolean {
        if (hostKey?.fingerprint != fingerprint) return false
        trustedFingerprint = fingerprint
        hostKey = null
        return true
    }

    override suspend fun finish() = Unit

    companion object {
        /** Well formed, and opens nothing outside this fake. */
        const val CODE = "3HVN-T7QC-9KXA-M2PD-W6RF-8YTB-4ZC"
        val DATASET: UUID = UUID.fromString("5a9d1c52-0000-4000-8000-000000000001")
    }
}
