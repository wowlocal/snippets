# Snippets repository guidance

These instructions apply to the whole repository.

## Product and target layout

- `Snippets` is the native AppKit macOS app. Its deployment target is macOS 14.0
  (Sonoma); `snippets-cli`, the macOS tests and `CorePackage` use the same minimum.
  APIs newer than 14.0 need `#available` with a working fallback (Writing Tools and
  math completion in `SnippetContentTextView`, the sync status subtitle in the More
  menu). iCloud sync is macOS 15 and later only: the CloudKit transport types are
  `@available(macOS 15.0, *)`, and on macOS 14 `SyncBackendSelectionStore.iCloudSyncAvailable`
  is false, so iCloud is not offered, Settings and the More menu lead to Git, and an
  iCloud selection left as the default fails with `iCloudUnavailable` instead of
  starting. Do not use `String(validating:as:)` in shared code: it needs macOS 15.
  Debug uses `com.khm.snippets.debug`; Release uses `com.khm.snippets`.
- `Snippets iOS` is the native UIKit universal app in `snippets-ios/`. Its deployment
  target is iOS/iPadOS 26.0 and `TARGETED_DEVICE_FAMILY` is `1,2`. It is not Catalyst
  and it is not a SwiftUI wrapper around the Mac app. iPad keeps the keyboard-oriented
  split-view UI; iPhone uses the touch-first library and editor. Debug uses
  `com.khm.snippets.debug`; Release uses `com.khm.snippets`.
- `snippets-ios-tests/` contains the iOS unit tests and `snippets-ios-uitests/` contains
  the UI smoke tests. The shared scheme is `Snippets iOS`.
- Shared model, persistence, merge, sync, and vault code lives under `snippets/Core/`,
  `snippets/Sync/`, `snippets/Vault/`, and `snippets/SnippetStore.swift`. Keep shared
  files free of unconditional AppKit or macOS-only APIs. Gate unavoidable differences
  with `#if os(macOS)` / `#if os(iOS)` and keep UI code in the platform target.
- CloudKit implementation files remain app-target code. Do not move CloudKit imports
  into `snippets/Core/`: that core also builds in `CorePackage` and in the entitlement-free
  `snippets-cli` executable.
- `SnippetStore(configuration: .iOS)` intentionally starts with an empty library and
  does not run the Mac app's external-filesystem observer. Do not seed sample content on
  iOS; a fresh install must be able to fetch the remote library without looking like it
  authored a local record.
- Both apps use `SnippetStorageLocations`. On macOS the normal root is
  `~/Library/Application Support/SnippetsClone`; on iOS it is the same relative path
  inside the app data container. `SNIPPETS_SUPPORT_DIR` is a test-only override. Never
  point tests at the user's live support directory.
- A Debug app on any other library folder is a test copy (`TestCopyIsolation`, decided
  once at launch): it has keychain items and sync preferences of its own per folder, and
  macOS cannot show a keychain window for it. On the normal folder every item keeps its
  exact name, so never rename a service. Make all keychain calls through
  `KeychainItemOperations.live`. A test copy finds no iCloud sync key and makes its own
  when sync is switched on, so do not connect one to an iCloud account that holds a real
  library.
- macOS tests run inside the whole app, on somebody's Mac. `HostedTestProcess` (DEBUG)
  gives that process an in-memory keychain, a scratch library and no sync, and forbids
  macOS to show a keychain window. Every `SecItem` call must therefore go through
  `KeychainItemOperations.live`; `HostedTestIsolationTests` fails on any other.

`docs/cloud-sync.md` still contains valuable protocol and safety rationale, but its
phase/status table predates the CloudKit transport and iOS target. The code is now the
authority for implementation status: CloudKit sync and the universal iOS app are implemented.

## Verification commands

Run the checks that cover the layer changed. Before merging cross-platform shared-code
changes, run all of these from the repository root:

