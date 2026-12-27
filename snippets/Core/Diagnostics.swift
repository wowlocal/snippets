import Foundation

// This file is part of the Foundation-only core. CocoaLumberjack is deliberately
// hidden behind `DiagnosticsSink` in the app targets so the CLI and CorePackage do
// not acquire an app-only logging dependency or start writing diagnostics.

nonisolated enum DiagnosticLevel: String, Codable, Sendable {
    case debug
    case info
    case warning
    case error
    case fault
}

nonisolated enum DiagnosticCategory: String, Codable, Sendable {
    case app
    case persistence
    case sync
    case cloudKit = "cloudkit"
    case vault
    case integration
    case performance
    case metricKit = "metrickit"
    case diagnostics
}

nonisolated enum DiagnosticFailureFamily: String, Codable, Sendable {
    case cocoa
    case posix
    case url
    case security
    case mach
    case cloudKit = "cloudkit"
    case other
}

/// The only error representation allowed in persistent diagnostics.
///
/// `localizedDescription`, `userInfo`, reflected values, paths, record identifiers,
/// and the original error type are intentionally impossible to recover from this value.
nonisolated struct DiagnosticFailure: Codable, Equatable, Sendable {
    let family: DiagnosticFailureFamily
    let code: Int

    init(_ error: any Error) {
        let value = error as NSError
        family = switch value.domain {
        case NSCocoaErrorDomain: .cocoa
        case NSPOSIXErrorDomain: .posix
        case NSURLErrorDomain: .url
        case NSOSStatusErrorDomain: .security
        case NSMachErrorDomain: .mach
        case "CKErrorDomain": .cloudKit
        default: .other
        }
        code = value.code
    }

    init(family: DiagnosticFailureFamily, code: Int) {
        self.family = family
        self.code = code
    }
}

/// The secure-snippet keyword is product-approved diagnostic metadata. It remains
/// bounded so a malformed library cannot turn one event into an unbounded write.
nonisolated struct DiagnosticKeyword: Codable, Equatable, Sendable {
    static let maximumUTF8Length = 256

    let value: String
    let wasTruncated: Bool

    init(_ rawValue: String) {
        let normalized = Snippet.sanitizedKeyword(rawValue)
        var result = ""
        var byteCount = 0
        result.reserveCapacity(min(normalized.utf8.count, Self.maximumUTF8Length))

        for character in normalized {
            let candidate = String(character)
            let candidateByteCount = candidate.utf8.count
            guard byteCount + candidateByteCount <= Self.maximumUTF8Length else {
                break
            }
            result.append(character)
            byteCount += candidateByteCount
        }

        value = result
        wasTruncated = result != normalized
    }
}

nonisolated enum DiagnosticStorageArea: String, Codable, Sendable {
    case library
    case usage
    case syncState = "sync_state"
    case syncBase = "sync_base"
    case syncMetadata = "sync_metadata"
    case syncQuarantine = "sync_quarantine"
    case vault
    case vaultIdentity = "vault_identity"
    case syncKey = "sync_key"
    case controlSocket = "control_socket"
    case launchAtLogin = "launch_at_login"
    case globalHotkey = "global_hotkey"
}

nonisolated enum DiagnosticStorageOperation: String, Codable, Sendable {
    case read
    case write
    case lock
    case remove
    case publish
    case adopt
    case recover
    case start
    case register
}

nonisolated enum DiagnosticStorageState: String, Codable, Sendable {
    case versionTooNew = "version_too_new"
    case readOnly = "read_only"
    case recreated
    case degraded
    case recovered
    case removed
}

nonisolated enum DiagnosticLifecycle: String, Codable, Sendable {
    case started
    case becameActive = "became_active"
    case enteredBackground = "entered_background"
    case willSleep = "will_sleep"
    case willTerminate = "will_terminate"
    case memoryWarning = "memory_warning"
}

nonisolated enum DiagnosticCloudEnvironment: String, Codable, Sendable {
    case production
    case development
    case absent
    case unrecognized
}

nonisolated enum DiagnosticSyncTrigger: String, Codable, Sendable {
    case startup
    case manual
    case poll
    case becameActive = "became_active"
    case localLibraryChange = "local_library_change"
    case keyChanged = "key_changed"
    case retry
}

/// Sign-in diagnostics accept classifications only, never account keys, account IDs,
/// tokens, URLs or payloads.
nonisolated enum DiagnosticCloudSignInStage: String, Codable, Sendable {
    case preflight
    case credentialCleanup = "credential_cleanup"
    case stepUpValidation = "step_up_validation"
    case storedSession = "stored_session"
    case accountCreate = "account_create"
    case accountSignIn = "account_sign_in"
    /// ADR 0007 new device: opening a request, then the approved claim.
    case deviceRequest = "device_request"
    case deviceClaim = "device_claim"
    case serverDiscovery = "server_discovery"
    case providerDiscovery = "provider_discovery"
    case sessionBinding = "session_binding"
    case identityKeys = "identity_keys"
    case authorizationRequest = "authorization_request"
    case browserStart = "browser_start"
    case browserWaiting = "browser_waiting"
    case callbackValidation = "callback_validation"
    case tokenExchange = "token_exchange"
    case credentialJournal = "credential_journal"
    case identityValidation = "identity_validation"
    case librarySelection = "library_selection"
    case credentialCommit = "credential_commit"
    case coordinateCommit = "coordinate_commit"
    case librarySetup = "library_setup"
}

nonisolated enum DiagnosticCloudSignInOutcome: String, Codable, Sendable {
    case entered, succeeded, failed, cancelled
}

nonisolated enum DiagnosticCloudSignInReason: String, Codable, Sendable {
    case invalidStoredSession = "invalid_stored_session"
    /// A locally malformed key, or the server's `invalid_account_key`. Never the key.
    case invalidAccountKey = "invalid_account_key"
    case rateLimited = "rate_limited"
    case storedServerMismatch = "stored_server_mismatch"
    case storedIssuerMismatch = "stored_issuer_mismatch"
    case storedResourceMismatch = "stored_resource_mismatch"
    case storedRevocationMismatch = "stored_revocation_mismatch"
    case storedClientMismatch = "stored_client_mismatch"
    case invalidConfiguration = "invalid_configuration"
    case insecureServerProfile = "insecure_server_profile"
    case discoveryUnavailable = "discovery_unavailable"
    case identityProviderUnavailable = "identity_provider_unavailable"
    case authorizationCancelled = "authorization_cancelled"
    case authorizationMismatch = "authorization_mismatch"
    case browserStartRejected = "browser_start_rejected"
    case browserFailed = "browser_failed"
    case tokenExchangeFailed = "token_exchange_failed"
    case backgroundAccessMissing = "background_access_missing"
    case librarySelectionRequired = "library_selection_required"
    case accountMismatch = "account_mismatch"
    case localState = "local_state"
    case requestFailed = "request_failed"
    case unexpectedResponse = "unexpected_response"
    case httpStatus = "http_status"
    case redirectRejected = "redirect_rejected"
    case invalidJSON = "invalid_json"
    case other
}

