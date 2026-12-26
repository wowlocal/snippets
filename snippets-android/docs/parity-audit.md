# Parity audit

An independent check of the Android app against the 202 items of `ux-inventory.md` §13 (plus 173a of
`design/parity.md`), the iOS sources and the approved design. Every item was followed in the code
from the user's action to its effect. The code was read at commit `1165f5d`.

The gaps were closed afterwards on `android/parity-fixes`. The rows below say how; the totals and the
lists are those of today. The rest of this introduction describes the audit itself.

Nothing was run on a device or an emulator. The unit tests were run and
passed: 505 in `:app`, and 2,713 in `:core` with 31 more skipped, most of them live comparisons
with the Swift code.
"Done and tested" therefore means that the code is complete and a test for it exists; the
emulator tests (`androidTest`) were read, not run.

Paths are relative to `snippets-android/`. `app:` stands for
`app/src/main/kotlin/com/khm/snippets/android/`. iOS paths start at the repository root.

## Totals

| Status | P0 | P1 | P2 | N/A | All |
|---|---|---|---|---|---|
| Done and tested | 136 | 44 | 3 | 0 | 183 |
| Done, not tested | 0 | 0 | 0 | 0 | 0 |
| Partly done | 0 | 1 | 0 | 0 | 1 |
| Missing | 0 | 0 | 0 | 0 | 0 |
| Wrong | 0 | 0 | 0 | 0 | 0 |
| In progress elsewhere | 0 | 12 | 0 | 0 | 12 |
| Not applicable | 0 | 0 | 2 | 5 | 7 |
| All | 136 | 57 | 5 | 5 | 203 |

- Nothing in the inventory is missing outright, and no item as a whole is wrong. The audit found nine partly done and one of them is left: 173, which needs the Apple apps.
- Checking the items turned up nine more defects or deviations that belong to no single item. They are marked "extra" below.
- "In progress elsewhere" is Snippets Cloud, which is built separately. Its screen is a placeholder here.
- Item 173 (iCloud) counts as P1, as in `design/parity.md`; the inventory still calls it N/A. 173a exists only in `design/parity.md`.

## Items that need work

Ordered by importance to a user. "Traced" means that the whole path was followed in the code.
"Not reproduced" means that the code allows the fault, but only a device can show it.