```sh
swift test --package-path CorePackage

xcodebuild \
  -project Snippets.xcodeproj \
  -scheme Snippets \
  -configuration Debug \
  -destination 'platform=macOS,arch=arm64' \
  -derivedDataPath /tmp/snippets-macos-derived \
  CODE_SIGNING_ALLOWED=NO \
  build

xcodebuild \
  -project Snippets.xcodeproj \
  -scheme 'Snippets iOS' \
  -configuration Debug \
  -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath /tmp/snippets-ios-derived \
  CODE_SIGNING_ALLOWED=NO \
  build
```

Run the iOS unit and UI tests on available iPhone and iPad simulators:

```sh
xcrun simctl list devices available

xcodebuild \
  -project Snippets.xcodeproj \
  -scheme 'Snippets iOS' \
  -configuration Debug \
  -destination 'platform=iOS Simulator,id=<IPHONE_SIMULATOR_UDID>' \
  -derivedDataPath /tmp/snippets-iphone-tests-derived \
  CODE_SIGNING_ALLOWED=NO \
  test

xcodebuild \
  -project Snippets.xcodeproj \
  -scheme 'Snippets iOS' \
  -configuration Debug \
  -destination 'platform=iOS Simulator,id=<IPAD_SIMULATOR_UDID>' \
  -derivedDataPath /tmp/snippets-ipad-tests-derived \
  CODE_SIGNING_ALLOWED=NO \
  test
```

The UI test launches with `--ui-testing-reset`; that redirects storage to a temporary
directory and disables sync. Preserve those safeguards in future UI tests.

The iPad MVP has also been smoke-tested on an 11-inch M4 iPad Pro running iPadOS 26.6.
Do not commit a physical device's identifiers; discover them for each installation.

## Signing identities and entitlements

- The Apple development team is `H8QG3CBM96`.
- Both platforms use CloudKit container `iCloud.com.khm.snippets` and keychain access
  group `$(AppIdentifierPrefix)com.khm.snippets`.
- macOS entitlements live in `snippets/Snippets.entitlements`. iOS entitlements live in
  `snippets-ios/Snippets-iOS.entitlements`.
- The iOS entitlement explicitly sets
  `com.apple.developer.icloud-container-environment` to `Production`. Keep it present for
  builds intended to read the user's real library.
- The Mac source entitlement does not name an environment. The supported macOS archive
  and export flow in `Distribution/common.sh` uses `xcodebuild -exportArchive`; that step
  injects the Production environment and embeds the correct Developer ID provisioning
  profile.
- Restricted iCloud and keychain entitlements require a matching provisioning profile.
  `codesign --verify --deep --strict` proves signature integrity but does not prove that
  the embedded profile authorizes the entitlements or contains the signing certificate.
- Do not manually re-sign an archived Mac app. A previous hand-rolled re-sign left an
  Apple Development profile inside a Developer ID-signed bundle; it passed `codesign`
  verification but AMFI killed it at launch. Use the archive/export helpers and retain
  `assert_provisioning_profile` plus the launch check in `Distribution/common.sh`.
- `Distribution/Release` publishes externally and requires a clean worktree and release
  credentials. Run it only when the user explicitly requests a release. Do not expose or
  commit `Distribution/.env`.

Inspect the entitlements of the artifact itself, not only the source plist:

```sh
codesign --verify --deep --strict /path/to/Snippets.app
codesign -d --entitlements :- /path/to/Snippets.app 2>&1
```

For a Production-connected iOS build, the second command must show all of:

- application identifier ending in `com.khm.snippets`;
- `iCloud.com.khm.snippets`;
- `com.apple.developer.icloud-services = CloudKit`;
- `com.apple.developer.icloud-container-environment = Production`;
- keychain group ending in `com.khm.snippets`.

## CloudKit and sync invariants

- `CloudKitTransport` uses the private database, custom zone `SnippetLibrary`, and record
  type `SnippetRecord`. Production schema changes are additive-only. Do not rename,
  remove, or retype the existing `rev`, `deleted`, or `blob` fields after Production has
  records.
- The explicit container identifier is required. `CKContainer.default()` would derive a
  container from the Debug bundle identifier and is not authorized for this app.
- Wire payloads are encrypted before upload. The fixed `SyncKeyStore` account/scope is
  `sync-v1`; its material is stored through the synchronizable shared keychain group so
  Mac and iOS can decrypt the same records. Secure-snippet bodies remain separately
  sealed under their vault record keys.