nonisolated enum DiagnosticCloudSignInEndpoint: String, Codable, Sendable {
    case accountCreate = "account_create"
    case accountSignIn = "account_sign_in"
    /// ADR 0007: request creation and the final claim outcome on the new device, and
    /// the approving device's aggregate approval outcome. Pending polls are not logged.
    case deviceRequest = "device_request"
    case deviceApproval = "device_approval"
    case deviceClaim = "device_claim"
    case serverDiscovery = "server_discovery"
    case providerDiscovery = "provider_discovery"
    case identityKeys = "identity_keys"
    case token
}

nonisolated enum DiagnosticCloudSignInRequestOutcome: String, Codable, Sendable {
    case succeeded, failed
}

nonisolated enum DiagnosticSyncState: String, Codable, Sendable {
    case disabled
    case idle
    case syncing
    case synced
    case waiting
    case failed
    case halted
}

nonisolated enum DiagnosticSyncHaltReason: String, Codable, Sendable {
    case incompatibleState = "incompatible_state"
    case accountRequiresReview = "account_requires_review"
    case destructiveChange = "destructive_change"
    case missingLock = "missing_lock"
    case other
}

/// How an attempt to replace a Git library's keys ended (`GitSyncSetup.rotateKeys`).
nonisolated enum DiagnosticGitKeyRotationOutcome: String, Codable, Sendable, CaseIterable {
    /// The repository holds the new library and this device moved to it.
    case replaced
    /// The repository still holds the old library and the new keys were given up.
    case notReplaced = "not_replaced"
    /// The repository holds the new library; this device did not finish moving to it.
    case replacedNotSaved = "replaced_not_saved"
    /// The push may have landed and the repository could not be checked.
    case uncertain
}

/// Why a Git library's keys were not replaced. Closed: never a host, an address or
/// error text.
nonisolated enum DiagnosticGitKeyRotationReason: String, Codable, Sendable, CaseIterable {
    /// Git is not the active provider, or its last round left something pending.
    case notSyncing = "not_syncing"
    case pendingSecureConflicts = "pending_secure_conflicts"
    /// The device's vault or the library's vault file cannot be used.
    case vault
    /// The device owner did not confirm.
    case authentication
    case keyStorage = "key_storage"
    /// The branch kept moving between the sync and the replacing push.
    case branchMoved = "branch_moved"
    case libraryChanged = "library_changed"
    /// The host refused the credentials, the key or the push.
    case rejected
    case unreachable
    case busy
    case other
}

/// How an attempt to link an Android phone ended (`ICloudPhoneLink`).
nonisolated enum DiagnosticPhoneLinkOutcome: String, Codable, Sendable, CaseIterable {
    case linked
    case expired
    /// The user closed the sheet or the app quit first.
    case withdrawn
    case ownerDeclined = "owner_declined"
    case failed
    /// The sealed file could not be removed from iCloud yet. Tried again later.
    case notRemoved = "not_removed"
    /// A file that an earlier attempt left behind was removed.
    case cleanedUp = "cleaned_up"
}

/// Why an attempt to link an Android phone failed. Closed: never error text.
nonisolated enum DiagnosticPhoneLinkReason: String, Codable, Sendable, CaseIterable {
    case syncUnfinished = "sync_unfinished"
    case vaultKeyMissing = "vault_key_missing"
    case vaultUnreadable = "vault_unreadable"
    case offline
    case account
    case storageFull = "storage_full"
    case refused
    case keys
    case ownerCheckUnavailable = "owner_check_unavailable"
    /// Another device made a newer code, or removed this one.
    case replaced
    case syncChanged = "sync_changed"
}

nonisolated struct DiagnosticPhoneLink: Equatable, Sendable {
    let outcome: DiagnosticPhoneLinkOutcome
    var reason: DiagnosticPhoneLinkReason?
    /// Whether the attempt got as far as a code on screen.
    var codeShown = false
    /// Nil when the attempt ended before it was known.
    var hasVault: Bool?
    var durationMilliseconds: Int64 = 0
    var failure: DiagnosticFailure?
}

nonisolated enum DiagnosticCloudOperation: String, Codable, Sendable {
    case accountStatus = "account_status"
    case ensureZone = "ensure_zone"
    case fetchChanges = "fetch_changes"
    case fetchRecord = "fetch_record"
    case modifyRecords = "modify_records"
    case deleteZone = "delete_zone"
    case mapRecord = "map_record"
}

/// Content-free CKSyncEngine callback vocabulary. Persistent ordering of these events
/// is sufficient to reconstruct send/fetch overlap without recording scheduler state,
/// record identifiers, or payloads.
nonisolated enum DiagnosticCloudSyncEventKind: String, Codable, Sendable {
    case willFetch = "will_fetch"
    case fetchedRecords = "fetched_records"
    case stateUpdate = "state_update"
    case didFetch = "did_fetch"
    case sentRecords = "sent_records"
    case didSend = "did_send"
    /// The app asked the zone itself. Its record count is what CKSyncEngine had missed.
    case zoneRequest = "zone_request"
}

nonisolated enum DiagnosticCloudSchedulerAction: String, Codable, Sendable {
    case initialized
    case fullResyncStarted = "full_resync_started"
    case fullResyncCompleted = "full_resync_completed"
    case durableInboxPreserved = "durable_inbox_preserved"
    case retryRestarted = "retry_restarted"
}

nonisolated enum DiagnosticCloudSchedulerReason: String, Codable, Sendable {
    case initial
    case checkpointRepair = "checkpoint_repair"
    case antiEntropy = "anti_entropy"
    case retryableFailure = "retryable_failure"
}

nonisolated enum DiagnosticVaultAction: String, Codable, Sendable {
    case loaded
    case locked
    case unlocked
    case readOnly = "read_only"
    case adoptedSharedIdentity = "adopted_shared_identity"
    case publishedSharedIdentity = "published_shared_identity"
    case removedSharedIdentity = "removed_shared_identity"
    case reconciledInterruptedMove = "reconciled_interrupted_move"
    case forgotLocalVault = "forgot_local_vault"
    /// Terminal (password) reveals switched on, off, or off automatically after
    /// repeated wrong passwords.
    case terminalRevealEnabled = "terminal_reveal_enabled"
    case terminalRevealDisabled = "terminal_reveal_disabled"
    case terminalRevealRevoked = "terminal_reveal_revoked"
}

nonisolated enum DiagnosticSecureRevealOutcome: String, Codable, Sendable {
    case busy
    case rateLimited = "rate_limited"
    case denied
    case timedOut = "timed_out"
    case revealed
    case failed
    /// Terminal reveal: the typed login password was wrong.
    case wrongPassword = "wrong_password"
    /// Terminal reveal requested while it is switched off on this Mac.
    case disabled
    case other

    init(legacyValue: String) {
        self = switch legacyValue {
        case "busy": .busy
        case "rate-limited": .rateLimited
        case "denied": .denied
        case "timed-out": .timedOut
        case "revealed": .revealed
        case "failed": .failed
        default: .other
        }
    }
}

nonisolated enum DiagnosticCallerClass: String, Codable, Sendable {
    case trusted
    /// Our signed CLI, same uid, authenticating with the login password typed into a
    /// terminal rather than approval on the desktop.
    case trustedTerminal = "trusted_terminal"
    case untrusted
    case unknown
}

