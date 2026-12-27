# App architecture (`:app`)

How the Android app is put together, and the patterns every screen follows. The design
specification (`design/DESIGN.md` and the screen files) says *what* the app does; this file says
*where* code goes and *how* it talks. Package root: `com.khm.snippets.android`.

## Layers and packages

| Package | Holds | May depend on |
|---|---|---|
| `data` | Contracts: interfaces and immutable models (`LibraryRepository`, `SecureVault`, `SyncController`, `LibraryQueryEngine`, `SnippetResolver`, `KeywordAdvisor`, `AppSettings`, `Outcome`, typed errors). No Android UI types, no strings. | `:core` (`core.model`, `core.search`, `core.text`, `core.clock`) |
| `data.core` | The contracts over `:core`: `CoreLibraryRepository` (`LibraryStore`), `CoreSecureVault` (`SecureSnippetStore`, `VaultSession`), `CoreLibraryBackup` (`EncryptedBackupService`), `CoreSync` (`SyncCoordinator` as the `SyncController`; `SyncStates` maps its states), `CoreLibraryQueryEngine`, `CoreSnippetResolver`, `CoreKeywordAdvisor`, `ContentMatch`. | `data`, `platform`, `:core` |
| `data.fake` | **In `src/debug` only.** Deterministic in-memory fakes for tests about screens and for the debug demo (`FakeLibraryRepository` over `FakeLibraryStore`, `FakeSecureVault`, `FakeLibraryBackup` with the real file format, `FakeSyncController`) and of the ones hermetic tests replace (`FakeAppSettings`, `FakeDiagnosticsArchive`), wired together by `FakeBackends`. | `data`, `platform` |
| `platform` | Android services behind small interfaces: `ClipboardService` (sensitive flag, timed clear, `AlarmManager` backstop), `DeviceAuthenticator` (`BiometricDeviceAuthenticator` behind `AppAuthenticator`, + `FakeDeviceAuthenticator`), `PreferencesAppSettings`, `Documents` (SAF), `TimeFormatter`, `ShareSheet`, `SecureWindowEffect` (`FLAG_SECURE`), `ScreenCaptureState`, `IcuDateRenderer`, keyboard shortcuts. | `data` |
| `platform.sync` | What sync stands on: `SyncSchedule` with `SyncWorker` (WorkManager), `GitServices` (the one connection, SSH key and trusted hosts of the process), the stores of `core.git` and `core.icloud` on `SecretStore` and `DurableMapFile`, `GitFlowStore`. | `:core`, `platform.security` |
| `platform.security` | The Android Keystore: `KeystoreVaultKeyStore` (`core.vault.VaultKeyStore`), `KeystoreSecretStore` (`SecretStore`). See "Keys and authentication". | `:core` |
| `app` | The shell: `AppContainer` (manual DI), `SnippetsApp` (root composable), `SnippetsNavHost`, `LaunchOptions`, `IncomingRequests` (links, shares, documents, shortcuts), `Overlays`. Debug-only `LaunchOptionsReader` and `DemoLibrary` and every `@Preview` live in `src/debug`; `src/release` has a reader that ignores every extra. | everything |
| `nav` | Routes (`NavKey`s named as DESIGN §3), `AppNavigator`, `BackPolicy` (pure), `TwoPaneSceneStrategy`, `WindowLayout`, `PlaceholderScreen`. | `ui` |
| `feature.<name>` | One feature per package: `…Destination` (route entry), `…Screen` and its parts, `…ViewModel`, `…UiState` / `…Effect`, `…Actions`, mappers, `…Tags`. `feature.shared` holds what several features use (`AppDialog`, `UiText`, `SyncPresentation`, `SnippetOperations`, `AppSnackbars`, `EffectChannel`). | `data`, `platform`, `nav`, `ui` |
| `ui` | The component library, theme, icons and models (`SnippetRowUi`, `SecurePanelState`, …). Knows nothing about data or features. | — |