- Sync is opt-in. The per-bundle UserDefaults key is `SnippetsICloudSyncEnabled`. With the
  preference absent, no CloudKit transport is created and `Sync/base.json` is absent.
- Both targets carry the APNs entitlement and iOS declares the `remote-notification`
  background mode. `CKSyncEngine` owns its CloudKit subscription and automatic scheduling;
  startup, foreground, explicit **Sync Now**, and a complete round every six hours remain.
  Between rounds `SyncCoordinator` asks `hasRemoteChanges()` every five minutes (iCloud only):
  one request that changes no state, disk or log when nothing changed, and never runs beside a
  round, during sleep, in the background, or in any state that is not at rest.
- `CKSyncEngine.fetchChanges()` makes no request unless a push told the engine about a
  change. Every explicit fetch must therefore also read the zone's change feed itself
  (`docs/cloud-sync.md`, "Asking the server without a push"). Store the records before
  the token, drop an answer that overlapped CKSyncEngine's work or a submission, and
  verify the account before storing it. The token stays in `Sync/cksync-zone-token.bin`:
  released apps halt on a checkpoint with a new field or schema.
- `Sync/base.json` schema 3 binds every confirmed checkpoint to an opaque hash of the
  explicit container, private-database scope, actual signed CloudKit environment, and
  current `CKContainer.userRecordID()`. The raw user record name is never persisted or
  logged. Resolve that binding before reading local library state or entering the data
  plane, and revalidate it around awaited CloudKit operations.
- A binding mismatch, or a meaningful legacy checkpoint with no binding, must enter the
  sticky account-review halt. The explicit resume path performs the journal-first reset
  that preserves current local intent while discarding old-scope cursors, offers, and CAS
  generations. An unrecognized signed CloudKit environment fails closed; never infer it
  from a scheme, configuration, bundle identifier, or source entitlement file. macOS
  reads the running task's entitlements and iOS device builds inspect the signed Mach-O
  once per transport lifetime. Simulator is the documented exception: its CloudKit
  environment is always Development and CloudKit itself enforces container authorization.
- CKSyncEngine state plus its ordered inbound generations are stored atomically in the
  fully encrypted `Sync/cksync-checkpoint.bin`. Its per-install key is non-synchronizable
  and device-only. Never log, export, or persist the opaque serialization in plaintext.
  A submit answer removes the same record from older inbox pages, and issued records are
  tracked per submission, never per CKSyncEngine send (`docs/cloud-sync.md`): either
  regression makes one device conflict with itself or reverts its text.
  `SyncJournal` remains the only outbound source of truth; tombstones are record saves,
  never CloudKit physical deletes. A remote zone deletion/reset is a review-required halt.

### Git sync transport

`snippets/Core/Git/` implements `GitSyncTransport`, serverless sync through any
git host (GitHub, GitLab, Gitea, GitVerse) over smart HTTP or SSH. It is compiled into both apps
and CorePackage, not `snippets-cli`. The app layer is `snippets/Sync/GitSyncSetup.swift`
(onboarding), `snippets/Sync/GitSyncKeyStore.swift` (per-library keys) and the Git
provider in `SyncBackendSelectionStore`; Settings UI is
`snippets/GitSyncSettingsViewController.swift` and
`snippets-ios/GitSyncSettingsViewController.swift`. New Core or Sync files must also be
added to the iOS target explicitly in the Xcode project. The design, repository layout,
key handling and failure codes are in `docs/git-sync.md`.

- The record version is the record file's git blob id; the cursor names the dataset and
  commit; the ref update (`old` → `new`) in receive-pack is the batch compare-and-swap.
  Do not replace any of these with timestamps, commit counts or host APIs.
- Never create, overwrite or force-push a branch implicitly. Only
  `initializeRepository()` creates one, and only when it is absent. A branch without the
  manifest marker is foreign data.
- Tombstones are record saves. A removed record file or replaced manifest is a
  `remoteDataReset` that requires review.