/// The iOS editor surface whose fail-closed reveal policy changed state.
nonisolated enum DiagnosticSecureEditorSurface: String, Codable, Sendable {
    case phone
    case tablet
}

/// Privacy-safe projection of `SecureSnippetRevealPolicy.State`.
nonisolated enum DiagnosticSecureEditorState: String, Codable, Sendable {
    case ordinary
    case locked
    case authenticating
    case authenticatedRedacted = "authenticated_redacted"
    case presentingPlaintext = "presenting_plaintext"
    case protectedPlaintext = "protected_plaintext"
    case failedClosed = "failed_closed"
}

/// Privacy-safe projection of `VaultSession.State` at an editor transition.
nonisolated enum DiagnosticVaultState: String, Codable, Sendable {
    case noKey = "no_key"
    case locked
    case unlocked
}

/// Closed causes for iOS secure-editor policy transitions. These deliberately carry
/// no record identity: ordering plus the editor surface is enough to diagnose why
/// visible plaintext was withdrawn without making snippets correlatable in exports.
nonisolated enum DiagnosticSecureEditorReason: String, Codable, Sendable {
    case editorBound = "editor_bound"
    case userRequested = "user_requested"
    case authenticationCompleted = "authentication_completed"
    case authenticationFailed = "authentication_failed"
    case authenticationCancelled = "authentication_cancelled"
    case appWillResignActive = "app_will_resign_active"
    case appDidBecomeActive = "app_did_become_active"
    case sceneWillDeactivate = "scene_will_deactivate"
    case sceneDidActivate = "scene_did_activate"
    case storeRefreshLocal = "store_refresh_local"
    case storeRefreshExternal = "store_refresh_external"
    case storeRefreshRemoteSync = "store_refresh_remote_sync"
    case vaultWillLock = "vault_will_lock"
    case vaultStateChanged = "vault_state_changed"
    case sceneCaptureChanged = "scene_capture_changed"
    case presentationConfirmed = "presentation_confirmed"
    case presentationRejected = "presentation_rejected"
    case presentationRevoked = "presentation_revoked"
    case rendererFailed = "renderer_failed"
    case rendererRecovered = "renderer_recovered"
    case environmentRejected = "environment_rejected"
    case snippetChanged = "snippet_changed"
    case snippetUnavailable = "snippet_unavailable"
    case modalPresentation = "modal_presentation"
    case selectionChanged = "selection_changed"
    case viewDisappeared = "view_disappeared"
}

/// Explicit Secure Paste emits one content-free outcome per boundary, never one
/// event per focus poll. No field text, app identity or snippet identity is carried.
nonisolated enum DiagnosticSecurePasteStage: String, Codable, Sendable, CaseIterable {
    case capture, selection, picker, authentication, handoff, preparation, delivery, completion
}

nonisolated enum DiagnosticSecurePasteOutcome: String, Codable, Sendable, CaseIterable {
    case succeeded, failed, cancelled, ambiguous
    case selectionRequired = "selection_required"
    case clipboard
}

nonisolated enum DiagnosticSecurePasteTarget: String, Codable, Sendable, CaseIterable {
    case unresolved, focused, descendant, explicit
}

nonisolated enum DiagnosticPasteHandoffSource: String, Codable, Sendable, CaseIterable {
    case snippetPicker = "snippet_picker"
    case clipboardHistory = "clipboard_history"
    case secureExpansion = "secure_expansion"
}

/// Aggregate focus recovery metadata only. This boundary cannot accept field text,
/// snippet/app identities, or raw error descriptions.
nonisolated struct DiagnosticPasteHandoffProgress: Equatable, Sendable {
    let source: DiagnosticPasteHandoffSource
    let afterAuthentication: Bool
    let confirmations: Int
    let requiredConfirmations: Int
    let firstWaitReason: DiagnosticSecurePasteReason

    var fields: [String: DiagnosticJSONValue] {
        let required = min(max(requiredConfirmations, 1), 16)
        return [
            "handoff_source": .string(source.rawValue),
            "after_authentication": .boolean(afterAuthentication),
            "focus_confirmations": .integer(Int64(min(max(confirmations, 0), required))),
            "required_focus_confirmations": .integer(Int64(required)),
            "first_wait_reason": .string(firstWaitReason.rawValue),
        ]
    }
}

nonisolated enum DiagnosticSecurePasteTransport: String, Codable, Sendable, CaseIterable {
    case none
    case secureValue = "secure_value"
    case secureUnicode = "secure_unicode"
    case secureClickUnicode = "secure_click_unicode"
    case webRange = "web_range"
    case unicode
}

nonisolated enum DiagnosticSecurePasteReason: String, Codable, Sendable, CaseIterable {
    case none, unavailable, cancelled
    case permissionRequired = "permission_required"
    case noTextField = "no_text_field"
    case ambiguousFocus = "ambiguous_focus"
    case budgetExhausted = "budget_exhausted"
    case fieldUnavailable = "field_unavailable"
    case fieldDisabled = "field_disabled"
    case fieldTypeChanged = "field_type_changed"
    case windowChanged = "window_changed"
    case ancestryChanged = "ancestry_changed"
    case focusUnavailable = "focus_unavailable"
    case focusChanged = "focus_changed"
    case fieldFocusPending = "field_focus_pending"
    case hitTargetChanged = "hit_target_changed"
    case applicationNotFrontmost = "application_not_frontmost"
    case keyboardOwnerPending = "keyboard_owner_pending"
    case applicationUnavailable = "application_unavailable"
    case clipboardRecovery = "clipboard_recovery"
    case authenticationFailed = "authentication_failed"
    case unsupportedTarget = "unsupported_target"
    case invalidContent = "invalid_content"
    case unsafeContent = "unsafe_content"
    case axWriteRejected = "ax_write_rejected"
    case axWriteUnconfirmed = "ax_write_unconfirmed"
    case readbackUnconfirmed = "readback_unconfirmed"
    case directInputUnconfirmed = "direct_input_unconfirmed"
    case secureInputPending = "secure_input_pending"
}

nonisolated enum DiagnosticSuggestionAnchorSource: String, Codable, Sendable {
    case accessibility
    case caret
    case mouse
    case fallback
    case unknown
}

nonisolated enum DiagnosticSuggestionAnchorReason: String, Codable, Sendable {
    case success
    case unavailable
    case invalidGeometry = "invalid_geometry"
    case timedOut = "timed_out"
    case unknown
}

/// High-frequency expansion diagnostics are opt-in. Every value remains closed and
/// content-free so enabling verbose collection cannot persist what the user typed.
nonisolated enum DiagnosticExpansionAXOperation: String, Codable, Sendable {
    case activation
    case printableEdit = "printable_edit"
    case hostEdit = "host_edit"
    case acceptance
    case observerRegistration = "observer_registration"
    case observerNotification = "observer_notification"
    case secureRevalidation = "secure_revalidation"
}

nonisolated enum DiagnosticExpansionAXOutcome: String, Codable, Sendable {
    case confirmed
    case localTracking = "local_tracking"
    case missingTrigger = "missing_trigger"
    case unavailable
    case stale
    case unsafe
    case observing
}

