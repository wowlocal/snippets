# Snippets Android rebuild: working plan

Orchestrator's running plan. Updated as waves finish.

## Decisions

- Pure Kotlin. No Swift core, no JNI. The Swift sources under `snippets/Core`, `snippets/Sync`,
  `snippets/Vault`, `snippets/SnippetStore.swift` and the iOS app are the behavioural reference;
  `snippets-linux` (Rust) is the second reference for byte formats. Where Swift and Linux differ,
  Android follows Swift.
- New self-contained Gradle project in `snippets-android/`. The old `app/`, `AndroidCorePackage/`,
  `baselineprofile/` and the root Gradle files are not touched until the new app replaces them.
- Modules: `:core` (pure Kotlin/JVM, package `com.khm.snippets.core`, only APIs that exist on
  Android API 28+, checked by `:core:animalsnifferMain`), `:app` (Compose, namespace
  `com.khm.snippets.android`, debug id suffix `.debug`).
- Toolchain: Gradle 9.9.2, AGP 9.5.3, Kotlin 2.4.21, Compose BOM 2026.06.01 (material3 1.4.0,
  adaptive 1.2.0), Navigation 3 1.2.2, JDK 17. compileSdk 36 (android-37 is not installed).
- Feature target: parity with the iPhone/iPad app where Android has an equivalent, plus the
  Android-only text action. Providers: none (local only, the default), Git (HTTPS token and SSH,
  encrypted and plain-text), iCloud (below), Snippets Cloud (build flag, off by default).
- iCloud: the owner reversed the first "no iCloud" decision on 2026-12-25. Android reaches the existing
  library through CloudKit Web Services, and gets the keys from an Apple device by a one-time link
  code. Design: `spec/05-icloud.md`, `design/screens-icloud.md`. Only in builds with an Apple API
  token. Not for accounts with Advanced Data Protection. Go/no-go after the owner's experiments
  E1-E6 (spec §11); the transport is not started before that.
- Code scanner: build types with iCloud or Snippets Cloud contain Google's (Play services, no camera
  permission) since the first user found the link code painful to type (2026-12-27). Google gets usage
  data from it, not the code (`spec/05-icloud.md` §9). The owner may still decide against it:
  `snippets.scanner=false`. Before a release with it, the privacy policy and the Data safety form name it.
- Byte compatibility is proven by vectors emitted from the Swift implementation
  (`tools/swift-interop`) and by live interop against `git http-backend`, not by reading code.
- Single process; one in-process mutex per storage root. Local state files (`base.json`,
  journal, `state.json`) are Kotlin-owned: current schema only, no legacy migrations.
  `snippets.json` stays parse-compatible with Swift.
- Timestamps are raw doubles since 2001 end to end. Tag/keyword folding matches Foundation through
  a generated table (`tools/foundation-tables`).
- HTTP: OkHttp in `:core`, redirects and retries off. SSH: `mwiede/jsch` with an Android Keystore
  P-256 key signing through the `Identity` interface, and Bouncy Castle for its post-quantum key exchange only.
- Secure copy: clip marked sensitive, cleared after 60 s. Revealed secure bodies stay hidden from
  accessibility services. `FLAG_SECURE` on secure and recovery screens. Cancelled authentication is
  silent. Vault session 5 min idle / 30 min max, locks on background.
- `:core` exposes typed halt/failure codes; the app phrases them.
- Recovery-claim identity: per-launch random owner id.
- Backup payload dates: reader accepts both number and ISO forms; writer follows Swift (numbers).
  Swift and Linux disagree here today; report to the user.

## Documents

- `spec/01-library-and-sync-engine.md`, `spec/02-crypto-vault-backup.md`, `spec/03-git-sync.md`,
  `spec/04-snippets-cloud.md`: porting briefs. The Swift source wins over a brief.
- `spec/05-icloud.md`: a design, not a port: iCloud on Android, linking, work breakdown.
- `ux-inventory.md`: screens, strings, 202-item parity checklist.
- `design/research-*.md`: Mobbin research. `design/DESIGN.md` and friends: the design spec.

## Package ownership in `:core`