- Commits carry fixed authorship and only a record count. Never add device, account,
  path or other stable identifiers to commits, file names or failure details.
- The snapshot cache is disposable and content-addressed. Do not store credentials,
  cursors or plaintext there.
- Each Git library has its own key, bound to repository, branch and dataset id.
  `SyncKeyStore` must never mint one for Git; a missing key is `git_key_required`. The
  key is installed before the creating push, and coordinates and token are saved only
  after both the library and its key exist. Rewriting the active provider's
  coordinates must happen inside `withQuiescedCloudTransport`.
- The recovery code is shown once and never stored. Copy it only with the concealed
  markers (macOS) or as local-only, expiring (iOS). Never log it, the token, or the
  repository URL.
- A Git library owns its secure-snippet vault (`docs/git-sync.md`, "Secure snippets:
  the library's vault"). `keys/vault.json` (`GitSyncVault`) carries the vault's identity
  and its key wrapped under the library's recovery code; `createLibrary` publishes it
  and `connect` adopts it. Never wrap the vault key under the library key or anything
  else a device stores, never publish a passphrase wrap, and never let anything mint a
  vault while Git is the provider (`libraryVaultSetupRequired`): a second `kid` is a
  second crypto scope. A new recovery code replaces `keys/recovery.json` and
  `keys/vault.json` in one commit or neither. A device vault that is in use is never
  re-pointed at another `kid`; its key changes only by re-sealing every record in one
  write (`SecureSnippetStore.resealVault`).
- Keys are rotated by replacing the library, never in place (`docs/git-sync.md`,
  "Replacing the keys"): `GitSyncSetup.rotateKeys` puts a new dataset with a new
  library key, vault key and recovery code on the branch in one fast-forward commit
  (`GitSyncTransport.replaceLibrary`, manifest `schemaVersion` 2), pinned to the commit
  the engine last fetched. Store both new keys before the push, and forget them only
  when the repository proves it still holds the old library. Other devices stop with
  `git_library_replaced` and re-seal on reconnect (`resealIntoLibraryVault`). Re-seal
  only when a device follows the library Git was syncing to its replacement: any other
  vault in use may be shared with another provider's devices. Never delete a retired
  library key or vault key from a synchronizable Keychain tier: the deletion reaches
  the user's other devices before they reconnect.
- New Recovery Code and Replace Keys make their owner check inside `GitSyncSetup`:
  the vault unlock when a vault key is wrapped or re-sealed, otherwise the
  `authenticateOwner` the screen passes in. Never let a screen skip the prompt from
  display state. New Recovery Code rewraps only the library's published vault
  (`joinLibraryVault` first), and a vault is minted for an older library only after a
  sync round run at that moment.
- SSH reuses the same wire requests (`GitSSHClient`). macOS runs the system
  `/usr/bin/ssh` with `BatchMode=yes` and the user's agent, config and known_hosts;
  Snippets stores no SSH secret there and must never prompt, accept a host key, or
  pass `-o` options that override the user's identity choices. iOS uses SwiftNIO SSH
  (`snippets-ios/GitNIOSSHConnector.swift`) with one per-device P-256 key
  (`GitSSHDeviceIdentity`, Secure Enclave when available, never synced) and host keys
  trusted only after the user confirms the fingerprint; a changed key is never
  accepted silently. Repository identity is `GitRepositoryLocation.canonicalIdentity`
  (lowercase host + path, no scheme/user/port/`.git`), shared with Linux.
- SSH tests must pin ssh to a private config (`-F`), `known_hosts` and an agent on a
  short socket path set explicitly; never reach the user's real agent or keys. Use
  `GitSSHServer` / the fake `ssh` in `Tests/Core/GitTestServer.swift`.
- `snippets-linux/src/git_layout.rs`, `git_location.rs`, `git_recovery.rs` and
  `git_vault.rs` mirror `snippets/Core/Git/` byte for byte: manifest, README and record
  bytes, `canonicalIdentity`, key scope, digests, the recovery envelope, the vault file,
  and SSH value rules. Change both sides together and keep `cargo test --lib git_tests` passing
  on Linux.
- Linux uses the system git with a cleared environment. Never pass a token in
  argv, a URL or a file, never follow redirects, and never auto-accept SSH host
  keys. stderr is classified into closed codes and discarded.
- Linux live checks run on Omarchy: `tests/git-sync-live.sh` (loopback
  http-backend, plus private sshd and a throwaway key in a private ssh-agent on a
  short /tmp socket), `tests/git-sync-desktop-live.sh` and
  `tests/git-sync-cli-live.sh`. A fixture `gnome-keyring-daemon` must start only
  after `XDG_DATA_HOME` points inside the fixture. The harnesses fail if
  `~/.local/share/keyrings` changes.
- Keep polling cheap (`docs/git-sync.md`, "Cost and performance"): an idle round is
  one discovery request, incremental fetches send plain `have`s (only an empty cache
  asks for `deepen 1`), and macOS ssh shares connections. `GitIncrementalFetchTests`
  guards the first two; measure real hosts with `GitSyncHostBenchmarkTests` and
  `scripts/test-git-sync-hosted.sh owner/scratch-repo` (opt-in, writes to that repo).
- Automatic Git rounds are paced by the transport's `roundPacing` (`docs/git-sync.md`,
  "When a round runs"): a 30 s debounce after local changes capped at 120 s, polls and
  activations deferring to a waiting change, and a waiting change pushed when iOS
  backgrounds or macOS quits. Explicit actions (Sync Now, setup, recovery) are never
  paced, and the other providers declare no pacing; keep both true.