nonisolated enum DiagnosticExpansionContextState: String, Codable, Sendable {
    case axConfirmed = "ax_confirmed"
    case localDisplayOnly = "local_display_only"
    case uncertainAfterHostEdit = "uncertain_after_host_edit"
}

nonisolated enum DiagnosticExpansionAXStage: String, Codable, Sendable {
    case application
    case focusedElement = "focused_element"
    case selectedRange = "selected_range"
    case rangeText = "range_text"
    case value
    case observerCreation = "observer_creation"
    case valueNotification = "value_notification"
    case selectionNotification = "selection_notification"
}

nonisolated enum DiagnosticExpansionAXFailure: String, Codable, Sendable {
    case noApplication = "no_application"
    case notTrusted = "not_trusted"
    case attributeUnsupported = "attribute_unsupported"
    case noValue = "no_value"
    case cannotComplete = "cannot_complete"
    case notImplemented = "not_implemented"
    case invalidElement = "invalid_element"
    case invalidType = "invalid_type"
    case invalidRange = "invalid_range"
    case notificationUnsupported = "notification_unsupported"
    case alreadyRegistered = "already_registered"
    case apiDisabled = "api_disabled"
    case other
}

/// One aggregate result per clipboard insertion, never per keystroke or snippet identity.
nonisolated enum DiagnosticPasteOutcome: String, Codable, Sendable, CaseIterable {
    case interrupted
    case dispatched
    case clipboardUnavailable = "clipboard_unavailable"
    case eventCreationFailed = "event_creation_failed"
    case textObserved = "text_observed"
    case timedOut = "timed_out"
    case targetChanged = "target_changed"
    case pasteboardSuperseded = "pasteboard_superseded"
    case secureInputEnabled = "secure_input_enabled"
}

nonisolated enum DiagnosticPasteboardRestoration: String, Codable, Sendable, CaseIterable {
    case notBorrowed = "not_borrowed"
    case restored
    case superseded
    case pending
}

nonisolated enum DiagnosticPasteStage: String, Sendable, CaseIterable {
    case preflight
    case eventPreparation = "event_preparation"
    case clipboardAcquisition = "clipboard_acquisition"
    case selectionPreparation = "selection_preparation"
    case selectionValidation = "selection_validation"
    case triggerDeletion = "trigger_deletion"
    case prePaste = "pre_paste"
    case dispatch
    case confirmation
}

nonisolated enum DiagnosticPasteReason: String, Sendable, CaseIterable {
    case none
    case newExpansionStarted = "new_expansion_started"
    case quitting
    case contextChanged = "context_changed"
    // Unmarked events can also come from another automation tool; this does not claim human input.
    case unmarkedKeyDown = "unmarked_key_down"
    case pointerInteraction = "pointer_interaction"
    case applicationActivation = "application_activation"
    case monitorsRestarted = "monitors_restarted"
    case listeningStopped = "listening_stopped"
    case secureInputEnabled = "secure_input_enabled"
    case ownAppFrontmost = "own_app_frontmost"
    case frontmostAppChanged = "frontmost_app_changed"
    case focusedElementChanged = "focused_element_changed"
    case eventCreationFailed = "event_creation_failed"
    case clipboardUnavailable = "clipboard_unavailable"
    case pasteboardSuperseded = "pasteboard_superseded"
    case confirmationTimedOut = "confirmation_timed_out"
    case selectionUnavailable = "selection_unavailable"
    case selectionChanged = "selection_changed"
    case selectionWriteFailed = "selection_write_failed"
    case selectionConfirmationTimedOut = "selection_confirmation_timed_out"
    case targetUnavailable = "target_unavailable"
    case triggerChanged = "trigger_changed"
}

nonisolated enum DiagnosticPasteTransport: String, Sendable, CaseIterable {
    case insertionOnly = "insertion_only"
    case clipboardHistory = "clipboard_history"
    case selectionPaste = "selection_paste"
    case backspacePaste = "backspace_paste"
}

nonisolated enum DiagnosticPasteSelection: String, Sendable, CaseIterable {
    case unavailable
    case verified
    case rejected
}

nonisolated enum DiagnosticPasteSelectionRestoration: String, Sendable, CaseIterable {
    case notNeeded = "not_needed"
    case restored
    case skippedContextChanged = "skipped_context_changed"
    case failed
    case timedOut = "timed_out"
}

nonisolated enum DiagnosticPasteAccessibilityOutcome: String, Sendable, CaseIterable {
    case unavailable
    case delivered
    case rejected
    case ambiguous
}

/// Distinguishes a safely cancelled selection-only operation from an uncertain text
/// write. No selection coordinates, field identity, or text are retained.
nonisolated struct DiagnosticAccessibilityReplacementProgress: Sendable, Equatable {
    var textWriteAttempted = false
    var selectionRestoration: DiagnosticPasteSelectionRestoration = .notNeeded
}

/// Classifies only an interrupting event's process relationship. The source PID and
/// application identity must never enter the diagnostic event or its serialized fields.
nonisolated enum DiagnosticPasteInterruptionOrigin: String, Sendable, CaseIterable {
    case unspecified
    case ownProcess = "own_process"
    case otherProcess = "other_process"
}

/// Content-free classifications of asynchronous selection proof, without ranges or text.
nonisolated enum DiagnosticSelectionPhase: String, Sendable, CaseIterable {
    case originalValidation = "original_validation"
    case selectionRequest = "selection_request"
    case confirmation
    case finalValidation = "final_validation"
}

nonisolated enum DiagnosticSelectionObservation: String, Sendable, CaseIterable {
    case notRead = "not_read"
    case original
    case replacement
    case rangeChanged = "range_changed"
    case textChanged = "text_changed"
    case unavailable
}

nonisolated struct DiagnosticSelectionConfirmation: Equatable, Sendable {
    var phase: DiagnosticSelectionPhase = .originalValidation
    var observation: DiagnosticSelectionObservation = .notRead
    var writeAttempted = false
    var polls = 0
    var waitMilliseconds: Int64 = 0
}

/// Content-free progress for a single aggregate paste record. Counts describe attempted
/// synthetic deletes, never proof that the receiving app deleted that many characters.
nonisolated struct DiagnosticPasteProgress: Sendable, Equatable {
    var stage: DiagnosticPasteStage = .preflight
    var reason: DiagnosticPasteReason = .none
    var plannedDeletes: Int = 0
    var deleteAttempts: Int = 0
    var pastePosted = false
    // A nil transport preserves the complete progress schema of retained older builds.
    var transport: DiagnosticPasteTransport? = nil
    var selection: DiagnosticPasteSelection = .unavailable
    var selectionRestoration: DiagnosticPasteSelectionRestoration = .notNeeded
    var interruptionOrigin: DiagnosticPasteInterruptionOrigin? = nil
    var accessibilityOutcome: DiagnosticPasteAccessibilityOutcome? = nil
    var selectionConfirmation: DiagnosticSelectionConfirmation? = nil
}

