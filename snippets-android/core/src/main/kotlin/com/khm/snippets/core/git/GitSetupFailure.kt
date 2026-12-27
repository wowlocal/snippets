package com.khm.snippets.core.git

import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.VaultAuthenticationResult
import java.util.UUID

/** A library's recovery code, on its way to the user. Shown once; never stored, logged or put in a message. */
class GitRecoveryCode(
    /** `XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXX`. */
    val text: String,
) {
    override fun equals(other: Any?): Boolean = other is GitRecoveryCode && text == other.text
    override fun hashCode(): Int = 0
    override fun toString(): String = "GitRecoveryCode(redacted)"
}

/** The SSH endpoint a failure is about, for messages. [toString] tells nothing. */
data class GitSshHost(val user: String?, val host: String, val port: Int?) {
    constructor(location: GitSshLocation) : this(location.user, location.host, location.port)

    /** `host`, or `[host]:port` as `known_hosts` writes a non-standard port. */
    val label: String
        get() = if (port == null || port == GitSshHostKeyStore.DEFAULT_PORT) host else "[$host]:$port"

    override fun toString(): String = "GitSshHost(redacted)"
}

/**
 * Everything [GitSyncSetup] fails with (`GitSyncSetup.Failure`): one case per thing the
 * user can be told. The app phrases them.
 *
 * [code] and the exception message are fixed tokens and safe to log. The properties of
 * some cases are not: they carry a recovery code, a host or a repository address for the
 * screen that shows the failure.
 */
sealed class GitSetupFailure(val code: String) : Exception(code) {
    // The form
    class InvalidUrl : GitSetupFailure("invalid_url")
    class InvalidBranch : GitSetupFailure("invalid_branch")
    class InvalidUsername : GitSetupFailure("invalid_username")
    class MissingToken : GitSetupFailure("missing_token")

    // SSH
    /** This build has no way to reach SSH remotes. */
    class SshUnavailable : GitSetupFailure("ssh_unavailable")

    /** The host's key is not trusted yet: show [GitSyncSetup.presentedHostKey] and let the user confirm it. */
    class SshHostKeyUnknown(val host: GitSshHost?) : GitSetupFailure("ssh_host_key_unknown")

    /** The host presented a different key than the trusted one. */
    class SshHostKeyChanged(val host: GitSshHost?) : GitSetupFailure("ssh_host_key_changed")

    /** The host did not accept this device's key, or the key cannot write to the repository. */
    class SshPermissionDenied(val host: GitSshHost?) : GitSetupFailure("ssh_permission_denied")

    /** The server offers no algorithm this client supports, for example only Ed25519 host keys. */
    class SshIncompatible(val host: GitSshHost?) : GitSetupFailure("ssh_incompatible")

    /** The SSH login works but runs no git for this account. */
    class SshNoGit(val host: GitSshHost?) : GitSetupFailure("ssh_no_git")

    // The host
    class Authentication : GitSetupFailure("authentication")
    class RepositoryNotFound : GitSetupFailure("repository_not_found")
    class UnsupportedServer : GitSetupFailure("unsupported_server")
    class Unreachable : GitSetupFailure("unreachable")
    class RateLimited : GitSetupFailure("rate_limited")
    class PushRejected : GitSetupFailure("push_rejected")
    class PushTooLarge : GitSetupFailure("push_too_large")
    class Refused : GitSetupFailure("refused")

    // What the branch holds
    class ForeignBranch : GitSetupFailure("foreign_branch")
    class NotALibrary : GitSetupFailure("not_a_library")

    /** Another device created a library on this branch first. */
    class LibraryExists(val datasetId: UUID) : GitSetupFailure("library_exists")

    /** The repository no longer holds the library the user chose. */
    class LibraryChanged : GitSetupFailure("library_changed")

    /** Refused for a plain-text library: the repository can be read anonymously. */
    class PublicRepository : GitSetupFailure("public_repository")

    /** A plain-text library needs the user to confirm that the repository is private. */
    class VisibilityUnknown : GitSetupFailure("visibility_unknown")

    // The library key
    class RecoveryCodeRequired : GitSetupFailure("recovery_code_required")

    /** Not a well-formed code: a typo. */
    class InvalidRecoveryCode : GitSetupFailure("invalid_recovery_code")

    /** Well formed, but it does not open this library. */
    class IncorrectRecoveryCode : GitSetupFailure("incorrect_recovery_code")
    class RecoveryUnavailable : GitSetupFailure("recovery_unavailable")

    /** This device does not have the library's key, or its key store does not work. */
    class KeyUnavailable : GitSetupFailure("key_unavailable")

    // This device
    class NotConfigured : GitSetupFailure("not_configured")

    /** Git is syncing another repository or library; [location] is it, for display. Changing it in place would merge two libraries. */
    class OtherLibraryActive(val location: String) : GitSetupFailure("other_library_active")
    class Busy : GitSetupFailure("busy")
    class SwitchInProgress : GitSetupFailure("switch_in_progress")
    class SaveFailed : GitSetupFailure("save_failed")
    class RemoveWhileActive : GitSetupFailure("remove_while_active")

    // The library's vault
    /** This device's secure snippets are sealed under another vault's key. */
    class DifferentVault(val secureCount: Int) : GitSetupFailure("different_vault")