- A round's CPU-bound local work (projection, journal reconcile, base encoding) runs off
  the main actor (`currentSnapshotForRound`, `SyncEngine.offMainActor`); keep it there.
  An implementation must read the library before it first suspends, and a reconcile
  consumes only the UI deletion intents captured before that read.
  `GitSyncSettingsMacTests.testAGitRoundAgainstASlowHostLeavesTheMainThreadResponsive`
  guards the main thread.
- Each device pins the library mode (encrypted or plain text) the user agreed to.
  A manifest naming another mode stops sync with `git_library_mode_changed`; never
  follow a changed mode silently, and never give an encrypted library's transport the
  plain-text codec. A plain-text file's identity comes from the file alone (its
  hash-covered `sync` id), never from a device's history.
- iOS may tell the user that a host key matches the fingerprint GitHub, GitLab,
  Codeberg or Bitbucket publishes, but the user still confirms it. Update
  `GitSSHHostKeyStore.publishedFingerprints` only from the host's documentation,
  checked against a live scan.
- Plain `http://` is a test seam: loopback only, DEBUG only, behind
  `SNIPPETS_GIT_ALLOW_LOOPBACK_HTTP=1` or iOS `--ui-testing-reset`, whose launches keep
  Git keys and tokens in memory and reset the Git preferences.
- For changes to the Git provider, run `GitSyncSettingsMacTests` and
  `scripts/test-git-sync-integration.sh` (HTTPS, SSH and UI stages) in addition to the
  CorePackage tests.
- Tests run the real `git http-backend` through `Tests/Core/GitTestServer.swift`; keep
  new transport tests on that harness. Run CorePackage tests with `xcrun swift test`:
  the swiftly toolchain pinned by `.swift-version` cannot load CryptoKit from Xcode 27's
  SDK.

### Production versus Development

This distinction is easy to miss and produces a convincing false success:

- An app signed without
  `com.apple.developer.icloud-container-environment = Production` can address the
  Development database.
- The sync engine can then report **Synced** correctly while showing no snippets, because
  the Development database is empty and the Mac release is using Production.
- Always diagnose this by reading the signed app's actual entitlements. Do not infer the
  environment from scheme name, configuration name, container identifier, or UI status.

Changing an installed app sandbox from Development to Production makes its schema-3
binding mismatch before a Development change token can be used against Production. First
verify the artifact's actual signed entitlements, then use the explicit account-review
resume path; it keeps local intent but clears the old environment's cursor, offers, and CAS
generations. For a legacy unbound base, inspect it structurally before choosing the same
recovery. Before removing any old installation, confirm it contains no local-only snippets
or vault records. Never reset the Production CloudKit environment as a troubleshooting
step.