nonisolated enum DiagnosticMetricKind: String, Codable, Sendable {
    case crash
    case hang
    case cpuException = "cpu_exception"
    case diskWriteException = "disk_write_exception"
}

nonisolated enum DiagnosticMaintenanceAction: String, Codable, Sendable {
    case exportStarted = "export_started"
    case exportCompleted = "export_completed"
    case exportFailed = "export_failed"
    case retentionPruned = "retention_pruned"
    case legacyAuditMigrated = "legacy_audit_migrated"
    case legacyAuditMigrationFailed = "legacy_audit_migration_failed"
}

/// JSON values are created only by the closed event mapping below and by the
/// allow-listing MetricKit sanitizer in the app backend.
nonisolated indirect enum DiagnosticJSONValue: Encodable, Equatable, Sendable {
    case string(String)
    case integer(Int64)
    case unsigned(UInt64)
    case double(Double)
    case boolean(Bool)
    case array([DiagnosticJSONValue])
    case object([String: DiagnosticJSONValue])
    case null

    func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        switch self {
        case .string(let value): try container.encode(value)
        case .integer(let value): try container.encode(value)
        case .unsigned(let value): try container.encode(value)
        case .double(let value): try container.encode(value)
        case .boolean(let value): try container.encode(value)
        case .array(let value): try container.encode(value)
        case .object(let value): try container.encode(value)
        case .null: try container.encodeNil()
        }
    }
}

nonisolated struct DiagnosticAppContext: Equatable, Sendable {
    let version: String
    let build: String
    let bundleIdentifier: String
    let platform: String
    let operatingSystem: String
    let architecture: String
    let cloudEnvironment: DiagnosticCloudEnvironment
    let syncEnabled: Bool
}

nonisolated struct DiagnosticSyncRound: Equatable, Sendable {
    var durationMilliseconds: Int64
    var downloaded: Int
    var uploaded: Int
    var merged: Int
    var deferred: Int
    var quarantined: Int
    var fullResync: Bool

    init(
        durationMilliseconds: Int64,
        downloaded: Int = 0,
        uploaded: Int = 0,
        merged: Int = 0,
        deferred: Int = 0,
        quarantined: Int = 0,
        fullResync: Bool = false
    ) {
        self.durationMilliseconds = durationMilliseconds
        self.downloaded = downloaded
        self.uploaded = uploaded
        self.merged = merged
        self.deferred = deferred
        self.quarantined = quarantined
        self.fullResync = fullResync
    }
}

nonisolated struct DiagnosticMetric: Equatable, Sendable {
    let kind: DiagnosticMetricKind
    let durationMilliseconds: Int64?
    let primaryValue: Double?
    let exceptionType: Int64?
    let exceptionCode: Int64?
    let signal: Int64?
    let callStack: DiagnosticJSONValue?
    let wasTruncated: Bool
}

nonisolated struct DiagnosticExportManifest: Equatable, Sendable {
    let app: DiagnosticAppContext
    let exportedAt: String
    let oldestEntryAt: String?
    let newestEntryAt: String?
    let fileCount: Int
    let byteCount: UInt64
    let skippedTrailingLines: Int
}