| Package | State |
|---|---|
| foundation (`text`, `clock`, `io`, `model`, `json`, `codec`), `crypto`, `canonical`, `git` wire | done, reviewed |
| `wire`, `sync.transport`, `sync.testing`, `state`, `sync.base`, `library`, `merge`, `search`, `placeholders`, `assist`, `interchange`, `settings` | done, independent review running |
| `vault`, `backup` | done; on `LibraryTransaction` |
| `projection`, `sync.journal`, `git` (formats, transport) | done; checked against the real Swift code |
| `sync.engine` | done; compared with the real Swift engine; review findings fixed and verified |
| `git` (SSH connector, setup) | done, with screens; HTTPS and SSH setup tested on the emulator against local servers |
| `store` | done, wired to the app |
| `sync.app` (bridge, coordinator, provider selection) | done and wired to the app; two installations sync through a local Git server on the emulator; the wiring and its follow-ups are reviewed and fixed. Open: a deleted snippet that comes back in very rare histories, and Start Empty during an unfinished conflict, which can delete text that was never sent; both are being fixed |
| `icloud` | client, transport, link file and vault join done against a simulated iCloud; setup and provider selection after the coordinator; the owner's experiments E1-E6 decide release |
| `cloud` (Snippets Cloud) | done, reviewed twice, off by default (`snippets.cloud`, `snippets.cloud.url` in `local.properties`); tested against a simulated server only. Before it is switched on, the owner decides on one vault key per library and on the open questions in `spec/04-snippets-cloud.md` |
| `:app` | runs on the real store, vault, backup and Keystore; Sync, Git and iCloud screens done, 17 review findings fixed; iCloud sign-in requires an Auth Tab; syncs. The parity audit is closed; typing that meets a remote change is merged and reviewed, and text that a failed save left behind is kept and offered again (`design/screens-secure.md` §3.2 lists every place that holds it). Tested on API 28, 31, 35 and 36, on 28, 31 and 36 with an earlier version; one test there timed out once on API 36, cause unknown. Not tried: a real phone, a hosted Git service, real iCloud, HTTPS sync in the minified build, API 29, 30 and 32-34 |

## To tell the user at the end

- Backup payload date disagreement between Swift and Linux (brief 02, H2).
- Swift placeholder resolver traps on `{date "}` (brief 01).
- Linux tag folding differs from Apple outside Latin/Greek/Cyrillic (brief 01).
- compileSdk 36 holds Compose/Lifecycle/OkHttp one release back.
- Confirmed by running Swift: `snippets-linux/tests/fixtures/backup-v1.json` opens in Swift with
  its secure record's dates lost (ISO strings become `distantPast`).
- Swift quirks found by the interop tool: a recovery code pasted with CRLF fails `wrongLength`;
  a changed `backupID` reports `wrongPassphrase`; `SyncEnvelope.parse` accepts schemaVersion <= 0;
  `C:/Users/...` parses as scp-style SSH; trailing `.git/` stays in the SSH canonical identity but
  not the HTTPS one; `{date format="it''s"}` resolves to an empty string.
- `vault.json` timestamps round through whole milliseconds since 1970; Kotlin reproduces the
  arithmetic (vector V14).

- More Swift-side findings from the utilities port: `{date:BBBBBB}` crashes `DateFormatter`
  (SIGSEGV); on iOS one enabled secure snippet without a keyword makes every keyword warn and
  suppresses suggestions; creation links with a raw space or stray `%` are not percent-decoded.
- Swift's merged tag order is nondeterministic for some non-NFC tag pairs (foundation review).
- Android refuses repository addresses whose path has a non-UTF-8 percent escape (Swift collapses
  the identity to the host root).