    /** This device cannot open the vault, so it cannot wrap its key under a code. */
    class VaultKeyUnavailable : GitSetupFailure("vault_key_unavailable")

    /**
     * The device owner did not confirm; nothing was changed. [result] is known when setup
     * itself asked ([VaultAuthenticationResult.CANCELLED] needs no message), and null when
     * unlocking the vault did.
     */
    class VaultAuthentication(val result: VaultAuthenticationResult? = null) : GitSetupFailure("vault_authentication")

    /** `keys/vault.json` cannot be used: damaged, or written by a newer build. */
    class VaultUnavailable : GitSetupFailure("vault_unavailable")

    /** This device's own `vault.json` cannot be read. */
    class LocalVaultUnreadable : GitSetupFailure("local_vault_unreadable")

    /** The code is well formed but does not open the library's vault key. */
    class IncorrectVaultRecoveryCode : GitSetupFailure("incorrect_vault_recovery_code")

    /** Secure snippets in the library are sealed under a vault another device holds. */
    class VaultHeldElsewhere : GitSetupFailure("vault_held_elsewhere")

    /** A vault may be created for an older library only after a completed sync. */
    class SyncBeforeSecureSetup : GitSetupFailure("sync_before_secure_setup")

    /** Keys are replaced only for the library Git is syncing, right after a round that left nothing pending. */
    class SyncBeforeRotation : GitSetupFailure("sync_before_rotation")

    /**
     * These records cannot be synced as they are, so not everything of this device is in the
     * repository, or the other way round. The user has to make them smaller or delete them first.
     */
    class HeldRecords(val records: Map<UUID, SyncHoldReason>) : GitSetupFailure("held_records")

    /** A secure sync conflict is still held as ciphertext under the current key. */
    class PendingSecureConflicts : GitSetupFailure("pending_secure_conflicts")

    // Failures that carry the only copy of a recovery code. The screen must show it.
    /** The library exists and this device holds its key, but saving the connection failed. Connect again. */
    class CreatedButNotSaved(val recoveryCode: GitRecoveryCode) : GitSetupFailure("created_but_not_saved")

    /** The creating push may or may not have landed. The key is kept; the code opens the library if it exists. */
    class CreationUncertain(val recoveryCode: GitRecoveryCode) : GitSetupFailure("creation_uncertain")

    /** The repository holds the new keys, but this device did not finish switching to them. Reconnect. */
    class RotatedButNotSaved(val recoveryCode: GitRecoveryCode) : GitSetupFailure("rotated_but_not_saved")

    /** The replacing push may or may not have landed. The new keys are kept; the code opens the library if it was replaced. */
    class RotationUncertain(val recoveryCode: GitRecoveryCode) : GitSetupFailure("rotation_uncertain")

    /** The code to show before the failure itself, when there is one. */
    val undeliveredRecoveryCode: GitRecoveryCode?
        get() = when (this) {
            is CreatedButNotSaved -> recoveryCode
            is CreationUncertain -> recoveryCode
            is RotatedButNotSaved -> recoveryCode
            is RotationUncertain -> recoveryCode
            else -> null
        }

    /** The SSH host's key needs the user's confirmation. */
    val isUntrustedSshHostKey: Boolean get() = this is SshHostKeyUnknown || this is SshHostKeyChanged

    override fun toString(): String = "GitSetupFailure($code)"

    companion object {
        /** What a transport failure means during setup. `host` is the SSH host of the step. */
        fun of(failure: SyncTransportFailure, host: GitSshHost?): GitSetupFailure = when (failure) {
            is SyncTransportFailure.Unreachable -> Unreachable()
            is SyncTransportFailure.RemoteDataReset -> LibraryChanged()
            is SyncTransportFailure.Rejected -> when (val rejection = failure.rejection) {
                is SyncRejection.AuthenticationRequired -> when (rejection.detail) {
                    "git_repository_not_found" -> RepositoryNotFound()
                    "git_ssh_host_key_unknown" -> SshHostKeyUnknown(host)
                    "git_ssh_host_key_changed" -> SshHostKeyChanged(host)
                    "git_ssh_permission_denied" -> SshPermissionDenied(host)
                    else -> Authentication()
                }
                is SyncRejection.RateLimited -> RateLimited()
                is SyncRejection.Permanent -> permanent(rejection.detail, host)
                is SyncRejection.Conflict -> Refused()
            }
            else -> Refused()
        }

        private fun permanent(detail: String, host: GitSshHost?): GitSetupFailure = when (detail) {
            "git_branch_not_snippets_library" -> ForeignBranch()
            "git_repository_not_initialized" -> NotALibrary()
            "git_push_rejected" -> PushRejected()
            "git_push_too_large" -> PushTooLarge()
            "git_library_replaced", "git_library_mode_changed" -> LibraryChanged()
            "git_unsupported_ssh_unavailable", "git_unsupported_ssh" -> SshUnavailable()
            "git_unsupported_ssh_algorithms", "git_unsupported_ssh_handshake" -> SshIncompatible(host)
            "git_unsupported_ssh_no_git", "git_unsupported_ssh_exec" -> SshNoGit(host)
            else -> if (detail.startsWith("git_unsupported_")) UnsupportedServer() else Refused()
        }
    }
}