/// Closed vocabulary for every value that can reach persistent diagnostics.
nonisolated enum DiagnosticEvent: Equatable, Sendable {
    case appStarted(DiagnosticAppContext)
    case lifecycle(DiagnosticLifecycle)
    case storageFailure(
        area: DiagnosticStorageArea,
        operation: DiagnosticStorageOperation,
        failure: DiagnosticFailure,
        attempt: Int?
    )
    case storageState(area: DiagnosticStorageArea, state: DiagnosticStorageState, value: Int?)
    case libraryMerge(conflictCopies: Int, keywordCollisions: Int)
    case syncTriggered(DiagnosticSyncTrigger)
    case syncState(DiagnosticSyncState, haltReason: DiagnosticSyncHaltReason?)
    case syncRound(DiagnosticSyncRound)
    case cloudSignIn(
        stage: DiagnosticCloudSignInStage,
        outcome: DiagnosticCloudSignInOutcome,
        durationMilliseconds: Int64,
        storedSessionPresent: Bool?,
        reason: DiagnosticCloudSignInReason?,
        failure: DiagnosticFailure?
    )
    case cloudSignInRequest(
        endpoint: DiagnosticCloudSignInEndpoint,
        outcome: DiagnosticCloudSignInRequestOutcome,
        durationMilliseconds: Int64,
        httpStatus: Int?,
        reason: DiagnosticCloudSignInReason?,
        failure: DiagnosticFailure?
    )
    case cloudSignInPresentationAnchor(available: Bool)
    /// One record per attempt to replace a Git library's keys, when it ends.
    case gitKeyRotation(
        outcome: DiagnosticGitKeyRotationOutcome,
        reason: DiagnosticGitKeyRotationReason?,
        attempts: Int,
        durationMilliseconds: Int64
    )
    /// One record per attempt to link an Android phone, when it ends, and one when a file
    /// left in iCloud could not be, or was, removed.
    case phoneLink(DiagnosticPhoneLink)
    case cloudKitFailure(operation: DiagnosticCloudOperation, failure: DiagnosticFailure)
    case cloudKitBatchSplit(recordCount: Int)
    case cloudKitRecordsIgnored(count: Int)
    case cloudKitSyncEvent(
        kind: DiagnosticCloudSyncEventKind,
        recordCount: Int,
        fetchDepth: Int,
        submitActive: Bool,
        fullResync: Bool,
        generationSealed: Bool
    )
    case cloudKitSchedulerTransition(
        action: DiagnosticCloudSchedulerAction,
        reason: DiagnosticCloudSchedulerReason?,
        fullResync: Bool,
        pendingGenerationCount: Int,
        unreadyGenerationCount: Int
    )
    case vaultAction(DiagnosticVaultAction, count: Int?)
    case secureReveal(keyword: DiagnosticKeyword, outcome: DiagnosticSecureRevealOutcome, caller: DiagnosticCallerClass)
    case secureEditorTransition(
        surface: DiagnosticSecureEditorSurface,
        from: DiagnosticSecureEditorState,
        to: DiagnosticSecureEditorState,
        reason: DiagnosticSecureEditorReason,
        vaultState: DiagnosticVaultState
    )
    case suggestionAnchor(
        source: DiagnosticSuggestionAnchorSource,
        reason: DiagnosticSuggestionAnchorReason,
        durationMilliseconds: Int64
    )
    case expansionAccessibility(
        operation: DiagnosticExpansionAXOperation,
        outcome: DiagnosticExpansionAXOutcome,
        stateBefore: DiagnosticExpansionContextState,
        stateAfter: DiagnosticExpansionContextState,
        stage: DiagnosticExpansionAXStage?,
        failure: DiagnosticExpansionAXFailure?,
        axErrorCode: Int?,
        queryLength: Int
    )
    /// A terminal direct Accessibility result; fallback attempts are reported with pasteDelivery.
    case accessibilityReplacement(
        outcome: DiagnosticPasteAccessibilityOutcome,
        durationMilliseconds: Int64,
        progress: DiagnosticAccessibilityReplacementProgress? = nil
    )
    case pasteDelivery(
        outcome: DiagnosticPasteOutcome,
        restoration: DiagnosticPasteboardRestoration,
        durationMilliseconds: Int64,
        hadFingerprint: Bool,
        progress: DiagnosticPasteProgress? = nil
    )
    case pasteboardRecovery(outcome: DiagnosticPasteboardRestoration)
    case securePaste(
        stage: DiagnosticSecurePasteStage,
        outcome: DiagnosticSecurePasteOutcome,
        target: DiagnosticSecurePasteTarget,
        transport: DiagnosticSecurePasteTransport,
        reason: DiagnosticSecurePasteReason,
        attempts: Int,
        durationMilliseconds: Int64,
        axErrorCode: Int?,
        failure: DiagnosticFailure?,
        handoff: DiagnosticPasteHandoffProgress? = nil
    )
    case metricKit(DiagnosticMetric)
    case diagnosticsMaintenance(DiagnosticMaintenanceAction, count: Int?)
    case diagnosticsManifest(DiagnosticExportManifest)

    var category: DiagnosticCategory {
        switch self {
        case .appStarted, .lifecycle: .app
        case .storageFailure, .storageState, .libraryMerge: .persistence
        case .syncTriggered, .syncState, .syncRound,
             .cloudSignIn, .cloudSignInRequest, .cloudSignInPresentationAnchor,
             .gitKeyRotation, .phoneLink: .sync
        case .cloudKitFailure, .cloudKitBatchSplit, .cloudKitRecordsIgnored,
             .cloudKitSyncEvent, .cloudKitSchedulerTransition: .cloudKit
        case .vaultAction, .secureReveal, .secureEditorTransition: .vault
        case .suggestionAnchor: .performance
        case .expansionAccessibility, .accessibilityReplacement,
             .pasteDelivery, .pasteboardRecovery, .securePaste: .integration
        case .metricKit: .metricKit
        case .diagnosticsMaintenance, .diagnosticsManifest: .diagnostics
        }
    }

    var name: String {
        switch self {
        case .appStarted: "app_started"
        case .lifecycle: "app_lifecycle"
        case .storageFailure: "storage_failure"
        case .storageState: "storage_state"
        case .libraryMerge: "library_merge"
        case .syncTriggered: "sync_triggered"
        case .syncState: "sync_state"
        case .syncRound: "sync_round"
        case .cloudSignIn: "cloud_sign_in"
        case .cloudSignInRequest: "cloud_sign_in_request"
        case .cloudSignInPresentationAnchor: "cloud_sign_in_presentation_anchor"
        case .gitKeyRotation: "git_key_rotation"
        case .phoneLink: "phone_link"
        case .cloudKitFailure: "cloudkit_failure"
        case .cloudKitBatchSplit: "cloudkit_batch_split"
        case .cloudKitRecordsIgnored: "cloudkit_records_ignored"
        case .cloudKitSyncEvent: "cloudkit_sync_event"
        case .cloudKitSchedulerTransition: "cloudkit_scheduler_transition"
        case .vaultAction: "vault_action"
        case .secureReveal: "secure_reveal"
        case .secureEditorTransition: "secure_editor_transition"
        case .suggestionAnchor: "suggestion_anchor"
        case .expansionAccessibility: "expansion_accessibility"
        case .accessibilityReplacement: "accessibility_replacement"
        case .pasteDelivery: "paste_delivery"
        case .pasteboardRecovery: "pasteboard_recovery"
        case .securePaste: "secure_paste"
        case .metricKit: "metrickit_diagnostic"
        case .diagnosticsMaintenance: "diagnostics_maintenance"
        case .diagnosticsManifest: "diagnostics_manifest"
        }
    }

    var defaultLevel: DiagnosticLevel {
        switch self {
        case .securePaste(_, .failed, _, _, _, _, _, _, _, _),
             .securePaste(_, .ambiguous, _, _, _, _, _, _, _, _):
            .warning
        case .cloudSignIn(_, .failed, _, _, _, _),
             .cloudSignInRequest(_, .failed, _, _, _, _),
             .cloudSignInPresentationAnchor(false):
            .error
        case .storageFailure, .cloudKitFailure:
            .error
        // The repository and this device may disagree about the library's keys.
        case .gitKeyRotation(.replacedNotSaved, _, _, _), .gitKeyRotation(.uncertain, _, _, _):
            .error
        case .gitKeyRotation(.notReplaced, _, _, _):
            .warning
        case .phoneLink(let link) where link.outcome == .failed || link.outcome == .notRemoved:
            .warning
        case .expansionAccessibility:
            .debug
        case .accessibilityReplacement(let outcome, _, _):
            outcome == .delivered ? .info : .warning
        case .pasteDelivery(_, .pending, _, _, _), .pasteboardRecovery(.pending):
            .error
        case .pasteDelivery(let outcome, _, _, _, _):
            outcome == .textObserved || outcome == .dispatched ? .info : .warning
        case .syncState(.halted, _):
            .fault
        case .storageState(_, .versionTooNew, _),
             .storageState(_, .readOnly, _),
             .storageState(_, .degraded, _),
             .cloudKitRecordsIgnored,
             .diagnosticsMaintenance(.legacyAuditMigrationFailed, _):
            .warning
        default:
            .info
        }
    }

    var requiresSynchronousWrite: Bool {
        switch self {
        // Preserve the last boundary before a native browser/presentation failure,
        // and terminal failures, without synchronously writing normal progress.
        case .cloudSignIn(.browserStart, .entered, _, _, _, _),
             .cloudSignIn(_, .failed, _, _, _, _),
             .cloudSignInPresentationAnchor(false):
            true
        case .storageFailure,
             .cloudKitFailure,
             .syncState(.halted, _),
             .secureReveal,
             .metricKit:
            true
        case .gitKeyRotation(.replacedNotSaved, _, _, _), .gitKeyRotation(.uncertain, _, _, _):
            true
        // Often written while the app quits, and it says that sealed keys are in iCloud.
        case .phoneLink(let link) where link.outcome == .notRemoved:
            true
        case .pasteDelivery(_, .pending, _, _, _), .pasteboardRecovery(.pending):
            true
        case .secureEditorTransition(_, let from, let to, _, _):
            from == .presentingPlaintext
                || from == .protectedPlaintext
                || to == .protectedPlaintext
                || to == .failedClosed
        default:
            false
        }
    }

    var fields: [String: DiagnosticJSONValue] {
        switch self {
        case .securePaste(let stage, let outcome, let target, let transport, let reason,
                          let attempts, let duration, let axErrorCode, let failure, let handoff):
            var fields: [String: DiagnosticJSONValue] = [
                "stage": .string(stage.rawValue), "outcome": .string(outcome.rawValue),
                "target": .string(target.rawValue), "transport": .string(transport.rawValue),
                "reason": .string(reason.rawValue),
                "attempts": .integer(Int64(min(max(attempts, 0), 16))),
                "duration_ms": .integer(min(max(duration, 0), 600_000)),
            ]
            if let axErrorCode { fields["ax_error_code"] = .integer(Int64(Int32(clamping: axErrorCode))) }
            if let failure { fields.merge(failure.fields) { _, new in new } }
            if stage == .handoff, let handoff { fields.merge(handoff.fields) { _, new in new } }
            return fields
        case .appStarted(let app):
            return app.fields
        case .lifecycle(let state):
            return ["state": .string(state.rawValue)]
        case .storageFailure(let area, let operation, let failure, let attempt):
            var fields = failure.fields
            fields["area"] = .string(area.rawValue)
            fields["operation"] = .string(operation.rawValue)
            if let attempt { fields["attempt"] = .integer(Int64(attempt)) }
            return fields
        case .storageState(let area, let state, let value):
            var fields: [String: DiagnosticJSONValue] = [
                "area": .string(area.rawValue),
                "state": .string(state.rawValue),
            ]
            if let value { fields["value"] = .integer(Int64(value)) }
            return fields
        case .libraryMerge(let conflictCopies, let keywordCollisions):
            return [
                "conflict_copies": .integer(Int64(conflictCopies)),
                "keyword_collisions": .integer(Int64(keywordCollisions)),
            ]
        case .syncTriggered(let trigger):
            return ["trigger": .string(trigger.rawValue)]
        case .syncState(let state, let haltReason):
            var fields: [String: DiagnosticJSONValue] = ["state": .string(state.rawValue)]
            if let haltReason { fields["halt_reason"] = .string(haltReason.rawValue) }
            return fields
        case .syncRound(let round):
            return [
                "duration_ms": .integer(round.durationMilliseconds),
                "downloaded": .integer(Int64(round.downloaded)),
                "uploaded": .integer(Int64(round.uploaded)),
                "merged": .integer(Int64(round.merged)),
                "deferred": .integer(Int64(round.deferred)),
                "quarantined": .integer(Int64(round.quarantined)),
                "full_resync": .boolean(round.fullResync),
            ]
        case .cloudSignIn(let stage, let outcome, let duration, let present, let reason, let failure):
            var fields = failure?.fields ?? [:]
            fields["stage"] = .string(stage.rawValue)
            fields["outcome"] = .string(outcome.rawValue)
            fields["duration_ms"] = .integer(min(max(0, duration), 86_400_000))
            if let present { fields["stored_session_present"] = .boolean(present) }
            if let reason { fields["reason"] = .string(reason.rawValue) }
            return fields
        case .cloudSignInRequest(let endpoint, let outcome, let duration, let status, let reason, let failure):
            var fields = failure?.fields ?? [:]
            fields["endpoint"] = .string(endpoint.rawValue)
            fields["outcome"] = .string(outcome.rawValue)
            fields["duration_ms"] = .integer(min(max(0, duration), 86_400_000))
            if let status, (100...599).contains(status) { fields["http_status"] = .integer(Int64(status)) }
            if let reason { fields["reason"] = .string(reason.rawValue) }
            return fields
        case .cloudSignInPresentationAnchor(let available):
            return ["available": .boolean(available)]
        case .gitKeyRotation(let outcome, let reason, let attempts, let duration):
            var fields: [String: DiagnosticJSONValue] = [
                "outcome": .string(outcome.rawValue),
                "attempts": .integer(Int64(min(max(attempts, 0), 16))),
                "duration_ms": .integer(min(max(0, duration), 86_400_000)),
            ]
            if let reason { fields["reason"] = .string(reason.rawValue) }
            return fields
        case .phoneLink(let link):
            var fields: [String: DiagnosticJSONValue] = [
                "outcome": .string(link.outcome.rawValue),
                "code_shown": .boolean(link.codeShown),
                "duration_ms": .integer(min(max(0, link.durationMilliseconds), 86_400_000)),
            ]
            if let reason = link.reason { fields["reason"] = .string(reason.rawValue) }
            if let hasVault = link.hasVault { fields["has_vault"] = .boolean(hasVault) }
            if let failure = link.failure { fields.merge(failure.fields) { current, _ in current } }
            return fields
        case .cloudKitFailure(let operation, let failure):
            var fields = failure.fields
            fields["operation"] = .string(operation.rawValue)
            return fields
        case .cloudKitBatchSplit(let recordCount):
            return ["record_count": .integer(Int64(recordCount))]
        case .cloudKitRecordsIgnored(let count):
            return ["count": .integer(Int64(count))]
        case .cloudKitSyncEvent(
            let kind,
            let recordCount,
            let fetchDepth,
            let submitActive,
            let fullResync,
            let generationSealed
        ):
            return [
                "kind": .string(kind.rawValue),
                "record_count": .integer(Int64(max(0, recordCount))),
                "fetch_depth": .integer(Int64(max(0, fetchDepth))),
                "submit_active": .boolean(submitActive),
                "full_resync": .boolean(fullResync),
                "generation_sealed": .boolean(generationSealed),
            ]
        case .cloudKitSchedulerTransition(
            let action,
            let reason,
            let fullResync,
            let pendingGenerationCount,
            let unreadyGenerationCount
        ):
            var fields: [String: DiagnosticJSONValue] = [
                "action": .string(action.rawValue),
                "full_resync": .boolean(fullResync),
                "pending_generation_count": .integer(
                    Int64(max(0, pendingGenerationCount))),
                "unready_generation_count": .integer(
                    Int64(max(0, unreadyGenerationCount))),
            ]
            if let reason { fields["reason"] = .string(reason.rawValue) }
            return fields
        case .vaultAction(let action, let count):
            var fields: [String: DiagnosticJSONValue] = ["action": .string(action.rawValue)]
            if let count { fields["count"] = .integer(Int64(count)) }
            return fields
        case .secureReveal(let keyword, let outcome, let caller):
            return [
                "keyword": .string(keyword.value),
                "keyword_truncated": .boolean(keyword.wasTruncated),
                "outcome": .string(outcome.rawValue),
                "caller": .string(caller.rawValue),
            ]
        case .secureEditorTransition(let surface, let from, let to, let reason, let vaultState):
            return [
                "surface": .string(surface.rawValue),
                "from_state": .string(from.rawValue),
                "to_state": .string(to.rawValue),
                "reason": .string(reason.rawValue),
                "vault_state": .string(vaultState.rawValue),
            ]
        case .suggestionAnchor(let source, let reason, let durationMilliseconds):
            return [
                "source": .string(source.rawValue),
                "reason": .string(reason.rawValue),
                "duration_ms": .integer(durationMilliseconds),
            ]
        case .expansionAccessibility(
            let operation,
            let outcome,
            let stateBefore,
            let stateAfter,
            let stage,
            let failure,
            let axErrorCode,
            let queryLength
        ):
            var fields: [String: DiagnosticJSONValue] = [
                "operation": .string(operation.rawValue),
                "outcome": .string(outcome.rawValue),
                "state_before": .string(stateBefore.rawValue),
                "state_after": .string(stateAfter.rawValue),
                "query_length": .integer(Int64(max(0, queryLength))),
            ]
            if let stage { fields["stage"] = .string(stage.rawValue) }
            if let failure { fields["failure"] = .string(failure.rawValue) }
            if let axErrorCode { fields["ax_error_code"] = .integer(Int64(axErrorCode)) }
            return fields
        case .accessibilityReplacement(let outcome, let duration, let progress):
            var fields: [String: DiagnosticJSONValue] = [
                "outcome": .string(outcome.rawValue),
                "duration_ms": .integer(min(600_000, max(0, duration))),
            ]
            if let progress {
                fields["text_write_attempted"] = .boolean(progress.textWriteAttempted)
                fields["selection_restoration"] = .string(progress.selectionRestoration.rawValue)
            }
            return fields
        case .pasteDelivery(let outcome, let restoration, let duration, let hadFingerprint, let progress):
            var fields: [String: DiagnosticJSONValue] = [
                "outcome": .string(outcome.rawValue),
                "restoration": .string(restoration.rawValue),
                "duration_ms": .integer(min(600_000, max(0, duration))),
                "had_fingerprint": .boolean(hadFingerprint),
            ]
            if let progress {
                fields["stage"] = .string(progress.stage.rawValue)
                fields["reason"] = .string(progress.reason.rawValue)
                fields["planned_deletes"] = .integer(Int64(min(10_000, max(0, progress.plannedDeletes))))
                fields["delete_attempts"] = .integer(Int64(min(10_000, max(0, progress.deleteAttempts))))
                fields["paste_posted"] = .boolean(progress.pastePosted)
                if let transport = progress.transport {
                    fields["transport"] = .string(transport.rawValue)
                    fields["selection"] = .string(progress.selection.rawValue)
                    fields["selection_restoration"] = .string(progress.selectionRestoration.rawValue)
                }
                if let origin = progress.interruptionOrigin {
                    fields["interruption_origin"] = .string(origin.rawValue)
                }
                if let outcome = progress.accessibilityOutcome {
                    fields["ax_replacement_outcome"] = .string(outcome.rawValue)
                }
                if let confirmation = progress.selectionConfirmation, progress.transport == .selectionPaste {
                    fields["selection_phase"] = .string(confirmation.phase.rawValue)
                    fields["selection_observation"] = .string(confirmation.observation.rawValue)
                    fields["selection_write_attempted"] = .boolean(confirmation.writeAttempted)
                    fields["selection_polls"] = .integer(Int64(min(40, max(0, confirmation.polls))))
                    fields["selection_wait_ms"] = .integer(min(600_000, max(0, confirmation.waitMilliseconds)))
                }
            }
            return fields
        case .pasteboardRecovery(let outcome):
            return ["outcome": .string(outcome.rawValue)]
        case .metricKit(let metric):
            var fields: [String: DiagnosticJSONValue] = [
                "kind": .string(metric.kind.rawValue),
                "truncated": .boolean(metric.wasTruncated),
            ]
            if let value = metric.durationMilliseconds { fields["duration_ms"] = .integer(value) }
            if let value = metric.primaryValue, value.isFinite { fields["value"] = .double(value) }
            if let value = metric.exceptionType { fields["exception_type"] = .integer(value) }
            if let value = metric.exceptionCode { fields["exception_code"] = .integer(value) }
            if let value = metric.signal { fields["signal"] = .integer(value) }
            if let value = metric.callStack { fields["call_stack"] = value }
            return fields
        case .diagnosticsMaintenance(let action, let count):
            var fields: [String: DiagnosticJSONValue] = ["action": .string(action.rawValue)]
            if let count { fields["count"] = .integer(Int64(count)) }
            return fields
        case .diagnosticsManifest(let manifest):
            var fields = manifest.app.fields
            fields["exported_at"] = .string(manifest.exportedAt)
            fields["oldest_entry_at"] = manifest.oldestEntryAt.map(DiagnosticJSONValue.string) ?? .null
            fields["newest_entry_at"] = manifest.newestEntryAt.map(DiagnosticJSONValue.string) ?? .null
            fields["file_count"] = .integer(Int64(manifest.fileCount))
            fields["byte_count"] = .unsigned(manifest.byteCount)
            fields["skipped_trailing_lines"] = .integer(Int64(manifest.skippedTrailingLines))
            return fields
        }
    }
}