When diagnosing device data, avoid printing snippet bodies, names, ciphertext, keys, or
stable device identifiers. File sizes and JSON counts are normally enough. Relevant files
inside the app data container are:

```text
Library/Application Support/SnippetsClone/snippets.json
Library/Application Support/SnippetsClone/Sync/base.json
Library/Application Support/SnippetsClone/Sync/state.json
Library/Application Support/SnippetsClone/Vault/vault.json
```

## Agent skill (`snippets-cli skill`)

- `agent-skill/` holds the one source for both CLIs: `guide.md` (with `<!-- mac -->` /
  `<!-- linux -->` blocks), the default `rules.md` and the `stub.md` that `install`
  writes. After editing it, run `python3 scripts/agent-skill.py`; it regenerates
  `snippets/Core/AgentSkillText.swift` and `snippets-linux/src/agent_skill/*.md`.
  `--check` fails on stale copies. Never edit the generated files by hand.
- `snippets/Core/AgentSkill.swift` and `snippets-linux/src/agent_skill.rs` must keep the
  same places, folder rules, states, outcomes and `skill status` JSON. The CLIs
  (`snippets-cli/main.swift`, `snippets-linux/src/bin/cli_skill/`) and Settings
  (`snippets/CommandLineSettingsSection.swift`, the Agents tab,
  `snippets-linux/src/agent_skill_ui.rs` in General) only call them.
- Install and uninstall never touch a `SKILL.md` without the `snippets-cli-stub:` marker,
  and never delete the user's guide or rules. Only custom folders are remembered (in
  `agent-skill/.state.json`); owned stubs record the built-in places. A remembered folder
  that has gone is shown as missing and never recreated, and only its final `skills`
  component may ever be created.
- The user edits `guide.md` and `rules.md` in `~/.config/snippets/agent-skill/`, outside
  the support directory whose root `SnippetStore` watches. The Mac ignores
  `XDG_CONFIG_HOME` there because the app never sees it; Linux follows it. `.state.json`
  records the SHA-256 of the defaults each copy came from: an unedited copy follows new
  defaults, an edited one is never overwritten and is reported `outdated` instead, and
  the printed guide then tells the agent to check `snippets-cli help`. Reset moves an
  edited copy to `.bak` first.