- Swift sync never converges when two devices both add different tags to the same record (for
  example ancestor `["work"]`, one side adds `urgent`, the other `draft`): each round restamps and
  re-submits both records forever. Reproduced with two real Swift engines (9 of 16 scenarios).
  Smallest fix: standard three-way rule for the tag list (if one side equals the ancestor, take the
  other side's list). It changes synced bytes, so it needs a coordinated protocol change in Swift,
  Linux and Kotlin. Not implemented on Android.

- **Swift sync can lose an edit** (journal port; reproduced with the real `SyncEngine` over a fake
  library): when an ordinary conflict copy is staged but not applied (crash, failed apply, or the
  library changed mid-round), the next round publishes the copy's deletion. Checkpoint repair also
  drops an edit that was offered but never reached the server. Six smaller journal/engine defects
  in the same report. Fixed in Kotlin; the owner was asked about the Apple apps on 2026-12-25.
- More Swift sync defects from the engine port (Kotlin avoids them):
  - Swift sends the frozen first version of a conflict copy over a later one. Two Swift devices can
    then swap versions for ever (one shared-library run ended so), and a simulation lost the newer text.
  - A text restored by undo can be replaced when the reply to its deletion or edit was lost.
  - Losing versions attached again after a clean-up are published again: a Swift device stopped for
    good at its own evidence.
  - A conflict copy that is made ordinary, deleted and restored within moments loses its provenance
    and stops every other device.
  - A recovered library that still carries an unsealed losing version stops in every round (read, not
    reproduced in Swift).
  - Repairs and key changes forget confirmed ancestors; a new halt can be dropped or cleared by an
    unrelated recovery.
- One snippet over the record size limit stops sync for the whole library, and the stop does not name it
  (same rule in Swift; read, not reproduced there). Kotlin will hold back only that record.
- A device without a vault that edits a snippet another device has just secured probably waits for ever
  once the snippet is ordinary again (Swift saves in the same order; read, not reproduced there).
- A library file that is missing at launch probably counts as deletions in Swift (read; the Kotlin port of the
  same behaviour deleted four snippets from the backend without a review). Android will stop and ask.
- **"Synced" shown too early** (confirmed with the real Swift engine in 86 of 400 scripts; fixed in Kotlin):
  `SyncEngine.sync()` ends `.idle(lastSync: now())` without looking at `retryableRejections`. When a large
  upload is cut off, Git reports the records it did not send as `.rateLimited`, so the round looks finished.
  Nothing is lost; the rest goes out in a later round.
- **Start Empty can delete unsent text** (reproduced in Kotlin; Swift has the same shape, read, not run): while a
  conflict is unfinished, its unsent copy and a later unsent edit are deleted here and on the backend. Fixed
  in Kotlin.
- A conflict whose source is nowhere any more is never released (the live comparison with the Swift journal shows it
  in 12 of 3000 scripts; an endless retry was not reproduced in Swift). No text is lost. Fixed in Kotlin.
- A deleted snippet can come back when the app ends between applying a fetched version and confirming it (reproduced
  in Kotlin; Swift read, not run). No text is lost.
- **Snippets Cloud is not ready to turn on** (off in the Apple apps; found by reading, the first also by running
  that part): `PendingRecovery` is saved without its nil fields, but reading it back requires all five keys and
  then deletes the record, so an interrupted first setup can lose a new library's only key.
  `SnippetsCloudTransport.submit` refuses more than 50 records, and the engine offers all pending ones at once.
- **Swift sync can stop for good** ("an incoming secure conflict snapshot was malformed") with Apple devices
  only: a device still owes the copy of an earlier conflict when a new secure conflict of the same snippet
  arrives. `heldConflictCopyIntents` returns the copies of all conflicts of that snippet, and
  `SnippetLibraryBridge.applyRemote` accepts only those carried by the batch. Three devices; 12 of 450
  conflict-heavy random histories, none with two devices. Check Again does not help; no text is lost. A fix of
  a few lines with a failing test is ready for the owner's decision. Kotlin filters these copies.
- **Swift can leave two devices with different texts** when a conflict copy is in a conflict itself. Kotlin
  no longer sends such a copy with its own sealed losing version inside: that version goes out first as a
  record, and then the copy without it (`NestedCopyTest`). Five points for the Apple apps; "run" means the
  real Swift engine did it here, "read" that only its code says so:
  1. Swift sends the copy with the losing version inside, after a change of provider, and at times after the
     online library was replaced (run).
  2. A Swift device whose vault was locked meanwhile later sends its first version of the copy over a newer
     one (run). Devices at rest then hold different texts, and the next edit does not repair it.
  3. Sync stops with "an incoming secure conflict snapshot was malformed" when the original leaves the vault
     during such a conflict (run). The same stop as above, by another way. With a Kotlin sender it has become
     somewhat more frequent in one situation: the online library was replaced, the sender goes first, one
     record is accepted per submit, and the receiver edits the source or takes it out of the vault. Where
     only that is played, 80 of 80 cases stop, and 47 did before Kotlin sent the losing version first; of
     800 mixed cases it is 160 instead of 143. Every text still exists.
  4. Sync stops on evidence it made itself, "prepared conflict-copy evidence was malformed or
     unauthenticated", in the same histories (run).
  5. After an edit of such a copy, two Swift devices can go on sending the same three records to each other,
     over 100 rounds in some cases, until a restart or the next edit (run).

  Also there: a sealed conflict copy that the user deleted comes back after a change of provider, because its
  new seal no longer matches the receipt (read in Swift; reproduced and fixed in Kotlin).
- **Swift loses the text of an undone deletion** (run with the real engine, in-memory library and backend): the
  deletion is sent and its answer is lost, another device writes over it, and the user takes the deletion
  back. The restored text looks like the last agreed version, so the other one replaces it on every device,
  without a copy. After a damaged checkpoint Swift keeps both. Kotlin keeps both in either case
  (`UndoneDeletionTest`, `SyncJournal.mergeAncestor`).
- Needs a rule shared by Swift, Linux and Kotlin: a deleted secure record of another vault stops a device
  that has a different vault for good.
- **Swift Git setup can lock everyone out of a library** (read, not reproduced in Swift; tested in
  Kotlin): when a push gets no answer and the repository still looks unchanged, create, New
  Recovery Code and Replace Keys delete the new keys. The push can still land later, and then no
  device holds its keys. Kotlin keeps them.
- **The iPhone editor can write an old secure body over a newer one** (read in
  `PhoneSnippetEditorViewController.swift`, not reproduced): a remote change of a revealed secure
  snippet runs `bindFromStore`, whose `cancelReveal` ends in `redactSecurePlaintextAndPersist`. That
  saves the text on screen even when nothing was typed, with a newer clock, and keeps no copy.
  Kotlin saves only typed text, and keeps the other version.
- **Swift undo can bring back plaintext** (Mac and iPad; checked with the real
  `SyncMerge.rebaseSnapshot`): a snippet edited in this session and then made secure keeps its
  earlier plaintext in the undo history, and undo writes it back beside the secure record. Fix:
  erase the snippet from the history on promotion. Kotlin already does.
- Swift writes an encrypted backup without pending edits when they cannot be saved, silently (read,
  not reproduced; Kotlin refuses the backup).
- After a move of a secure snippet fails without a crash, Swift keeps both copies until relaunch
  and an edit to the losing copy is dropped.
- Plain-text Git: a hand-made copy that keeps the `-<id8>.md` ending and sorts first takes over the
  original's id (read, not reproduced; Kotlin matches Swift).

## Working notes

- Commits go to `feature/android-kotlin` (pushed), built without switching the checkout, via the
  orchestrator's helper script. Commit each piece when its agent reports tests green.
- Vectors: `core/src/test/resources/vectors/swift/{sealed,open}`, tool `tools/swift-interop`.
- App UI is built against contracts with fakes first, then wired to `:core`.

## Follow-ups queue (small, do in a consolidation pass)

- (done) App wiring. Saving takes 0.25 s at 1,000 snippets and 0.9 s at 10,000 (non-debuggable
  build, busy emulator), off the main thread.
- Git: a push of 24 MiB holds several copies at once (records, pack, request body) and did not fit
  into 160 MB of heap in a JVM test. Phones give an app 192 to 512 MB. Only a library with dozens of
  snippets near the 900 KB limit gets there; `GitPack.build` makes one copy too many.
- `GitSyncTransportDataPlaneTest.aBatchOfLargeRecordsIsSplitByItsSize` failed once on Mojo and never
  since (50 runs under load, three more full suites). It needs 200 to 300 MB, and the test JVM had 512 MB:
  it has 1 GB now, and a failure prints its exception.
- Engine: `journal.json` is at schema 6 (Swift: 5) for the optional keys `seen` and `missingFromRecovery`.
  Schema 5 is read as well; an older build stops at 6 as too new. `arrivals` came without a number of its
  own, and a build from before it calls the file unreadable. No released build is affected.
- Engine: putting back an older library replaces an unsent text of the same record, which is then only in
  the damaged file that is kept (Swift too). A deletion is undone when the process died before a version
  merged with a change made here was recorded (`theDeletionOfAMergedVersionStays`). Nothing is lost then.
- Engine: a deletion can also be undone after a change of the transport key, when a version had arrived
  that the base does not have yet and the process dies in the first round under the new key, between
  writing the sidecar and the journal: the reading that proves the deletion is then in neither. The
  snippet comes back; nothing is lost (`LettingGoReviewTest.anArrivalUnderAnotherKeyCostsNoText`).
- Engine: a conflict that waits for a losing version the backend refuses for good waits as long as that
  lasts, also when the user deletes that version. Only this conflict waits; its texts are here, the
  other records go on, and the state names the reason. The same holds for every conflict (Swift too, read).
- Engine: an unfinished conflict sent with a losing version inside by a build from before `NestedCopyTest`, and
  without an answer, is sent again exactly as it was. Only then can this app still send that shape.
- Engine, long simulations: `twoDevicesThroughResets` seed 713788 loses a text. The user undoes a deletion after
  the library was recovered without that snippet, and the old text goes over the newer one of another
  device without a copy. The app offers Undo only while its message shows, so not there. Not fixed.
- Engine: when `journal.json` itself is damaged, a repair does not know what was sent without an answer. A
  deletion or an edit that was taken back then still loses to another device's version (`CheckpointRepair`).
  By reading, not by a test.
- Engine: a repair of `base.json` cannot tell an offer that was refused from one that is open. If the process
  died between the base and the journal just before, a snippet may get a conflict copy that nobody needs.
- Engine: a review writes the journal and then empties the base. If the process dies in between, the repeated
  review forgets a version that was seen but not yet in the base (`Entry.seen`), and takes the older one for
  the ancestor. That can make a needless copy, or bring back a snippet that was deleted. No text is lost.
- Engine, long simulations: a deletion comes back in `twoDevicesThroughResets` seeds 807235 and 832477,
  `threeDevicesWithAVault` seed 814811 and `twoDevicesBesideAnAppThatBringsConflictsBack` seeds 827925 and
  842891. The causes are not known yet; in some an edit on another device may have won, which would be right.
- Engine, long simulations: `largeRecordsThroughResets` seed 52121 loses a text. After two changes of account
  and a replaced library an edit that was never sent gives way to a deletion on the other device. The cause is
  not known yet.
- Comparisons with Swift, one case each. `journal-differential` seed 271228: after a review Swift gives a
  conflict copy a new version and Kotlin keeps the one in the library. `projection-interop` seed 271228,
  engine script 89: Swift has sent a rename of a conflict copy when the round ends, in Kotlin it still
  waits. The same seed, projection: a date in the year 5,800,000 is written differently.
- Engine, simulations: `twoDevicesBesideAnotherVault` seed 1005436 never settles, and in
  `twoDevicesBesideOneWithoutAVault` seed 1013402 a deleted text comes back. Both are the same at 3e95cec4,
  before the changes to conflicts inside conflict copies.
- Engine: `threeDevicesWithDifferentVaults` seed 323006 stops a device at the deletion of a secure record of
  another vault that it never had: the shared rule above that is still missing.
- `InMemoryTransport` marks only the first page of a paged snapshot as a full resync (both languages).
  The engine stops at that, so every real transport has to mark each page.
- Tests with a wall-clock limit fail when the Mac is overloaded (three did at load 167 and passed on
  Mojo). Repeat them there before looking for a defect.
- Before each release: connect over SSH with a minified build, to an `sshd` with `LogLevel DEBUG1` whose log
  must say `kex: algorithm: mlkem768x25519-sha256`. R8 once moved a JSch class and broke SSH only there; the
  rules are in `snippets-core-jsch.pro`, and no automated test guards them.
- `git_key_rotation` has no diagnostics event yet (`GitSyncSetup.onKeyRotation` is not connected).
- Gboard shows the text of a sensitive clip in its suggestion strip (seen on the API 35 emulator),
  although the clip carries `EXTRA_IS_SENSITIVE` and the system's own overlay hides it.

- (done) `core.merge.ConflictCopies` names a copy for every date as Foundation does, also before
  year 1 and after 9999, so a bad date never stops sync.
- `RemoteApplication.installEvidence` copies the library and the vault's records once for every
  record that carries losing secure versions, under the library guard. Not measured; let the
  materializer look ids up in `Work`'s indexes.
- `tools/swift-interop/checks/merge-differential`: the default of 6000 triples runs the test JVM out
  of memory while it writes `input.json`. Pass `MERGE_DIFFERENTIAL_COUNT=3000` until the input is
  streamed or the default lowered.
- (done) move `SecureSnippetStore` onto `core.library.LibraryTransaction` (state agent's
  report). Today the promote/demote crash marker is never saved (`MoveMarkerStore.None`), so an
  interrupted demotion would be silently undone, and `LibraryVaultTransaction` can delete a vault
  that still holds records. Then delete `LibraryVaultTransaction`, `MoveMarker*`,
  `RecordingMarkers` and their test; use `transaction.pendingMarker()` in
  `reconcileInterruptedMove`.
- `vault/SecureSnippetStore.kt:743,946` catch `Exception` around `KeyWrap.unwrap` and report
  `IncorrectRecoveryCode`; catch only the wrong-key failures so `CryptoUnavailable` surfaces.
- PBKDF2 is 1.88x faster (317 ms per 600k rounds on this Mac); measure on a device before deciding
  on a hand-written SHA-512 compression.
- Deep-link host with a raw leading BOM keeps it (Swift's `URL.host` drops it).
- App: the one-time library swipe tip snackbar shows up over the editor after navigating; the
  search field still gets IME word suggestions (spec: no autocorrect or suggestions).
- App: date+time placeholders on device join with ", " where Apple writes " at " (148 of the 173
  remaining L05 differences on ICU); Android has no public API for the "at" pattern.
- App: release APK still contains the component library's preview sample text.
- `core.json`: list an object's keys and read a number as written; then fold `core.vault.LenientJson`
  (about 170 duplicated lines) into it.
- `tools/swift-interop/README.md`: the vault millisecond formula rounds halves toward the later
  instant, not `round(...)` (differs only before 1970).

- `core.json`: raw-text accessor on `FoundationJsonNode.Number`; compact mode in
  `FoundationJsonWriter`. Then fix the share-link `version` edge in `core.interchange`.
- Move `core.search.SwiftStrings` (hasPrefix, contains, split) into `core.text`.
- App: `android.icu`-backed `DateRenderer` (ICU pattern semantics, CLDR closer to Apple's) and
  re-run the L05 allow-list on device.
- Git transport must use the cache's atomic install and serialise cache access.
- Utilities review (independent) still owed; wire review still owed.
- On-device (instrumented) runs of core: Inflater, IDN, Normalizer, AES-GCM/PBKDF2 providers,
  fsync/atomic move, PBKDF2 600k timing.
- Crypto review: instrumented tests of `core` crypto on API 28 and API 36 devices/emulators
  (`androidTest`, no app UI), each asserting the provider it ran on:
  - V01-V10 and every `fixtures/review-crypto` fixture (`SwiftDifferentialTest`,
    `HostileInputTest`, `LeadingByteOrderMarkTest`, `ClosedKeyringTest`) under Conscrypt;
    assert `Cipher.getInstance("AES/GCM/NoPadding").provider` and the `Mac`/`MessageDigest`
    providers are `AndroidOpenSSL`, and that a bad tag throws `AEADBadTagException` (not another
    `GeneralSecurityException`, which would now surface as `CryptoUnavailable`).
  - PBKDF2-HMAC-SHA512 at 600,000 rounds for both `MacPbkdf2HmacSha512` (keyed `MessageDigest`
    clones; confirm Conscrypt's SHA-512 clones, else the `Mac` fallback is taken) and
    `macDerive`/`JcaPbkdf2HmacSha512`: wall time and allocations/peak memory per derivation on a
    slow phone; cancellation latency of `PassphraseKdf.deriveSuspending`.
  - UTF-8 encode/decode edge cases on ART: unpaired surrogates, U+FFFD, astral scalars,
    over-long and truncated sequences, a leading U+FEFF (`Utf8.decodeStrict` drops one).
  - Normalisation fixtures on API 28: `fixtures/foundation/precomposed-*` (Foundation's
    precomposition, must be device-independent) and the NFC-based ones (`nfc`, canonical
    equality), whose results follow the runtime's Unicode version.
  - Canonical JSON and `SwiftDouble` fixtures (`canonical.tsv.gz`, `doubles.tsv.gz`,
    `double-digests.txt`) on ART.
  - Recovery-key fixtures (`recovery.tsv.gz`) on ART.
  - HMAC with an empty key (`SecretKeySpec` refuses one; the one-zero-byte substitution and the
    keyed-digest path must agree on Conscrypt).
  - Seal/open of bodies near the 674,815-byte canonical ceiling (`SyncMerge.maximumWireCanonicalBytes`):
    time and memory, padding to the next block, round trip.