nonisolated private extension DiagnosticFailure {
    var fields: [String: DiagnosticJSONValue] {
        [
            "error_family": .string(family.rawValue),
            "error_code": .integer(Int64(code)),
        ]
    }
}

nonisolated private extension DiagnosticAppContext {
    var fields: [String: DiagnosticJSONValue] {
        [
            "app_version": .string(version),
            "app_build": .string(build),
            "bundle_id": .string(bundleIdentifier),
            "platform": .string(platform),
            "os": .string(operatingSystem),
            "architecture": .string(architecture),
            "cloud_environment": .string(cloudEnvironment.rawValue),
            "sync_enabled": .boolean(syncEnabled),
        ]
    }
}

nonisolated struct DiagnosticRecord: Encodable, Equatable, Sendable {
    static let schemaVersion = 1

    let schema: Int
    let timestamp: String
    let elapsedMilliseconds: Int64
    let sessionIdentifier: String
    let sequence: UInt64
    let level: DiagnosticLevel
    let category: DiagnosticCategory
    let event: String
    let fields: [String: DiagnosticJSONValue]

    init(
        event: DiagnosticEvent,
        timestamp: String,
        elapsedMilliseconds: Int64,
        sessionIdentifier: String,
        sequence: UInt64,
        level: DiagnosticLevel? = nil
    ) {
        schema = Self.schemaVersion
        self.timestamp = timestamp
        self.elapsedMilliseconds = max(0, elapsedMilliseconds)
        self.sessionIdentifier = sessionIdentifier
        self.sequence = sequence
        self.level = level ?? event.defaultLevel
        category = event.category
        self.event = event.name
        fields = event.fields
    }

    private enum CodingKeys: String, CodingKey {
        case schema
        case timestamp
        case elapsedMilliseconds = "elapsed_ms"
        case sessionIdentifier = "session_id"
        case sequence
        case level
        case category
        case event
        case fields
    }

    func jsonLine() throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
        var data = try encoder.encode(self)
        data.append(0x0A)
        return data
    }
}

nonisolated protocol DiagnosticsSink: AnyObject, Sendable {
    func emit(_ event: DiagnosticEvent, level: DiagnosticLevel, synchronous: Bool)
    func flush()
}

nonisolated private final class DiagnosticsRegistry: @unchecked Sendable {
    private let lock = NSLock()
    private var sink: (any DiagnosticsSink)?

    func install(_ newSink: (any DiagnosticsSink)?) {
        lock.lock()
        sink = newSink
        lock.unlock()
    }

    func emit(_ event: DiagnosticEvent, level: DiagnosticLevel, synchronous: Bool) {
        lock.lock()
        let current = sink
        lock.unlock()
        current?.emit(event, level: level, synchronous: synchronous)
    }

    func flush() {
        lock.lock()
        let current = sink
        lock.unlock()
        current?.flush()
    }
}

nonisolated enum Diagnostics {
    private static let registry = DiagnosticsRegistry()

    static func install(_ sink: (any DiagnosticsSink)?) {
        registry.install(sink)
    }

    static func record(_ event: DiagnosticEvent) {
        registry.emit(
            event,
            level: event.defaultLevel,
            synchronous: event.requiresSynchronousWrite)
    }

    static func flush() {
        registry.flush()
    }
}