- Read-only (`0444`) originals of the defaults are written to the support folder's
  `AgentSkill/` (created by `createAllDirectories` before the watcher starts; keep it in
  `ClockAndStateTests`' folder list) and to `~/.local/share/snippets/agent-skill/` on
  Linux.
- The rules are advisory. Never make a secure path depend on them.
- Every Linux guide example must parse (`the_agent_guide_examples_parse`); only use
  flags both CLIs accept in shared examples. Tests must use a temporary home and never
  pass `~` through a shell that would expand it to the real one.

## Persistent diagnostics and logging

The macOS and iOS app targets use CocoaLumberjack 3.9.1 for persistent diagnostics.
Keep that dependency at the app boundary: shared code talks only through the typed,
Foundation-only facade in `snippets/Core/Diagnostics.swift`; the implementation is in
`snippets/Diagnostics/DiagnosticsService.swift`. `CorePackage` and `snippets-cli` must
not import CocoaLumberjack, MetricKit, AppKit, UIKit, or start writing diagnostics. The
facade intentionally does nothing until an app installs a sink.

Use `DiagnosticsService.shared` as the one process-wide production backend. Do not add
another logger graph per store, scene, or `AppEnvironment`; CocoaLumberjack, its OS log
mirror, and MetricKit registration are process-wide. An isolated test may construct a
service with `registerGlobally: false` and `mirrorToOSLog: false`.

Initialization order on macOS is load-bearing. Diagnostics must create `Diagnostics/`
and `Tmp/`, and the usage store must create `Usage/`, before `SnippetStore` installs its
external-filesystem observer. Creating those directories later looks like a library
change. Preserve the declaration order and comment in `AppDelegate`.

Persistent records are structured JSON Lines under:

```text
Library/Application Support/SnippetsClone/Diagnostics/Logs/
```

- Retain at most 14 days, roll at 1 MiB or 24 hours, retain at most 64 log files, and
  cap the directory at 24 MiB. Do not add a second ad-hoc persistent log.
- Keep directories mode `0700` and files mode `0600`, exclude `Diagnostics/` from
  backup, and preserve iOS's `completeUntilFirstUserAuthentication` file protection.
- Safe structured records are also mirrored to unified OS logging. Do not bypass the
  typed facade to send a richer or less-sanitized version to `OSLog`.
- Records use schema version 1 and a closed top-level shape: timestamp, session ID,
  monotonic elapsed time, sequence, level, category, event, and typed event fields.

### Logging privacy contract

Diagnostics files and exports are plaintext and may be handed to an engineer. Every
field therefore has to be safe at the point where `Diagnostics.record` is called.

- By explicit product decision, a secure-snippet **keyword is not private** and may be
  logged. It must still enter through `DiagnosticKeyword`, which applies
  `Snippet.sanitizedKeyword` and bounds the result to 256 UTF-8 bytes. Do not pass the
  keyword through a generic string field.
- Never log snippet bodies, display names, tags, clipboard contents, ciphertext, keys,
  recovery material, record UUIDs, CloudKit record names, filesystem paths, caller
  paths or PIDs, stable device identifiers, or stable hashes derived from them.
- Never persist `localizedDescription`, `String(describing:)` of an error,
  `NSError.userInfo`, reflected values, or arbitrary exception text. Convert errors to
  `DiagnosticFailure`, which retains only an allow-listed family and numeric code.
- Prefer closed enums, booleans, bounded counts, durations, and aggregate outcomes. Do
  not add generic `message`, metadata dictionary, raw JSON, `[String: Any]`, or other
  escape hatch to `DiagnosticEvent`.
- Aggregate batch and per-record failures before logging. Record counts and the first
  sanitized failure when useful; do not emit one event per snippet or include an ID to
  correlate it later.
- MetricKit payloads must stay behind the existing allow-list sanitizer and its size,
  depth, and node limits. Never persist MetricKit's raw JSON or binary names.

### Adding or changing a diagnostic event

Treat the event vocabulary and export validator as one schema. A new event is incomplete
until all of these are done:

1. Add a closed `DiagnosticEvent` case and any narrowly typed supporting enums or value
   types in `snippets/Core/Diagnostics.swift`. Reuse an existing category where it fits.
2. Give it an exact event name, category, default level, bounded field mapping, and only
   if justified, synchronous-write policy. Ordinary and high-frequency events should
   remain asynchronous; reserve synchronous persistence for terminal or high-risk facts
   such as storage/CloudKit failures, halted sync, secure reveal, and MetricKit reports.
3. Add the exact category and required/optional field set to
   `DiagnosticsService.exportEventSchemas`, and update the string, boolean, and numeric
   field allow-lists. Export must fail closed when an unexpected event, field, or type is
   encountered.
4. Instrument the owning boundary once. Avoid duplicate start/end events and avoid hot
   loop logging; prefer a single outcome with duration and aggregate counts.
5. Add privacy/schema tests in `Tests/Core/DiagnosticsTests.swift` and backend tests in
   `snippets-ios-tests/SnippetsIOSTests.swift`. Cover rotation/retention or export when
   changing those mechanisms. Run the CorePackage test and both platform builds from the
   verification section for cross-platform shared changes.
6. Update `docs/diagnostics.md` and Settings privacy copy if retention, exported fields,
   or the approved-data boundary changes.

Do not guess the CloudKit environment for diagnostics. macOS reads the entitlement from
the running signed process. The public iOS SDK cannot do that, so iPhone and iPad device
logs use `unrecognized` and simulator logs use `absent`. Inspect the built app's actual
signed entitlements when diagnosing an iOS environment mismatch.

### Export, collection, and deletion

Use **Settings → Diagnostics → Export Logs** when possible. It creates one portable
JSONL file, prepends a `diagnostics_manifest`, validates the exact schema and field
types, rejects non-regular or linked inputs, and enforces a 25 MiB export limit. Only a
torn final line may be skipped. Preserve the plaintext warning,
including that secure-snippet keywords can be present.

For engineering collection without opening Settings, use:

```sh
./scripts/collect-diagnostics.sh --mac
./scripts/collect-diagnostics.sh --ios --device "My iPhone"
```

Use `--debug` only for the separate Debug iOS bundle. The script copies retained raw
files and must not remove the app, container, or user data; the validated UI export is
preferred for normal sharing. **Delete Logs** must continue deleting retained logs and
an old `Vault/audit.json` if its privacy-preserving migration failed. Legacy audit
migration may retain only timestamp, outcome, and the approved keyword; it must discard
caller paths and PIDs. More operational detail lives in `docs/diagnostics.md`.

## App Store release automation

For iPhone/iPad releases, read `docs/ios-release.md` and
`skills/release-snippets-ios/SKILL.md`. Ready-to-run agent prompts, including browser
handoff and interrupted-operation recovery, live in `docs/prompts/ios-release.md`.

- iPhone and iPad share one universal binary. iOS versions are independent of macOS;
  use `scripts/project-version.py ios --set X.Y.Z`. `Distribution/BumpVersion` edits
  only the macOS target.
- `scripts/testflight-ios.sh` preserves the validated archive/dSYM, IPA and source
  receipt before uploading. Uploads require a clean tree. Do not bypass that with a
  dirty-source tag or infer an old binary's source from the current HEAD.
- `scripts/app-store-ios.sh` handles preparation, review submission, manual release
  and immutable `ios/build/X.Y.Z-N` / `ios/vX.Y.Z` tags. The latter is created only
  after Apple reports publication. Use the recorded build, without rebuilding.
- Prefer API/CLI automation; use the agent's browser for actual web-only blockers.
  An instruction to build or improve release tooling does not request a live release.
- Verify tooling changes with `python3 scripts/test-ios-release.py`; its Apple calls
  are fake and its Git repositories are temporary. Preserve that isolation.

## Installing on a connected iPhone or iPad

Use a Release build when the goal is to see the same Production library as the Mac app.
A direct device build may still be signed with an Apple Development identity; that is
expected for a registered development device. What matters for sync is the actual
Production CloudKit entitlement and a profile that permits it.

The preferred workflow is the repository script. It discovers both identifiers, performs
an incremental Release build, validates the signed artifact and embedded profile, installs
in place, and launches the app:

```sh
./scripts/install-ios.sh
```

Use `--device <name>` when more than one paired iOS device is available, `--no-build` to reuse
the existing device artifact, or `--no-launch` to install without launching. The script
does not clean derived data, remove an installed app, or delete its data sandbox.

The underlying manual flow is documented below for troubleshooting.

Discover the Xcode destination and CoreDevice identifiers instead of hardcoding them:

```sh
xcodebuild -project Snippets.xcodeproj -scheme 'Snippets iOS' -showdestinations
xcrun devicectl list devices
```

Build, validate, install, and launch:

```sh
xcodebuild \
  -project Snippets.xcodeproj \
  -scheme 'Snippets iOS' \
  -configuration Release \
  -destination 'platform=iOS,id=<XCODE_DEVICE_UDID>' \
  -derivedDataPath /tmp/snippets-ios-device-derived \
  -allowProvisioningUpdates \
  -allowProvisioningDeviceRegistration \
  build

codesign -d --entitlements :- \
  /tmp/snippets-ios-device-derived/Build/Products/Release-iphoneos/Snippets.app 2>&1

xcrun devicectl device install app \
  --device <COREDEVICE_ID> \
  /tmp/snippets-ios-device-derived/Build/Products/Release-iphoneos/Snippets.app

xcrun devicectl device process launch \
  --device <COREDEVICE_ID> \
  --terminate-existing \
  com.khm.snippets
```

Debug and Release have different bundle identifiers and data sandboxes but the same
display name. Avoid leaving both installed after a device test: two identical icons make
it easy to open the wrong sandbox. A historical or differently signed Debug build may
also still point at Development even though the current iOS entitlement names
Production. Remove an old build only after resolving its exact bundle identifier and
confirming that its sandbox holds no local-only data.