Rules: `ui` never imports `data`; `data` never imports Compose UI or resources; a feature never
reaches into another feature except through `feature.shared` or navigation.

## Naming

- Contracts are nouns (`SecureVault`); fakes are `Fake…`; `:core`-backed ones are `Core…`.
- Per screen: `XDestination`, `XScreen`, `XViewModel`, `XUiState`, `XEffect`, `XActions`, `XTags`.
- Routes: `XRoute`, `routeName` exactly as DESIGN §3 (`editor/{id}`, `settings/sync`).
- Strings: one resource file per area (`strings_library.xml`, `strings_editor.xml`,
  `strings_sync.xml`, `strings_shared.xml`, …), ids `<area>_<element>[_<variant>]`.

## State and effects

- A ViewModel exposes `uiState: StateFlow<XUiState>`: one immutable `@Immutable` data class,
  collected with `collectAsStateWithLifecycle()`.
- Text being typed is **snapshot state** on the ViewModel (`var query by mutableStateOf`,
  the editor's `EditorDraft`), never a StateFlow round trip: the keyboard must not wait.
- Events are functions of an `XActions` interface that the ViewModel implements; the screen
  takes it as one `@Stable` parameter (tests and previews pass their own).
- One-shot effects (navigate, snackbar, haptic, announce, share, focus) go through one
  mechanism: `EffectChannel<XEffect>` in the ViewModel, `CollectEffects(viewModel.effects)` in the
  destination (main-immediate, while started). Nothing one-shot is ever modelled as state.
- Snackbars are requested as `SnackbarRequest` effects and shown by the window's
  `LocalAppSnackbars`; Undo runs through the application-scoped `SnippetOperations`, so it works
  after the screen that raised it has gone.
- All user-facing text is a resource. ViewModels and mappers return `UiText` (resource id +
  arguments); composables resolve it. `UiText.Raw` is only for user data and system messages.
- Errors are typed (`LibraryError`, `VaultError`, `SyncError`); `feature.shared.ErrorText`
  and `Feedback` turn them into sentences and dialogs. A cancelled authentication is
  `VaultResult.Cancelled`, never an error, and is silent everywhere (D15).
- Long work is `suspend` and main-safe; CPU work goes to `AppDispatchers.default`. No
  `GlobalScope`, no `runBlocking`; work that must outlive a screen uses `AppContainer.appScope`.

## Navigation

- One Navigation 3 back stack of `Route`s (`rememberNavBackStack(RouteSavedStateConfiguration)`),
  saved across process death. Register every new route in `RouteSavedStateConfiguration`.
- Screens, panes and full-screen dialogs that may be restored are routes. Menus, sheets and
  alert dialogs are state of the screen that shows them (their root carries the route name as a
  test tag, `dialog.delete-secure`). Secret screens (recovery key) are app-scoped overlays, so
  a secret can never reach saved state.
- `TwoPaneSceneStrategy` shows a list entry and the newest detail entry side by side at
  ≥ 840 × 480 dp (`WindowLayout.isTwoPane`). The two-pane selection *is* the `EditorRoute` on
  top: rotating or resizing needs no translation.
- Back and Up call `AppNavigator.back(isTwoPane)`, which applies `BackPolicy` (DESIGN §3.3);
  screens add a `BackHandler` only for the transient states of rule 1–4 (open query, working
  dialog). The editor never intercepts back.
- `WindowLayout` comes from the size of the root, so tests force any window with
  `DeviceConfigurationOverride` instead of resizing the device.

## Flows on top of any screen

`SnippetsApp` draws three hosts over the navigation host, because their flows start in several
places and must not depend on the screen below:

- `TransferHost` (`feature.transfer`): import, export, encrypted backup, quarantine recovery.
  Start one with `container.transfers.send(TransferRequest.…)`; there are no routes for them.
- `IncomingHost` (`feature.incoming`): links, shared text, launcher shortcuts. `MainActivity`
  turns intents into `IncomingRequest`s; they are handled one at a time, after the library has
  loaded, no secret screen is up and no step is working. Then `Overlays.dismissals` fires: **every
  ViewModel with a sheet or dialog collects it and closes them.** Wrap work that must not be
  interrupted in `Overlays.whileWorking`.
- `RecoveryKeyHost` (`feature.secure`).

`LibraryCommands` is how they reach the library screen (clear the query, focus search). Snackbar
actions are data (`SnackbarAction`), performed by the shell, so they outlive their screen.
- `SwitchHost` (`feature.sync`): the provider switch. Start one with `container.switcher.request(kind)`.
- `GitCodeHost` (`feature.git`): a Git recovery code, until the user says that it is saved.

`ProcessTextActivity` is an activity of its own and uses none of this.

## Setting up sync

`GitFlow`, `ICloudFlow` and `CloudFlow` run the setup and live as long as the process; their ViewModels are views
of them and can be made again at any moment. The reason is the recovery code: after a push may have
begun, the operation cannot be taken back and hands out the only copy. So the code goes from the
operation into `GitCodePresenter` without a suspension in between, whatever has become of the
activity, and `GitFlowStore` notes on the disk that there is one. After process death the Git screen
says that it could not be shown.

- A flow asks its questions with `GitDecision` / `ICloudDecision` and waits for an answer; the
  steps in between run in `Overlays.whileWorking`.
- `GitLibrarySetup` is `core.git.GitSyncSetup` as an interface. `FakeGitLibrarySetup` stands in for
  it in tests about screens; `LiveGitTest` has the real one against a real server.
- `GitFailureText` has the words, place and buttons of every `GitSetupFailure` and runtime code.
  Its `when` has no `else`, and a test finds the cases by reflection.
- iCloud exists only with an API token in `local.properties` (`snippets.icloud.apiToken.development`
  for debug builds, `.production` for release). Without one `container.iCloud` is null, the
  `ICloudLinks` alias in the manifest is off and no screen mentions it. `AppleSignInTab` opens
  Apple's page in a browser with Auth Tabs, or reports that there is none; the address comes back as
  the tab's result and never as an intent. Tests call `ICloudFlow.onCallback` instead.
- `ICloudLinkCrashTest` ends the process at every durable step (`PowerCut`). A new step in
  `CoreICloudLinking` changes the list of steps it expects.
- `DurableMapFile.Damaged` is for good, any other `IOException` is for now. The connection and the
  trusted hosts read a damaged file as empty and say so (`GitRecords`), so the user can enter them
  again; a damaged iCloud link record is "not linked" with `needsReset`.
- An unlink is a mark, then the deletions. `ICloudLinking.refresh` finishes one that was interrupted;
  `CoreBackends` calls it once the library is open, before `connectionsChanged`.
- Snippets Cloud exists only with `snippets.cloud=true` and `snippets.cloud.url` in
  `local.properties` (`ProviderBuild.cloud`); otherwise `container.snippetsCloud` and `cloudFlow` are
  null. With the flag but no address there is a screen that says so, and nothing behind it.
  `core.cloud.CloudAccount` does the work and remembers what was begun; `CloudFlow` only asks, shows
  and goes on. `CloudEndToEndTest` drives both against a server on this machine, and moves a device
  between Cloud and a Git library. An answer names the overlay it was given in (`CloudFlow.answer`), so
  a second tap never answers the next question.
- `QrScanner` is Google's code scanner in build types with iCloud or Snippets Cloud (`src/scanner/google`)
  and null in all others (`src/scanner/none`). `hasCodeScanner` in `app/build.gradle.kts` alone decides
  that, per build type, because the iCloud token is one per build type. With `snippets.scanner=false` in
  `local.properties` the library is not in the app and no screen offers to scan, while everything can be
  pasted or typed. The scanner has a screen of its own, so the app has no camera permission. Its
  manifest takes ML Kit's initializer out: ML Kit starts with the first scan, not with the app. A scan may
  never return (the user leaves the scanner through the app's icon), so no flow may only wait for it. `ui.model.QrCode` draws the codes.
- `ProviderBuild` decides what a build offers, `SyncOffer` tells the screens.

### The coordinator behind the screens

`CoreSync` puts `core.sync.app.SyncCoordinator` behind `SyncController`, the whole contract with the
screens:

| Member | What the screens rely on |
|---|---|
| `status` | `provider` is the selected one, else the connected one; `connections` has all of them. "Local only" is `isEnabled = false`. A choice that cannot be read is `CannotStart(SelectionUnreadable)` with sync off, and is shown |
| `status.state` | One to one from `SyncEngineState`; codes go through unchanged. `git_http_5xx`, `git_network*` and the like are `Offline`, never an attention state. `Idle` with a date is "synced", and only when every local change is confirmed or named as held: what a provider put off (`RateLimited`) or left out is `Offline`, tried again by itself at the time it asked for |
| `status.recoveryAction` | The engine's action. A mass deletion without its numbers is `RefreshDeletionReview`; a reset iCloud library is `CheckAgain`, never `RestoreCloudFromThisDevice`; `RECLAIM_RECOVERY` for a claimed stop. A reviewed deletion is over once it is saved here, whatever fails after that. When the user has to sign in before it can begin, `status.state` says that, and the question comes back afterwards |
| `status.heldSnippets` | What is too large to go out while everything else is synced. The Sync pane names the snippets and opens them |
| `VaultWait` | `SecureConflict` when the key is here; else `GitVaultNotSetUp`, `ICloudVaultNotLinked` or `CloudVaultUndecided` |
| `syncNow` | One round now, not paced, returns when it has ended |
| `setEnabled(false)` | Succeeds when nothing uses the provider's key or session any more; after a failure sync is still on |
| `switchTo` | Merge, then sync only with the new provider; reports phases; success only when the first round ended in sync. Selects the provider and turns sync on, also for `setEnabled(true)`. A part sent is no success: the switch stays unfinished until the rest has gone out. `DestinationRefused` left everything as it was and says what the refused provider would show |
| `connectionsChanged` | Reads the connections again and opens a new transport if the active one changed, which begins with a round: no `syncNow` after it. While another change is at work it returns, and the new connection is used right after that change |

What the setup of a Git library asks of sync (`GitSyncCoordination`) is the coordinator itself, which
`CoreSync.open` returns. The setup calls it while it holds the vault's turn
(`CoreSecureVault.withOwnerOnce`): **a round must not wait for a `SecureVault` function**, or it would
wait for itself. `CoreSyncTest` has the test.

Each provider is a `SyncBackend`: `GitServices.backend`, `CoreICloudLinking.backend` and `CoreSnippetsCloud.backend`. A session and
a key belong to whoever made them; the coordinator only gets connections made of them.

The opening order in `CoreBackends.openOnce` matters. The coordinator exists before the vault opens
(the vault asks it who owns the library's vault), `GitSyncSetup` gets it, and `start()` comes last: the
first round finds everything there. A new process shows sync as it was left from its first frame on.

In the background, `SyncWorker` has the work. `pushSoon` is called when the app has been left and the
library is saved: a one-time request with a network constraint, which keeps the process alive until the
round has ended and does nothing when nothing waits. A check runs every six hours while sync is on.
Both run in the process's own `AppContainer`, never beside it, and wait until the library is open.

## Settings

`SettingsPane` lists the panes, `AndroidSettingsCatalog` the searchable rows (titles are the rows'
own string resources). A pane is a `SettingsPaneScaffold` whose rows sit in `FlashableRow(key,
rememberFlashedRow(…))`, which is all a search result needs to scroll to and flash one. A new
dependency needs an entry in `OpenSourceNotices`; `NoticesTest` fails without it.

## Keys and authentication

| Secret | Where | Needs the owner |
|---|---|---|
| Vault key `K_lib`, 32 bytes, per `kid` | `noBackupFilesDir/keys/vault-<hash>.bin`, AES-256-GCM under a Keystore key | to read |
| Library keys, tokens (`SecretStore`) | `noBackupFilesDir/secrets/secret-<hash>.bin`, same, under one TEE key | no |

**Decision: the vault's Keystore key is bound to the authentication by time, 10 seconds, on API 30
and later** (spec `02` §7.1 option A). The prompt accepts a class 3 biometric or the screen lock,
which is exactly what the key accepts, and `VaultSession` unwraps right after it. A `CryptoObject`
(option B) would allow only one Keystore operation per prompt and cannot fall back to the screen
lock below API 30.

**On API 28-29 the key is not bound; the prompt in front of `VaultSession` is the gate**, as on
Apple (`open-questions.md` 1). There the only prompt with a screen-lock fallback is
`BIOMETRIC_WEAK or DEVICE_CREDENTIAL`. The Keystore does not accept class 2 biometrics, so a bound
key would refuse owners who unlock with one. The file says which kind it is and is re-wrapped with
a bound key the first time it is opened after an upgrade to API 30.

**Storing needs no prompt, reading does.** Vault setup, restoring with the recovery key and a
backup import store a key without having asked, and the design gives them no prompt. One generated
AES key cannot be free in one direction only, so its bytes are drawn in the app and imported under
two aliases (`KeyProtection`): `.wrap` only encrypts, `.unwrap` only decrypts and demands the
owner. The bytes are in memory for that one call, next to the vault key they are about to wrap.
StrongBox is tried first (API 31+, where an import can
ask for it), then the TEE.

What the platform does to these keys, and what the app sees:

| Event | `presence` | `load` |
|---|---|---|
| New fingerprint enrolled | present (the key is tied to the screen lock too) | works |
| Screen lock removed: Android deletes or invalidates bound keys | absent | `NotFound`: restore with the recovery key |
| File altered | present | `Unavailable`; `store` replaces it |
| Keystore or disk does not answer | unknown | `Unavailable` |
| No authentication within 10 s | present | `AuthenticationRequired` |

`setUnlockedDeviceRequired` is not used: several releases refuse such keys after an unlock with a
class 2 biometric, and app storage is locked until the first unlock anyway.

The app's prompt is `AppAuthenticator`. `DeviceVaultAuthenticator` adapts it to `core.vault`; after a
lockout its `lastResult` still has the system's own sentence, which the UI shows (D15).

### SSH

The device's SSH key is `KeystoreSshSigner`: P-256 in the Keystore, usable without a prompt. JSch gets a
function that signs, never the key. The algorithms are a fixed list in `JschGitSshConnector`, with
post-quantum hybrid key exchange first (`docs/git-sync.md` of the repository, "SSH").

Bouncy Castle is in the app for that key exchange alone. JSch calls its classes directly; it is never
registered as a security provider, and `packaging` in `app/build.gradle.kts` takes out the file by
which it could be found as one. Android has a cut-down provider of its own called `BC`, and
everything else in the app goes on using the platform's providers. JSch looks its algorithms up by
class name, so each one the connector offers has a line in `snippets-core-jsch.pro`, or R8 removes it.

## Diagnostics

`core.diagnostics` holds the closed vocabulary (`DiagnosticEvent`), the export schema
(`DiagnosticSchema`) and the file log. Record through `container.diagnostics`, once, at the owner of
the outcome. A new event needs its case, its schema entry, a line in `everyEvent` of the test, and a
look at the privacy notice (`diagnostics_privacy`) and `docs/diagnostics.md` of the repository.

## Adding a screen

1. Add the route (`@Serializable`, `routeName` from DESIGN §3) to `nav/Routes.kt` and to
   `RouteSavedStateConfiguration`; give it pane metadata (`Panes.list` / `Panes.detail`) if it
   is part of a two-pane layout.
2. Create `feature/<name>/`: `XUiState`, `XEffect`, `XActions`, `XViewModel` (with a
   `factory(container)`), `XScreen` (stateless: state + actions in), `XDestination` (ViewModel,
   effects, lifecycle), `XTags`.
3. Replace the `PlaceholderScreen` line in `app/SnippetsNavHost.kt` with the destination.
4. Strings in a new `strings_<name>.xml`; test tags from the screen file; components from
   `ui.components` (extend one only where the screen needs it, and keep its tests green).
5. Tests: ViewModel and mapper tests on the JVM against `FakeBackends`; an instrumented flow
   test through `AppHarness`.

## Testing

- **JVM** (`app/src/test`, `kotlinx-coroutines-test`): ViewModels with
  `Dispatchers.setMain(StandardTestDispatcher)`, virtual time for debounces and timers,
  `ViewModelStore().clear()` for `onCleared`. Android framework classes are not available:
  pass `PlatformInfo(sdkInt = …)`, a recording `SnippetClipboard`, a fixed `TimeFormatter`,
  `JvmDateRenderer` for the resolver.
- **Instrumented** (`app/src/androidTest`, `emulator-5556` only): `AppHarness` composes
  `SnippetsApp` on a fresh `AppContainer` per test with `DemoLibrary` seeded; window size and
  font scale are forced; process death is `StateRestorationTester` with a fresh
  `ViewModelStore`; `MainActivityTest` covers the real activity (extras, hardware keys through `onKeyDown`,
  recreation). `IcuDateRendererL05Test` runs the core L05 placeholder vectors on device ICU.
  Visual checks of `FLAG_SECURE` windows use `captureToImage()`.
- `AppHarness` and `MainActivityTest` build `AppContainer(hermetic = true)` (a factory in `src/debug`): scripted
  authenticator, settings and diagnostics in memory. `platform.security` and the biometric tests
  use the real Keystore and set and clear a screen lock through the shell.

- **Git on a device** (`LiveGitTest`): through `tools/git-host/run.sh`, which starts a real
  `git http-backend` and `sshd` on the development machine and `adb reverse`. Skipped without it.
  It asks that `sshd` which key exchange was negotiated and expects ML-KEM, so the machine needs
  OpenSSH 9.9 or later; so does `JschGitSshConnectorTest` in `:core`.

## Fakes and how tests control them

`AppContainer.fakes` (`FakeBackends`) wires one `FakeLibraryStore` behind the repository and
the vault, plus:

| Control | Effect |
|---|---|
| `fakes.seed(entries)` / `DemoLibrary.standard()` | Replace the library; a secure entry brings a locked vault |
| `fakes.controls.latencyMillis` | Delay of every repository, vault and sync call (virtual time under a test dispatcher) |
| `fakes.controls.writeError` / `saveError` | Writes fail and change nothing / edits stay in memory but saving reports the error |
| `fakes.authenticator.answer`, `holdNext()`, `requests`, `isDeviceSecure` | Prompt outcome, keep a prompt "on screen", recorded prompts, no screen lock |
| `fakes.vault.setVault(…)`, `setUnreadable`, `gitVaultSetupRequired`, `syncIsOn`, `nextRecoveryKey` | Vault states and setup |
| `fakes.sync.connect(provider)`, `setStatus(…)`, `nextRoundState`, `manualRounds` | Any sync state, the result of the next round, counters |
| `fakes.sync.nextSwitchState`, `reportsPhases`, `isBusy`, `failNextRecovery` | How a switch or a recovery ends |
| `fakes.git.branches`, `fail(call, failure)`, `before`, `hostKey`, `secureSnippets` | What a repository holds, and what goes wrong |
| `fakes.iCloud.code`, `hasLibrary`, `next…Error`, `secureToMove` | Linking with iCloud (`AppContainer(offer = SyncOffer(…))`) |
| `fakes.snippetsCloud.setState(…)`, `nextFailure`, `libraries`, `isApproved` | A Snippets Cloud account in any state, and what goes wrong |
| `fakes.store.setAvailability(…)` | Loading or quarantined library |
| `clipboard.secureClipLifetimeMillis` | Shorter secure-clip lifetime |

Debug launch extras (`LaunchOptionsReader`): `demo-seed=standard` (the demo library in memory
instead of the real one), `ui-testing-reset=true` (a real library in a new empty folder, vault key
in memory, scripted prompt), `ui-testing-auth=approve|cancel|fail`,
`ui-testing-secure-clip-seconds=<n>`. Release builds ignore them and contain no demo content.

## Test tags

`Modifier.testTag` on every interactive element and key text, format `area.element[.qualifier]`
(DESIGN §13), lower case, dots between levels, hyphens inside a level, dynamic parts appended
(`library.row.<id>`, `editor.tags.completion.<foldedTag>`). Shared tags are in
`ui.components.TestTags`; screen tags in `feature/<name>/XTags`. `testTagsAsResourceId` is set
on the root, so UI Automator and `adb uiautomator dump` see them.

## The real library

`CoreBackends` is what the app runs on. It puts one `LibraryStore`, one `SecureSnippetStore` and
one `EncryptedBackupService` on one storage root, `noBackupFilesDir/Library`, laid out as on Apple
(`StorageLocations`). One process, one instance per root.

- **Opening.** `SnippetsApplication.onCreate` starts it off the main thread: state file, vault
  store, `reconcileInterruptedMove()`, `snippets.json`. Until then the library is `Loading` and
  refuses every change; the splash stays (at most 1.5 s). A failure to open is tried again when the
  app comes back. Another process of the package never opens it.
- **A change** is in the snapshot when the call returns. The editor hands text over after 300 ms
  without a keystroke, and after 2 s at the latest; the store writes it at once. `saveProblem` is
  set while accepted changes cannot be written: both screens show a banner until it is over.
- **What the editors have not saved yet** is in `UnsavedTexts` (`feature.editor`), one `UnsavedText`
  per snippet and in memory only. It outlives the screen, offers refused text again, and the next
  editor of the snippet shows it. Times are measured with `AppContainer.clock`, which counts deep
  sleep, and asked again in `onAppForegrounded`.
- **Leaving the foreground** (`AppContainer.onAppBackgrounded`): all of that is saved
  (`PendingEdits`), the store flushes, the vault locks (after 2 s even if the disk does not answer),
  then `SyncSchedule.pushSoon` for a change that waits. Sync itself hears of it first and stops polling.
- **The vault.** Nothing touches the session on the main thread; it blocks on files and on the
  Keystore. `CoreSecureVault.lock` runs the editors' hooks, waits for saves under way, then closes
  the session, so its timer is here and not in `VaultSession`. An operation that may prompt waits
  its turn; `lock` does not. After a promote or demote that failed, the half-finished move is
  repaired at once.
- **What an earlier run could not save** is offered by `UnsavedHost` (`feature.unsaved`).
- **A quarantined library** stays quarantined until `Check Again`, which only the
  coordinator does: the engine's when a provider's files exist, its own otherwise.
- **Starting empty** (`LibraryRepository.startEmpty`) looks for a file and writes the empty one in one
  step under the store's lock. A file that can be read is never replaced, a damaged one is moved
  aside first. Check Again then puts up the fence for every provider (`fences`): what is
  missing now is fetched, and never sent as a deletion.
- **A library that did not open** (no storage yet, a full disk) is opened again when the app comes to
  the front, and by the next work that WorkManager runs in the same process.

`BuildVariant` is the one difference between build types. Debug builds run StrictMode and read the
launch extras; release builds have neither, and no fake.

### Testing it

- JVM: `RealLibrary` (`app/src/test/.../testing`) assembles the same parts on temporary files, with
  a scripted prompt and a key store in memory. `relaunch()` is a new process on the same files.
- Device: `LiveApp` (`app/src/androidTest/.../live`) runs `MainActivity` on a root of its own;
  `LiveVaultTest` uses the system prompt and the Android Keystore, `LiveScaleTest` reports times.
- `scripts/kill-soak.sh [rounds]` kills the debug app at random moments while `SoakActivity` edits;
  every new process checks that nothing acknowledged is missing.