| # | Item | Pri | Status | What is wrong or missing | Evidence | Smallest sensible fix | Certainty |
|---|---|---|---|---|---|---|---|
| 1 | 74 | P1 | closed | **Closed.** A remote change goes into the focused field, with the cursor mapped as on iOS; unsaved typing wins and another body stays as a conflict copy, also in the vault; a revealed body locks without writing. `EditorRemoteChangeTest`, `EditorReviewTest`, `EditorUnsavedTextTest`, `EditorSimulationTest`, `StoreSyncTest`, `StoreVaultTest`, `SecureSnippetStoreTest`. *The finding was:* **Another device's edit can be lost.** While Name, Snippet or Keyword has the focus, a remote change to that field is ignored and nothing says so. The next keystroke saves the whole old text over it, and sync then sends that. iOS updates the focused field in place and keeps the caret. The spec (`design/screens-library-editor.md:414`) records that a focused field waits, not that the other text is lost. | `app:feature/editor/EditorViewModel.kt` `applyRemote`, line 446; `onBodyChange`, line 200; `core/src/main/kotlin/com/khm/snippets/core/store/LibraryStore.kt:342`; `snippets-ios/PhoneSnippetEditorViewController.swift:194` | Apply a remote change to a focused field that has no unsaved edit, and move the selection with it (name and body need `TextFieldValue`). Test: focus, remote change, type. | traced |
| 2 | 173 | P1 | partly | **Nobody can finish linking iCloud yet.** The Android side is built, but the link code comes from an "Add an Android Phone" screen that the iPhone and Mac apps do not have. No local branch has it either. It has never run against real iCloud. A build without an Apple API token offers no iCloud (D45). | `app:feature/icloud/ICloudScreen.kt:76`; `app:data/core/CoreICloudLinking.kt:64`; `docs/PLAN.md:63`; `docs/spec/05-icloud.md:611` | Run experiments E1-E6, then build S1-S5 in the Apple apps. | traced; real iCloud not tried |
| 3 | extra (87, 88, 188) | P0 | closed | **Closed; the fault was real.** On the emulator 7 of 8 reads right after the prompt got no answer, the focus came back 36-146 ms later, and 3 of 6 texts were inserted with nothing in the placeholder. The app now waits for the focus for up to 3 s, in Insert Snippet too, and reports a clipboard that stays unreadable. `LiveVaultTest.aClipboardPlaceholderIsFilledRightAfterThePrompt`, `SnippetOperationsTest`. *The finding was:* **`{clipboard}` in a secure snippet may become empty text.** The clipboard is read right after the system prompt succeeds. Android answers only the app whose window has the focus, and an unanswered read counts as an empty clipboard. Only New from Clipboard waits for the focus. | `app:feature/shared/SnippetOperations.kt:112`, `:141`, `:217`; `app:platform/SnippetClipboard.kt:47`; the wait: `app:feature/incoming/IncomingViewModel.kt:281` | Try it on a device first. If it happens, wait for `windowFocus` before resolving, also in `ProcessTextActivity`. | not reproduced |
| 4 | 34 | P0 | closed | **Closed.** A drag of the list hides the keyboard. `KeyboardFlowTest.draggingTheResultsHidesTheKeyboard`. *The finding was:* Scrolling the results does not hide the keyboard, so it keeps covering half of them. The spec asks for it (`design/screens-library-editor.md:144`), and iOS does it. | `app:feature/library/LibraryList.kt:71`; `snippets-ios/PhoneLibraryViewController.swift:398` | Hide the keyboard when a drag of the list starts; add a flow test. | traced |
| 5 | 192 | P1 | closed | **Closed.** The global shortcuts work from every screen, Settings and a phone editor included; Esc scrolls to the selected or last row and focuses it; delete needs a row with the focus, as on iOS, and the design table says so now. A start with a hardware keyboard focused the first row only when the library was there at once, and otherwise took the focus on the next return; that is fixed too. `KeyboardFlowTest`, `ShortcutsTest`. *The finding was:* Three keyboard faults. (a) With the editor open in one pane, Ctrl+N, Ctrl+F, Ctrl+comma, import, export and delete are swallowed without effect; in Settings nothing listens. The spec says they work on every window size. (b) Esc goes to the first row, not the selected one, and does nothing when that row is scrolled away. (c) Ctrl+Backspace and Delete remove the selected snippet from any focus outside a text field, for example a switch in the editor; iOS limits them to the list. Undo is offered for ordinary snippets. | `app:feature/editor/EditorDestination.kt:118`; `app:platform/Shortcuts.kt:48`; `app:feature/library/LibraryDestination.kt:151`, `:152`; `docs/design/screens-library-editor.md:525` | Handle the global shortcuts in `SnippetsApp`; scroll to the selected row and focus it; delete only when a row has the focus. | traced |
| 6 | extra (192) | P1 | closed | **Closed.** Tab and Shift+Tab leave the body, also a secure one. `KeyboardFlowTest`. *The finding was:* Tab in the Snippet field types a tab character. The spec has Tab walk through the fields (§6.6), and iPad moves on to Keyword. | `app:feature/editor/EditorFields.kt:199` (no key handler; Compose's multi-line field inserts the character); `snippets-ios/SnippetEditorViewController.swift:261` | Move the focus on Tab in the body, or record that Tab types a tab. | traced, also in Compose's compiled code; not tried |
| 7 | extra (63) | P0 | closed | **Closed; the fault was real** in the ViewModel: closing it dropped the typed text. `onCleared` commits it now. `EditorViewModelTest.leavingKeepsATagThatWasTypedAndNotCommitted`, `EditorFlowTest.aTypedTagIsKeptWhenTheEditorCloses`. *The finding was:* A tag that was typed but not committed may be lost when the editor closes. It is saved only if the field still reports the loss of focus while the screen goes away; `onCleared` does not look at the typed text. | `app:ui/components/Fields.kt:859`; `app:feature/editor/EditorViewModel.kt:382` | Commit `tagInput` in `onCleared` before the last save; add a live test. | not reproduced |
| 8 | 85 | P0 | closed | **Closed.** The editor locks a revealed body when it leaves the screen for any reason but a configuration change. `AdaptiveAndStateTest.settingsOverARevealedBodyLockIt`. *The finding was:* In two panes, Settings opened over a revealed secure body does not lock it. Back shows it again without a prompt until the five-minute lock. The footer says "until you leave this screen". The body is not on screen meanwhile. The table of lock triggers does not name Settings, and iPad probably does the same. | `app:nav/AppNavigator.kt:75`; `app:feature/editor/EditorDestination.kt:87`, `:96`; `app:feature/editor/EditorViewModel.kt:579` | Lock when the editor leaves composition, except on a configuration change. | traced |
| 9 | 200 | P1 | closed | **Closed.** `:baselineprofile` runs the five journeys on the emulator, and the profile it recorded is committed (`app/src/release/generated/baselineProfiles/`); how much faster a start is was not measured, an emulator cannot tell. `scripts/seed-demo.sh` opens the demo library. *The finding was:* The demo library works. There is no baseline profile: no module, no profile file, no `profileinstaller`. `scripts/seed-demo.sh` is missing too. No decision to leave them out was found. | `settings.gradle.kts`; `docs/design/screens-system.md:226`, `:227` | Add the `:baselineprofile` module with the five journeys and commit the profile; add the script or strike it from the spec. | traced |
| 10 | extra (10) | P1 | closed | **Closed.** The rows are mapped again when the day, the time zone or the clock changes. `LibraryViewModelTest`. *The finding was:* Row times go stale past midnight: a row keeps its time where it should say `Yesterday`, until the library, the query or a filter changes. | `app:feature/library/LibraryRowMapper.kt:26`; `app:feature/library/LibraryViewModel.kt:136` | Map the rows again when the app returns on another day. | not reproduced |
| 11 | extra (66) | P1 | closed | **Closed.** Tab takes the first completion and stays in the field, as on iOS. The on-screen Done keeps committing the typed text: the design (§6.5) says so, and it wins over iOS here. `KeyboardFlowTest`. *The finding was:* With a hardware keyboard, typing `wo` and Tab in the tag field stores the tag `wo`; iOS takes the first completion, `work`. The on-screen Done key does the same, where Return on iOS takes the completion. The spec says that leaving the field and Done commit the typed text (§6.5), but not that this difference is meant. | `app:ui/components/Fields.kt:862` (no case for Tab), `:859` (leaving commits), `:886`; `docs/design/screens-library-editor.md:385`; `snippets-ios/TagTokenField.swift:128` | Accept the first completion on Tab, as the keyword field does, or record the difference. | traced |
| 12 | 96 | P1 | closed | **Closed.** `VaultState.Unavailable` carries the owner. `CoreSyncTest.withoutAScreenLockTheVaultStillSaysWhoseItIs`, `SecureSettingsViewModelTest`. *The finding was:* Without a screen lock, a vault of a Git or iCloud library shows the Key Storage text of a local vault. A Git vault also offers Restore with Recovery Key, which `design/screens-secure.md` §7.1 rules out. | `app:feature/secure/SecureSettingsViewModel.kt:291`, `:293`; `app:data/core/CoreSecureVault.kt:192` | Carry the `VaultOwner` in `VaultState.Unavailable` and use it for both. | traced |
| 13 | extra (169) | P1 | closed | **Closed**, for `startup_prerequisite_unavailable` too, which the design table also answers with Try Again. `SyncPresentationTest`. *The finding was:* For iCloud's `internal_error` the library card offers Open Sync Settings where the design has Try Again. That costs one more tap. | `app:feature/shared/SyncPresentation.kt:221`; `docs/design/screens-settings-data.md:219` | Let the card run Sync Now for this code, or change the design row. | traced |
| 14 | 132 | P1 | closed | **Closed.** The words are gone from the notice and from the design. They have to come back together with the events. *The finding was:* The notice before a log export names things Android never writes: Git rounds, key replacement, sign-in stages and HTTP status codes. It claims too much, so nothing private leaks. The missing key-replacement event is recorded (`docs/PLAN.md:167`), the wrong notice is not. | `app/src/main/res/values/strings_settings.xml:119`; `core/src/main/kotlin/com/khm/snippets/core/git/GitSyncSetup.kt:233` | Take those words out until the events exist. | traced |
| 15 | extra (173) | P1 | closed | **Closed.** The status area takes the focus when the browser has closed. `SyncFlowTest.iCloudIsLinkedWithTheCodeOfAnAppleDevice`. *The finding was:* On the return from Apple's sign-in, the status is scrolled into view and announced, but does not get the focus the design asks for. | `app:feature/icloud/ICloudScreen.kt:242`; `docs/design/screens-icloud.md:308` | Request accessibility focus on the status area. | traced |
| 16 | extra (163) | P1 | closed | **Closed.** `SyncPresentationTest`. *The finding was:* The sync sheet of the library always shows the Git icon, also for iCloud. | `app:feature/library/LibrarySheets.kt:120` | Choose the icon by provider. | traced |
| 17 | extra (162) | P1 | closed | **Closed.** The design table has the Android text now, with the reason: importing repairs the library here, nothing has to be opened again. *The finding was:* The guidance for an unreadable library differs from the design and iOS. The shipped text fits Android better, but no decision is recorded. | `app/src/main/res/values/strings_sync.xml:137`; `docs/design/screens-settings-data.md` §6 | Update the design table. | traced |
| 18 | 199 | P0 | closed | **Closed.** The test launch keeps its secrets in memory and uses an SSH key of its own; the extra is read. *The finding was:* Debug builds only. The test launch keeps Git keys and tokens in the real Keystore store instead of memory, and `ui-testing-recovery-clip-seconds` is not read. | `app/src/debug/kotlin/com/khm/snippets/android/app/BuildVariant.kt:52`; `docs/design/screens-system.md:225` | Pass an in-memory secret store; read the extra or strike it. | traced |

## Done, but not tested

Nothing is left here. The seventeen entries of the audit have tests now, most of them on a device:
`ScreenCaptureFlowTest` (91: the system's own screenshot has a plain area where a revealed body, a new
recovery key or a typed one is, and Recents and recordings use the same protection), `SettingsFlowTest`
(97, 130), `SyncFlowTest` (139, 140), `SecureBodyPanelTest` (93), `EditorFlowTest` (56, 77),
`LibraryFlowTest` (3, 51, 191), `SnippetRowSwipeTest` (18), `ComponentsTest` (197), and on the JVM
`LibraryViewModelTest` (40, 105, 191), `CoreLibraryQueryEngineTest` (40), `TransferViewModelTest` (120)
and `FileDiagnosticsArchiveTest`.

### Tested, but with a hole worth knowing

These count as "done and tested". The named part is not covered.

| Item | Not covered |
|---|---|
| 102 | The system's screen-recording callback; the reaction to it is tested |
| 127, 165 | The provider chooser and the first fetch, against a real sync |
| 172 | The six-hour check itself; that it is scheduled is tested |
| 193 | That the chosen theme is drawn; the stored setting and the contrast of the colours are tested |
| 194 | Largest font on the Git, iCloud, review, secret and text-action screens |
| Git and sync | `LiveGitTest` and `LiveSyncTest` are skipped unless started with `tools/git-host/run.sh` |

27 "done and tested" items rest on emulator tests alone, which this audit did not run: 8, 15-17, 23, 44, 46, 47, 59, 63, 75, 76, 83, 89, 92, 119, 125, 136, 138, 147, 150, 151, 157, 187, 190, 194, 195.

## iOS features missing from the inventory

### Not on Android, and no decision found

Nothing any more. The Tab key in the tag field and in the body was missing (rows 6 and 11 above).

### On Android, though the inventory has no item for them

| iOS feature | Android |
|---|---|
| First launch with an empty library, with a way to connect sync | `app:feature/library/LibraryEmpty.kt`; `LibraryFlowTest.firstRunShowsTheEmptyLibraryWithoutFabOrFilters` |
| "Your Library Is Empty" when sync is on | `app:feature/library/LibraryViewModel.kt`, `emptyReason` |
| An accepted link clears the query and the filters, so its snippet is visible | `app:feature/incoming/IncomingViewModel.kt:249` |
| A new snippet reuses a blank draft | `core/src/main/kotlin/com/khm/snippets/core/store/LibraryStore.kt:308` |
| Next on the keyboard goes from Name to the body and from Keyword to Tags | `app:feature/editor/EditorFields.kt` |
| Messages while a provider connects and while a round runs | `app/src/main/res/values/strings_shared.xml` |

### Left out by a recorded decision

| iOS feature | Decision |
|---|---|
| iPad: Undo and Redo through the history of the library | D9; Android undoes the last delete while its message shows (`design/screens-library-editor.md` §8) |
| iPad: the first snippet is selected at launch | `design/screens-library-editor.md` §1.2 |
| iPad: hide the sidebar (⌘B), and the rows of the shortcut panel that describe the Mac | `design/screens-library-editor.md` §8 |
| iPad: status dots, tag dots, orange "No keyword" mark | D31, D35 |
| iPad: Delete on a swipe, and its confirmation | D5, D9 |
| iPad: New from Clipboard in the empty state | D38; the More menu has it |
| Autocorrection and spelling in the snippet body | `design/components.md` §11.2 |

### Snippets Cloud, in progress elsewhere

These iOS steps have no item of their own, so items 174-185 do not cover them: resetting an
unreadable sign-in, retrying a sign-out, resuming an interrupted setup, confirming a change of
account, approving another device's sign-in, the message that the service is not configured, and the
result of the first sync. Whoever builds that provider should add them to the inventory.

### Not on iOS either

iOS has no widgets, App Intents, Spotlight entries, share extension, Handoff, drag and drop or
notifications. Android adds share-in, opening backup and JSON files from other apps, launcher
shortcuts, the text-selection action, an Appearance pane and the open-source notices.

## All items by status

- **Done and tested** (183): 1-32, 34-102, 104-160, 162-172, 187-200
- **Done, not tested** (0): none
- **Partly done** (1): 173
- **Missing** (0): none
- **Wrong** (0): none
- **In progress elsewhere** (12): 174-185
- **Not applicable** (7): 33, 103, 161, 186, 201, 202, 173a (33: no large title, D3; 103: no such Android API; 161 and 202: Mac features; 173a: no Apple push on Android; 186: no printing, D41; 201: iOS visual system)

## Not checked

- How screens look: spacing, colours, animation timing. No screenshots were compared.
- Behaviour that only a device shows: focus and clipboard timing, the share sheet, real screen capture, opening files from other apps, process death.
- Real iCloud, a hosted Git service, and any Android version. Snippets Cloud beyond its placeholder.
- The emulator tests were not run, so whether they pass today is not known from this audit.
