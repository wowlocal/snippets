package com.khm.snippets.core.git

import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure

// The one place where what went wrong becomes a closed code the engine and the status
// line know. Nothing a server sent is ever part of one.

internal fun permanentFailure(detail: String): SyncTransportFailure =
    SyncTransportFailure.Rejected(SyncRejection.Permanent(detail))

private fun authenticationFailure(detail: String): SyncTransportFailure =
    SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired(detail))

/** What the engine is told about `error`. Never called with a cancellation. */
internal fun gitTransportFailure(error: Exception): SyncTransportFailure = when (error) {
    is SyncTransportFailure -> error
    is GitRemoteFailure -> remoteFailure(error)
    is GitSyncLayoutException -> layoutFailure(error)
    is GitFormatException -> SyncTransportFailure.Unreachable("git_format_${error.code}")
    // The disk, or a cipher the platform could not provide: worth another try later.
    else -> SyncTransportFailure.Unreachable("git_local_storage")
}

private fun layoutFailure(error: GitSyncLayoutException): SyncTransportFailure = when (error.kind) {
    GitSyncLayoutException.Kind.NOT_A_LIBRARY -> permanentFailure("git_branch_not_snippets_library")
    GitSyncLayoutException.Kind.INCOMPATIBLE_SCHEMA -> permanentFailure("git_sync_schema_unsupported")
    GitSyncLayoutException.Kind.MALFORMED_RECORD -> permanentFailure("git_record_malformed")
    GitSyncLayoutException.Kind.MISSING_OBJECT -> SyncTransportFailure.Unreachable("git_snapshot_incomplete")
}

private fun remoteFailure(error: GitRemoteFailure): SyncTransportFailure = when (error) {
    is GitRemoteFailure.AuthenticationRequired -> authenticationFailure("git_http_${error.status}")
    // A typo and a token that cannot see a private repository look identical.
    is GitRemoteFailure.RepositoryNotFound -> authenticationFailure("git_repository_not_found")
    is GitRemoteFailure.RateLimited -> SyncTransportFailure.Rejected(SyncRejection.RateLimited(error.retryAfterSeconds))
    is GitRemoteFailure.Unreachable -> SyncTransportFailure.Unreachable("git_${error.detail}")
    is GitRemoteFailure.ServerError -> SyncTransportFailure.Unreachable("git_http_${error.status}")
    is GitRemoteFailure.UnsupportedServer -> permanentFailure("git_unsupported_${error.detail}")
    is GitRemoteFailure.ProtocolViolation -> SyncTransportFailure.Unreachable("git_protocol_${error.detail}")
    is GitRemoteFailure.ResponseTooLarge -> permanentFailure("git_response_too_large")
    is GitRemoteFailure.RequestTooLarge -> permanentFailure("git_push_too_large")
    is GitRemoteFailure.SshHostKeyUnknown -> authenticationFailure("git_ssh_host_key_unknown")
    is GitRemoteFailure.SshHostKeyChanged -> authenticationFailure("git_ssh_host_key_changed")
    is GitRemoteFailure.SshPermissionDenied -> authenticationFailure("git_ssh_permission_denied")
}
