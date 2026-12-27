# Cloud sync and secure snippets

How the snippet library survives being written by more than one thing at a time, how it will
travel between devices, and how a snippet can hold a secret without that secret ending up in a
clipboard manager, a plaintext sharing export, a log, or a backend operator's database.

Read `docs/frecency-ranking.md` first if you want the house style for this kind of document; the
merge here reuses its join-semilattice reasoning, and its privacy boundary is one this design is
required not to break.

---

## iOS launch and foreground responsiveness

The iPhone and iPad roots render the persisted local library independently of cloud
availability. The account-scope checks below fence the sync data plane; they must never
become a prerequisite for displaying or editing snippets already on the device.

Security.framework calls have no useful UI latency bound, including existence checks
and queries for absent items. iOS loads vault metadata locally, then checks key availability
and publishes/adopts the shared identity on background workers. Wire-key preparation and
convergence checks also run off MainActor. Pending preparations coalesce sync requests,
and disabling or replacing sync drains the preparation before starting a new generation.
A missing wire key during an established round's refresh never mints a replacement.

Cloud setup/erase markers are checked asynchronously during startup. Their recovery and
validation remain fail-closed. CloudKit transport entry points explicitly leave the caller's
actor: with Approachable Concurrency, merely marking an async method `nonisolated` does
not keep its synchronous container/checkpoint work off the UI thread.

`SyncLifecycleTests` exercises cached-library access with deliberately blocked Keychain,
cloud-setup markers, and CloudKit account preflight, plus stale results and rapid re-enable.
The UI launch benchmark uses isolated storage with sync disabled and is therefore only
a baseline; it cannot detect a regression in these enabled-sync paths by itself.

## 1. What is built, and what is not

| Phase | State |
|---|---|
| 1. Cross-process locking + three-way merge | **Shipped.** No network, no crypto, no format change. |
| 2. Wire record model, transport protocol, fake transport | Done and exercised by the engine. |
| 3. Secure snippets | Implemented: create, reveal, edit, make ordinary, recovery-key setup/restore, Settings pane. The interactive release check is still open — see below. |
| 4. Sync engine driven by the fake | Done, including the bridge from the two stores to the wire format. `AppDelegate.startSync(with:sealer:)` builds an engine; nothing calls it, because no transport ships. |
| 5. First real backend | Deliberately deferred — see §9. |
| 6. Second backend, conflict UI | Not started. |
| 7. Hosted server tier | Optional; not started. |
| 8. iOS app | Deferred by decision. `snippets/Core/` is already platform-agnostic for it. |

Phases 1–4 are complete. Phase 5 is the next thing, and it is a decision rather than code: pick a
backend, write one `SyncTransport` conformance, and call `startSync`.

**Deliberately no placeholder transport.** An engine that exists but talks to nothing would still
run its loop, write a base file, and report states — all describing a synchronisation that is not
happening. `syncEngine == nil` is the honest representation of "sync is off".

### What has run against reality, and what has not

| | |
|---|---|
| Verified at runtime | The concurrency harness (`Tests/concurrency-harness.sh`), the entitlement-free Keychain store/load/replace/delete/item path including `addItemIfAbsent` (`Tests/Harnesses/KeychainSelfTest.swift`), the publish → adopt → open round trip that replaced the manual vault copy (`Tests/Harnesses/VaultIdentityTest.swift`), the CLI control socket including a refused unsigned peer, and a clean app launch. |
| Proven only against a fake | The whole sync loop. That is the point of Phase 4 — the wire format cannot change after a second device speaks it, so it had to be settled while it was still free to be wrong. |
| **Not automated** | The interactive LocalAuthentication prompt, the data-protection tier (which needs a provisioned entitlement), and an *approved* CLI reveal. All three need a human at a signed, stapled build. |

The old design attached biometric `SecAccessControl` directly to the item. That silently selected
the data-protection keychain and failed with `errSecMissingEntitlement` in today's build; the same
attribute is also invalid on a synchronizable item. The item now uses the selected tier's ordinary
accessibility and `VaultSession` runs `deviceOwnerAuthentication` explicitly before reading it.
The entitlement-free item operations have therefore run for real. Creating a vault, approving an
unlock and reveal, and surviving a Sparkle update are still manual release checks on the exact
signed, stapled artifact.

Phase 1 was worth shipping on its own and does not depend on anything after it.

---

## 2. The bug Phase 1 fixed

The app and `snippets-cli` each did an unlocked read-modify-write of the whole file: decode the
array, edit a private copy, rename a complete replacement into place. Concurrently, that loses
most of the writes — measured at a realistic read-to-write gap, 60 concurrent writers keep 10–18
of their edits. The CLI printed a success receipt for every one.

Every figure here comes from `Tests/concurrency-harness.sh`, which is committed and runnable.

Locking alone does not fix it. A second race survives correct locking entirely:

1. `t=0.00` the user types; the app schedules its debounced write for `t=0.30`.
2. `t=0.28` the CLI writes, correctly, under the lock.
3. `t=0.30` the app writes, correctly, under the lock, from an in-memory array that never saw
   step 2 — and records its own bytes as "what is on disk".
4. `t=0.33` the folder monitor fires, sees bytes matching what the app last wrote, and returns.

Everyone behaved correctly and the edit is gone. `reloadFromDiskIfNeeded` made it worse on
purpose: when a local write was pending it flushed *over* the external change, so any CLI write
landing within 300 ms of a keystroke was destroyed. That was a defensible call before a merge
existed. It is not one now.

**The fix**: one funnel (`LibraryWriter.update`) that takes an `flock`, re-reads *inside* the
lock, and three-way merges when the bytes moved.

The lock alone is still not sufficient, because it can be defeated from outside: `flock` binds to
an inode, so replacing the lock file — a folder restore, a file-syncing tool, a cleanup script —
leaves peers holding locks on different inodes, both believing they are serialized. So every write
also re-reads immediately before writing and confirms immediately after, retrying the whole
transform if the bytes moved either time.

Measured over 60 concurrent writers, three runs each:

| Configuration | Records kept |
|---|---|
| Unlocked read-modify-write (the old behaviour) | 9–18 / 60 |
| Lock file replaced **once** mid-run — the realistic vector | **61 / 61**, three for three |
| Lock file replaced every 5 ms — stress, not a real event | 53–60 / 61 |
| `flock` unavailable, compare-and-swap only | 42–44 / 61 |
| `flock` unavailable, `link(2)` sentinel | **60 / 60**, three for three |

**The compare-and-swap is not a substitute for a lock.** An earlier version of this design claimed
it converged even with no lock at all; the fourth row is what that actually costs. The reason is
structural and no amount of extra re-reading fixes it: A confirms its own bytes, then B — whose
recheck predates A's rename — writes and confirms its own. Both report success and A's record is
gone. More reads move that window; they do not remove it.

That matters because the no-`flock` population is supported on purpose — `LibraryLockPolicy.isFatal`
returns false so a network-mounted home directory does not brick the app — and unlike a contended
lock, the condition is not transient. It is every write, forever, for that user. Hence the `link(2)`
sentinel, which is atomic on exactly the filesystems where `flock` is not. `link` is chosen over
`O_CREAT|O_EXCL` because `O_EXCL` is historically unreliable over NFS.

`Tests/concurrency-harness.sh` reproduces every row. Its gate is a threshold rather than equality,
because the 5 ms churn case is inherently racy and a perfect-score gate fails intermittently on a
healthy tree.

The lock lives on its own zero-byte file rather than on `snippets.json`, because an atomic write
renames the data file's inode away and peers would end up locking different inodes — measurably
the same as no lock at all.

`flock` failing because the filesystem does not implement it falls back to the sentinel rather
than to writing unlocked. A *timeout* is different — it means a peer genuinely holds the lock — so
the caller backs off and retries rather than writing. Both degraded modes are now observable
(`SnippetStore.writeHealth`, and a stderr warning from the CLI) rather than only logged; a user
stuck in permanent no-lock mode previously got no signal whatsoever.

The sentinel owner is host + pid + process start generation, not pid alone. A live process that
has reused a crashed owner's pid therefore cannot hold the old lock forever. Two-line sentinels
from older builds cannot prove that identity; they are treated conservatively while fresh, then
become stealable after the same 30-second stale threshold used for foreign or unreadable owners.

---

## 3. The merge

`snippets/Core/SyncMerge.swift`. Pure, `nonisolated`, no clock, no I/O.

The ancestor is free: `SnippetStore` already tracked `lastKnownDiskData` for an unrelated reason,
and that is exactly the common ancestor a three-way merge needs.

Two invariants, both stated as tests:

1. **Absence is never a delete.** A record missing from one side is a deletion only if the
   ancestor proves it was there and left. Without that proof, absence means "this side has not
   seen it yet" — and treating that as a delete is how a fresh install wipes a library.
2. **An edit always beats a delete.** A deletion the user meant is trivially repeatable. An edit
   a delete swallowed is gone.

Per field: if only one side moved a field away from base, that side wins and **no clock is
consulted**, which is why clock skew between devices barely matters. A clock is needed only when
both sides moved the same field.

**Content is never discarded.** When both sides genuinely changed the body, the winner keeps it
and the loser is preserved as a separate snippet — disabled, keyword cleared, tagged `conflict`.
Its id is derived deterministically (UUIDv5 over the record id and the losing content), so both
devices mint the *same* copy and a third sync is a no-op. With a random id, conflict copies breed
without bound; that is the classic way this feature goes wrong.

That local-file id (`conflict|content|updatedAt`) is only for merges of `snippets.json` on one
Mac. Across devices the identity is defined on the wire, below.

### Conflict-copy identity across clients (wire contract)

Every client — Apple (`SyncMerge.mergeEnvelopeOutcome`), Linux (`merge::merge`) and Android
(`AndroidBridge` reconciliation) — must follow these rules. The 2026-10-03 audit
(`docs/issues/cloud-account-key/01-concurrent-body-loss.md`) lost a concurrent body because two of
them did not.

1. **A copy is a function of the exact losing envelope.** For a plain loser the copy id is
   `UUIDv5(sourceID, "sync-content-conflict-v1|" + fingerprint)`, where `fingerprint` is the
   lowercase SHA-256 of the canonical snapshot `{version: 1, sourceID, sourceHLC, sourceOrigin,
   secure, fields, x: {vault keys only}}`. The copy keeps the loser's fields with the conflict
   name, an empty keyword, `isEnabled = false`, `isPinned = false` and the `conflict` tag, keeps the
   loser's HLC and origin, and carries `x["conflictCopy.v1"] = {version, sourceID, fingerprint}`.
   Any number of devices that preserve the same *published* version therefore mint one
   byte-identical record; the second upload is an exact CAS echo. A copy of the same text from a
   different envelope (for example a device's own merged survivor) is a different version and a
   different record. The shared vectors are `snippets-linux/tests/fixtures/conflict-copy-v1.json`,
   checked by Swift (`SyncConflictCopyVectorTests`), Android (`AndroidConflictCopyTests`) and Rust
   (`canonical_conflict_copies_match_the_cross_client_vectors`).
2. **An unpublished local loser** has no wire envelope yet. Its device derives one
   deterministically from the edit (`HLC.wallMs = updatedAt`, its own device id and origin) so
   the copy identity is stable across retries until the base advances. No other device can mint
   that copy.
3. **Extensions belong to the record.** Re-encoding an edited plain record keeps its `x` bag
   (minus vault keys); in particular a renamed or re-enabled copy keeps `conflictCopy.v1`, which
   every peer uses to verify the deterministic id before accepting the record. This includes a
   copy that is deleted and then restored (⌘Z, an undo toast, a restored file). A tombstone
   still carries no `x`, so the deleting client keeps the identity locally and re-attaches it
   when the id reappears. Apple keeps a body-free, identity-only tombstone in the projection
   sidecar (`SyncLibraryProjection.projectionSidecar`, bounded to the 256 newest). A restored
   copy published without its provenance is an unrelated occupant of a reserved id: every peer
   that still holds the copy stops with a sticky `localLibraryQuarantined` halt
   (`deletedCompletedCopyStillReservesItsIDUntilTombstoneACK`). That happened on 2026-10-04
   when a Mac restored a deleted copy minted by an iPhone (`SyncRestoredConflictCopyTests`).
4. **A CAS version is only ever attached to bytes merged with that version.** After an
   authoritative CAS conflict a client merges the returned value into its intent and offers the
   merge. It never re-offers older bytes — a frozen post-copy source release, a rejected offer —
   under the newer version: that silently overwrites the other device's body, and every peer that
   fetches in between treats the overwrite as a newer edit. If the source of an active
   copy-before-source epoch is merged with a newer authoritative value, the merge *refines* that
   epoch (new copies join its prerequisites; the merged value becomes the post-copy release),
   exactly like `SyncJournal.stageConflictDependency`. Linux queues frozen generations only for
   local decisions and archived restorations.
5. **Only the newest generation of a record is merged.** Apple coalesces each fetched batch to the
   last occurrence per record. Linux applies delta generations in order, but skips a generation
   that precedes, in the same durable page, the version a receipt already confirmed (normally its
   own acknowledged write): merging that ancestor against the newer confirmed value would roll the
   record back or copy a version both sides already superseded.
6. **A recovery round finishes the intent it unblocks.** Settling a frozen offer (an exact echo
   after a lost reply, or a wire-key reseal of confirmed bytes) can expose newer local intent for
   the same record. The production `SyncEngine` runs bounded follow-up rounds
   (`productionFollowUpRounds`) while each round settles offers, instead of reporting Synced with
   the user's edit still unsent until the next trigger.

Known divergence: Apple and Linux pick the surviving body by envelope HLC (ties by canonical
rank), while Android's plain reconciliation still ranks the two snippets by `updatedAt`. Both
bodies are preserved either way, but when Android and another device resolve the same pair
concurrently they can choose different winners and leave one additional disabled copy.

**Tags** are merged as a three-way set. With an ancestor, the add-vs-remove conflict an OR-Set
exists to solve cannot arise — removing needs the tag in base, adding needs it absent from base.
The ancestor *is* the causal context an OR-Set carries per element, already paid for.

### Ties must be symmetric

The first implementation broke exact `updatedAt` ties by stamping the local record with this
device's id and the remote one with a reserved low-sorting id, then comparing. **That does not
converge.** It is asymmetric: run it on device A and A wins, run the mirrored inputs on B and B
wins. Both write their own version, each sees the other's, and they rewrite the file at each
other forever.

Ties are not exotic. `updatedAt` truncates to whole milliseconds, and the app-versus-CLI
collision this whole design exists for is by definition two writers in the same instant.

So the tiebreak is taken from the data: both sides hash the two payloads and pick the same
winner. This gives up "the in-app edit always wins a tie", which was never expressible
symmetrically — and matters little, because a tie is only reachable when both sides changed the
same field to different values in the same millisecond, and content specifically is preserved as
a conflict copy either way.

`Tests/Core/SyncMergeTests.swift` has a `Cross-device convergence` suite that asserts mirrored
inputs produce the same library **and** that the result is a fixed point. Reintroducing the
asymmetric tiebreak fails four of them, including a randomized property test.

### Undo

An undo entry is "the library as it was before my edit", stated relative to the pre-merge local
array. Left alone after a merge, `⌘Z` would persist an array that predates every record the other
writer just added — undo would delete someone else's snippets. So the stacks are rebased.

The rebase is **not** the three-way merge, and using the merge here was a real bug. An undo entry
is a stated *intent* — "put it back to exactly this" — not a competing edit by another device, and
the merge treats it as one. No concurrency is needed to break it: edit v1 → v2, let the CLI write
v3, and the rebase sees base v2, local v1, remote v3, all distinct. That is a content conflict by
definition, so `⌘Z` restored nothing and instead minted a disabled `(conflict …)` record into the
shared library, which then survived every later rebase. `SyncMerge.rebaseSnapshot` replays only
what the snapshot actually changes relative to its own baseline and takes the merged library for
everything else — no clock, no arbitration, no conflict copies.

Above a size threshold the rebase degrades to clearing the stacks, which loses undo history but
never data.

---

## 4. Why `snippets.json` never changes

It stays a bare JSON array of objects with exactly nine keys, pretty-printed with sorted keys. It
will not gain a tenth.

`Snippet.init(from:)` ignores unknown keys and `Snippet.encode(to:)` writes exactly nine, so **any
older binary that opens a newer file silently strips every field it does not understand and
writes the stripped version back.** Sparkle rolls out over days, `/usr/local/bin/snippets-cli` is
a symlink nobody refreshes, and debug and release share the support directory because the app
cannot be sandboxed. A format that cannot grow cannot be stripped.

This is what keeps an old build, a stale CLI, `jq`, `vim`, and a Time Machine restore all
first-class writers. The merge is what makes that safe rather than merely tolerated.

Everything new therefore lives in **subdirectories** — for the reason already documented above
`usageFolderURL`: the app watches the support folder with a `DispatchSource`, and `rename(2)`
mutates the destination directory's vnode, so a sidecar beside `snippets.json` would fire the
monitor on every sync tick and collapse the editor's write debounce.

```
~/Library/Application Support/SnippetsClone/
├── snippets.json          FROZEN. Nine keys. Plaintext snippets only.
├── Usage/usage.json       UNCHANGED. Never syncs. See §7.
├── Vault/vault.json       Secure snippets: metadata plaintext, content sealed.
├── Sync/                  state.json, base.json, journal.json, library-metadata.json,
│                          tombstones.json, library.lock, Quarantine/
├── Backups/               pre-sync-<iso>.json and rolling pre-merge snapshots
└── Tmp/                   mkstemp staging, so an atomic write is ONE monitor event
```

---

## 5. Secure snippets

A secure snippet lives in `Vault/vault.json`, never in `snippets.json` — not even as an empty
`content`. That is a structural guarantee rather than a filter: an old build cannot see the record
at all, so it can never type ciphertext into a chat window, and `exportSnippets(to:)` and
`SnippetDeepLink` cannot leak one because they never encounter it.

### Keys

> **Superseded in part.** This block still describes `K_lib` correctly, but sync no longer uses it:
> the wire has its own key and the vault's identity travels on its own. See "The wire key is not the
> vault key" and "Getting a second Mac working" in §6.
>
> **Decided 2026-08-08:** the vault key lives in the **Keychain**, with no mandatory passphrase.
> `K_lib` is stored with `kSecAttrSynchronizable` when the entitlement is present so iCloud
> Keychain carries it between devices. The app separately requires Touch ID or the login password
> before reading it. Say the consequence plainly rather than burying it: the guarantee now
> rests on Apple's iCloud Keychain rather than on something only the user knows, so an attacker who
> compromises the iCloud account *and* passes its device-approval step reaches the secrets. The
> passphrase implementation below is used by the explicit password-protected encrypted-backup
> action, but remains off the primary vault path. Vault creation instead makes a printable recovery key and stores an
> authenticated recovery wrap only after the user confirms that they saved it.
>
> Note also that `kSecAttrSynchronizable` requires the *data-protection* keychain, which requires
> `keychain-access-groups` + an embedded provisioning profile + Keychain Sharing on the App ID.
> Without that portal work the key can still live in the login keychain, and secure snippets work
> fully on one Mac — they just cannot sync.
>
> `KeychainSecretStore` picks between the two at runtime by reading the running binary's own
> entitlements (`SecCodeCopySelf`), not from a build flag — a flag would be wrong in both
> directions. The same binary therefore does the local tier today and the synchronizable tier the
> moment the entitlement appears. On first read after that upgrade it copies and verifies the old
> login-keychain item in the new tier before using it; the legacy copy remains as rollback safety.
> Verified: when `keychain-access-groups` and the application identifier are absent, detection selects the local tier.
>
> Biometry is deliberately **not** a Keychain item attribute. On macOS, adding
> `SecAccessControl` routes this generic-password item to the data-protection keychain even in the
> local tier, producing `-34018`, and synchronizable items reject it. `VaultSession` evaluates
> `deviceOwnerAuthentication` and only then reads the ordinary item. This keeps one compatible
> storage representation in both tiers while retaining an explicit human-presence gate in the app.

A random 256-bit library key `K_lib` is the root and is never used to encrypt anything directly.
Per-purpose subkeys come from HKDF-SHA256:

- `K_rec(id)` — per record, so a 96-bit GCM nonce cannot collide across the library.
- `K_hash` — for the keyed content hash.

`K_lib` is also wrapped under a printable 128-bit recovery key at vault creation. That wrap is the
way back when a migration or entitlement change loses the Keychain item: Settings accepts the
printed key, authenticates the wrap against this vault's `kid`, and restores the item. Older vaults
without a wrap are offered one whenever they are unlocked. The implemented passphrase format uses
PBKDF2-HMAC-SHA512 with 600 000 pinned iterations. No UI creates a passphrase wrap inside the live
vault; the encrypted-backup format reuses the KDF to wrap its own independent random export key.
Its `alg` field preserves the future upgrade path to Argon2id.

Every AEAD operation binds an AAD covering version, scope, record id, and the deleted flag, so a
ciphertext cannot be replayed under another record's identity. There is deliberately no
"verifier" field: the AEAD tag already rejects a wrong passphrase, and a second oracle buys
nothing.

### The content hash is keyed

`VaultRecord.contentHash` is `HMAC-SHA256(K_hash, plaintext)` truncated, **not** a bare SHA-256.
`vault.json` is plaintext on an unsandboxed disk, and an unkeyed hash of a six-digit code or
`hunter2` is recoverable offline in seconds. The hash exists so a **locked** vault can still take
part in a merge, and so a fresh GCM nonce does not look like an edit.

The wire envelope's top-level `contentHash` has a different job: it is the SHA-256 of the body
bytes in `fields`, which for a secure record are already the stable sealed value. The vault HMAC
travels separately as `x.vaultContentHash`, inside the encrypted blob. On import only that keyed
value may populate `VaultRecord.contentHash`; writing the envelope digest there would replace a
plaintext HMAC with a hash of ciphertext and break locked merge comparisons.

### What is deliberately not protected

- **Metadata.** A secure snippet's name, keyword, and tags are plaintext in `vault.json`. This is
  non-negotiable: the `CGEvent` keyword matcher runs with the vault locked and the app
  backgrounded, so encrypting the keyword means no trigger detection can exist at all. An attacker
  with the file learns that a secret called *AWS prod root key* exists, not the secret.
- **Someone at the unlocked Mac.** They can open the app and click Reveal.
- **Any process running as the same user** that drives our own binaries. Verifying an IPC peer's
  code signature proves *which binary* is calling; it proves nothing about *who told it to*.
- **Memory.** Swift `String` cannot be reliably zeroed — short strings live inline and copy by
  value, longer ones are immutable and COW-shared, and `NSTextField.stringValue`,
  `AXUIElementSetAttributeValue`, and `JSONEncoder` all take copies out of reach. Plaintext is
  kept as bytes until the final hop. Secure expansion moves the decrypted `Data` immediately into
  a one-owner raw allocation, wipes the source best-effort, and erases that controlled allocation
  with `memset_s` before insertion starts. The final transient `String` references are discarded
  after insertion, but claiming they were physically zeroed would be false.

### Expansion

`enabledSnippetsSorted()` — the auto-expansion path — does **not** include secure records. Its not
containing them is the structural gate that makes "a secret is never typed by an unauthenticated
keystroke trigger" true, rather than a policy a later refactor can quietly drop. The merged view is
`snippetsSortedForDisplay()`, which supplies content-free shells to both the main list and the
suggestion panel; suggestion rows mark them with a lock and `Secure`.

Explicitly accepting a secure suggestion is a separate one-use path. It asks
`deviceOwnerAuthentication` on every acceptance even if the five-minute editor reveal window was
already open, decrypts exactly one record, and drops the in-memory vault key and authentication
context before returning the plaintext lease to the injection engine. Authentication can take
seconds, so the engine then restores the original target and re-proves the exact trigger before it
deletes or inserts anything. Cancellation and every failed revalidation wipe the lease too.

### Where content could escape, and what stops it

| Path | What stops a secret going through it |
|---|---|
| `snippets.json`, share export, the undo stack | Secure records are never in `SnippetStore.snippets`. Structural — nothing to filter. The separate encrypted-backup action copies already-sealed vault records and wraps `K_lib`; it never writes a plaintext secure body. |
| Share deep link | `SnippetDeepLink.url(for:isSecure:)` has **no default** for `isSecure`, so omitting the check does not compile. |
| Auto-expansion from the keystroke buffer | Secure records are absent from `enabledSnippetsSorted()`. |
| Authenticated suggestion expansion | Every explicit acceptance gets a fresh LocalAuthentication context. `VaultSession.withOneUseAuthentication` locks before prompting and on every exit; `SecurePlaintextLease` zeroes its owned byte allocation on success, refusal, cancellation, and deinit. |
| Clipboard managers | Secure expansion prefers the Accessibility write path, which never touches the pasteboard. Where the pasteboard is unavoidable, `TemporaryPasteboardLease(isConcealed:)` sets `org.nspasteboard.ConcealedType` and `TransientType` — a **courtesy, not a control**: there is no AppKit constant, managers honour it only by convention, and anything that ignores it still sees the text. |
| The snippet list and suggestion panel | A secure main-list row renders `••••••••`, and a suggestion row shows a lock marker. Both carry a shell with `content == ""`, so there is nothing to render even if either view forgot. |
| macOS secure editor | AppKit's application-wide and per-view protected-content accessibility contract is armed before decryption. Ordinary NSTextView drawing is suppressed and the visible viewport is rasterized only into an `AVSampleBufferDisplayLayer` with capture prevention enabled. Plaintext pixels are shown only while the real pointer is inside the active key window's editor. Copy/cut, pasteboard writes, dragging, Services, sharing, Find, speech, Quick Look, text checking, completion, and Writing Tools are denied while secure mode is active; derived preview and name-placeholder surfaces stay empty. |
| Vault session lifetime | User-facing secure-content use slides a five-minute idle deadline, capped at thirty minutes from authentication. Background sync may use an already-unlocked key but does not slide that deadline. Deadlines are checked on every key access as well as by a timer. Sleep, screen/session lock, screensaver start, and iOS backgrounding lock immediately, with a synchronous pre-lock editor flush before the key is discarded. |
| Two-file moves | `LibraryTransaction` — one lock over both files, destination written before source removal, crash marker. A mixed-direction sync batch first writes an intentional duplicate state. An interruption duplicates, never disappears. |

The macOS protected renderer and hover policy are exposure reductions, not an absolute
confidentiality or DRM claim. A physical camera can record the body during the hovered
interval, and privileged/debugging software can operate outside AppKit's accessibility
and capture contracts. The supported Screenshot/QuickTime/ScreenCaptureKit verification
matrix is documented in `docs/secure-capture-manual-verification.md`.

### The CLI can ask for a secret; it cannot take one

`snippets-cli reveal <keyword>` sends a request over an `AF_UNIX` socket to the running
app, which prompts a human, naming the calling program. The CLI holds no key and has no
code path that decrypts. `get` on a secure snippet reports that it is secure and points
at `reveal` rather than saying "not found", which would send someone off to recreate a
secret they already have. `list` includes secure snippets as content-free shells, so
their keywords cannot be accidentally reused.

**For `reveal`, verification is one-directional.** The app checks who is calling it; the CLI does
not check who answered. A same-uid process can unlink the socket and rebind it, then return
a string of its own choosing to `snippets-cli reveal` — the CLI prints it and exits 0. No
secret is disclosed (the attacker supplies a value, never obtains one), and the same
attacker has cheaper routes to the identical outcome: `SNIPPETS_SUPPORT_DIR` is honoured at
runtime, and `/usr/local/bin/snippets-cli` is an unprivileged symlink when that directory is
user-writable. Worth knowing before anyone pipes `$(snippets-cli reveal …)` into something
that matters.

`add --secure` uses the same approval and one-use authentication flow
with a Save prompt. Before reading any input source or sending a body, this command verifies the
server's audit-token identity, Apple signing anchor, team and app identifier. It refuses
unknown peers, older servers, duplicate keywords, and a vault that has not been set up.
The input body (non-empty UTF-8, at most 256 KiB) travels only over the local socket and
is sealed directly under the shared library lock. Neither `snippets.json` nor the
success receipt receives plaintext. Metadata remains public. Install the updated app
and bundled CLI together: older CLI builds ignored unknown flags.

The server checks the caller's audit token (`LOCAL_PEERTOKEN`, not `LOCAL_PEERPID` — pids
are reused) and its code signature against the team identifier. **That proves which
binary is calling and nothing about who told it to.** Any script running as this user can
execute the genuine CLI; that is what "running as the user" means. The signature check
stops a *different* program impersonating ours, and the human prompt is the actual
control — which is why it is not suppressible, names the process, and is rate-limited to
five per minute. Consent has a 30-second deadline; prompt work is dispatched off the socket's
serial accept queue, so one unanswered request cannot wedge every other CLI command. A prompt that
appears often enough is a prompt people dismiss unread.

Verified end to end: the signed CLI is answered, an unsigned client gets `refused`, the
socket is removed on quit, and `reveal` on an unknown keyword returns exit 6 without ever
raising a prompt. The approved path — a real reveal — still needs a human and has not
been exercised.

### Terminal reveal: the login password instead of the desktop (opt-in, per Mac)

`snippets-cli reveal --terminal <keyword>` is for SSH or Rex sessions where nobody is at the
Mac's desktop to click Reveal and answer Touch ID. It asks for the macOS login password on the
controlling terminal (`readpassphrase`, echo off, `/dev/tty` only — never argv, the environment,
stdin or a file) and the app verifies it with Open Directory (`ODRecord.verifyPassword` on the
record whose uid is the app's own), without `sudo` or a privileged helper. Accepting `sudo`
was rejected: cached timestamps and `NOPASSWD` mean a successful `sudo` proves nothing fresh.

**What it gives away.** While it is on, anything that can run commands as this user and knows
the login password can reveal every secure snippet, one request at a time. Per-reveal
authentication does not make the password single-use: a program that captures the password
when the user types it to reveal one snippet can reuse it for all of them, and the rate limit
only slows that down. A program that already controls the desktop *and* knows the password
could do the same through the desktop prompts; the new exposure is shell access plus the
password without the desktop. Desktop control without the password is still not enough on
either path. The Settings warning says this in those words.

Controls, in the order a request meets them:

1. **Off by default, per Mac.** Turning it on (Settings → Secure Snippets → Terminal Access)
   shows that warning, with Cancel as the default button, and then a fresh one-use
   `deviceOwnerAuthentication`. The resulting `TerminalRevealAuthorization` is an
   HMAC-SHA256 under an HKDF subkey of `K_lib` (`snip.terminal-reveal.v1`) over a fresh nonce,
   the vault `kid`, the uid and the IOKit platform UUID, so a same-user process cannot mint
   one and a `defaults write` cannot turn the feature on. The HMAC does not stop *replay* of a
   genuine record after the owner turns it off; the storage does. Signed builds keep it in the
   data-protection keychain under the app's own access group, non-synchronizable and
   `AfterFirstUnlockThisDeviceOnly` (service `com.khm.snippets.terminal-reveal`): other
   processes cannot read, plant, restore or delete it. Entitlement-free builds fall back to
   the login keychain, always deleting and re-creating the item (an update would keep the
   access list of an item another process planted, possibly one open to every app) and
   verifying that a removal really removed it. That fallback is weaker, since anyone with the
   login password can read the keychain file offline.
2. **The CLI verifies the app before the password exists.** `reveal --terminal` checks the
   peer's code signature (team and app identifier) on the preflight `status` connection and
   again on the request connection, before prompting and before sending. Unlike plain
   `reveal`, a same-user socket squatter gets neither a prompt nor the password.
3. **The app verifies the caller**: the existing team-anchored signature check, plus the
   kernel-reported peer uid (`getpeereid`) must equal the app's own. The request is a separate
   command (`reveal-password`) so an app that predates it answers `unsupported` instead of
   falling back to the desktop prompt with a password in hand.
4. **Shared limits.** The same one-at-a-time gate and five-per-minute budget as desktop reveals.
5. **Password, then key, then the switch.** `VaultSession.withOneUseKey(verifiedBy:)` runs the
   password check first and touches nothing until it passes, so a wrong password neither
   closes the owner's in-app window nor cancels a system sheet they opened meanwhile. Only
   then does it end any in-app window and load `K_lib` for one synchronous operation. Inside
   it the authorization record is verified under that key before anything is decrypted; a
   forged, replayed, foreign-vault or other-Mac record is deleted and refused (a record that
   merely cannot be read right now is refused without being treated as tampering). The key is
   discarded on every exit.
6. **Wrong passwords.** Only Open Directory's "credentials invalid" counts; five consecutive
   ones turn the feature off, so it has to be turned on again at the Mac. The count is kept in
   the same protected store, so restarting the app does not reset it, and it is enforced on
   its own even if the record could not be deleted. Account policy (lockout, disabled or
   expired accounts) is refused without counting. Requests made while the feature is off
   still spend the shared budget, which bounds the log.

Responses never reflect Open Directory or keychain errors. Diagnostics record the attempt
as `secure_reveal` with caller `trusted_terminal` (outcomes include `wrong_password` and
`disabled`), and enabling, disabling and automatic revocation as `vault_action`. Exit code 8
means terminal reveal is off at that Mac. The app moves the received password into a single
owner as soon as the request is decoded and overwrites it when the request ends; the CLI
does the same with its buffers. Copies made by JSON encoding and decoding, `String`
conversion and Open Directory are outside that guarantee. Reads of the switch never raise a
keychain dialog, so a locked keychain answers "unavailable" instead of blocking the app on a
desktop nobody is watching. The Mac still has to be logged in with Snippets running and its login keychain
available; `--terminal` does not unlock a locked keychain or a logged-out session. Linux keeps
its own PAM-based design and does not offer this yet.

Tags and keyword uniqueness deliberately *do* span both stores: a tag used only by secure snippets
must still appear in the filter bar, and a plaintext snippet must not be able to claim a keyword a
secure one already uses, or the expander becomes ambiguous with no way for the user to see why.

---

## 6. Sync

Only four fields leave the device:

```json
{ "id": "…", "rev": "12", "deleted": false, "blob": "v1.<nonce>.<ciphertext+tag>" }
```

Name, keyword, tags, clock, origin, and the secure flag all live *inside* the blob, and blobs are
padded to a fixed multiple, so the backend cannot tell which records are secure or how long
anything is. `deleted` is in the clear only so a backend can garbage-collect tombstones.

**The crypto scope must never come from `Sync/state.json`.** That file is designed to regenerate
itself whenever it cannot be read, because it holds no user data — so binding ciphertext to a value
stored there would destroy every secure snippet the first time it went missing. A secure record's
scope is `VaultDocument.kid`, which lives in the same file as the records it protects. The rule
generalises: the value that unlocks a file belongs in that file.

### The wire key is not the vault key

Originally it was: `SyncCoordinator` built its sealer from `VaultSession.keyring(...)`, so sync
could not start without a vault and could not *run* without an unlocked one. Two consequences, both
bad and neither bought anything:

- Syncing an ordinary snippet required setting up Secure Snippets and saving a recovery key.
- Background rounds stopped every half hour, at the vault's absolute session ceiling, until the
  user proved presence again — for a loop whose entire job is to run unattended every two minutes.

Work out what that key actually protects and the gate collapses. Ordinary snippet bodies are
already plaintext in `snippets.json`; a secure snippet's name, keyword and tags are already
plaintext in `vault.json`; and a secure snippet's *content* is not protected by the wire key at all,
because `SnippetLibraryBridge` puts the vault's `sealed` bytes on the wire verbatim, already
encrypted under `K_rec`. So the wire key defends against Apple and against whoever ends up with the
bucket. It cannot defend against someone at the unlocked Mac — they can read both files directly.
Touch ID on it was guarding a copy of data sitting in the clear two directories away.

`SyncKeyStore` therefore owns `K_sync`, a 256-bit key with its own HKDF salt, stored in the Keychain
under the fixed account `sync-v1`, which doubles as the scope bound into every envelope's AAD. It is
read with no user-presence check, because nothing it protects justifies one. `K_lib` stays exactly
as strict as it was, and is now only ever read to reveal a secret — which is the one thing that
genuinely needs a human.

`Readiness` lost `needsVault` and `needsUnlock` as a result. What is left is `off`, `ready`, and
`cannotStart` when a start prerequisite such as the Keychain is temporarily unavailable.

### Getting a second Mac working: nothing to copy

`K_lib` already travelled — `KeychainSecretStore` stores it with `kSecAttrSynchronizable` whenever
the entitlement is present, and the shipping build has it. What did not travel was the name of the
lock it opens. A second Mac called `createVaultIfNeeded`, minted a fresh `kid`, and since `kid` is
the crypto scope, the two Macs could not read one record of each other's. Settings told the user to
copy `Vault/vault.json` across by hand — carrying about six hundred bytes of **non-secret** metadata
over a channel already open for the actual secret.

`VaultIdentityStore` publishes the vault document with its records stripped — `kid`, salt, KDF
parameters, wraps — as one more synchronizable Keychain item under the fixed account
`vault-identity`. A Mac with no vault adopts it instead of minting a rival, writing a records-free
`vault.json` and pointing the session at the shared `kid`. `K_lib` is already arriving over the same
channel, so the ordinary case needs one click and no file.

Chosen over a CloudKit record because the identity has to be readable *before* the first round — it
is what decides whether this Mac has a vault at all — and fetching it would need a sealer that needs
a vault. It also adds no schema, no entitlement, and is end-to-end encrypted between the user's
devices rather than merely encrypted to Apple.

Four rules keep it safe:

- **First publisher wins.** A published identity is never overwritten with a different `kid`. Two
  Macs that each minted a vault before this existed keep whichever published first, and the loser's
  local vault is left completely alone — its records are the only copy of secrets that exist
  nowhere else, and re-pointing it at a key it was not encrypted under would destroy them. Reported,
  not repaired; the recovery key is the way out.
- **Same-vault updates are monotonic.** A stale Mac may add a recovery/CLI wrap or an unknown
  extension that is absent, but it cannot erase a non-null wrap or overwrite an extension already
  published. The `kid`, salt and KDF parameters must match exactly; a disagreement is refused.
- **`reload` adopts only when sync is on**, because adoption writes a file and a Mac that merely
  shares an iCloud account should not spontaneously grow a vault. An explicit "make this secure"
  adopts regardless: the user is asking for a vault, and the right one to give them is the one they
  already have.
- **`applyRemote` adopts too**, before refusing an incoming secure record. That is the only moment a
  Mac with no secure snippets of its own ever learns a vault exists, and without it adoption would
  wait for the next launch.

When the key genuinely has not arrived — iCloud Keychain switched off, most likely — the vault
reports `.noKey`, ordinary snippets keep syncing, and Settings offers the recovery key. The engine
reports that as `waitingForVault` rather than as `offline`, which is what it used to say and was a
lie: iCloud is reachable, the round is fine, and the user's problem is a key.

**The residual race, stated rather than engineered around.** `addItemIfAbsent` refuses to clobber,
so two processes on one Mac cannot mint two wire keys. Two *Macs* that both mint before iCloud
Keychain has propagated either can — which needs a user enabling sync on two Macs within about a
minute, ever, and only the first time. iCloud Keychain converges on one; `SyncCoordinator` notices
the stored key no longer matches the one its engine holds, durably stages every confirmed envelope
as an offer, then clears the confirmed envelopes and CKSyncEngine scheduler checkpoint. Each
record's archived CloudKit system fields remain valid across this payload-key change and preserve
the transport ancestry needed when replacing old-key records. Every staged offer captures the
exact per-record generation beside its
payload and CloudKit saves with `.ifServerRecordUnchanged`, so re-encryption cannot authorize an
overwrite of a newer independent edit. The projection sidecar is kept:
its HLC/origin and unknown extension fields are independent of the wire key, and deleting it would
strip forward-compatible metadata on the replacement upload. Stale losing-key records still
need the planned zone wipe, but they no longer suppress readable replacements.

### Linking an Android phone: a code from an Apple device

Android signs in to iCloud on Apple's own page and reads the private database through CloudKit's web
service, but it cannot read iCloud Keychain. So it has the records and not `K_sync` or `K_lib`. An
Apple device that syncs hands them over: **Add an Android Phone** (`ICloudPhoneLink`) puts one sealed
file into the user's private database for ten minutes and shows the one-time code that opens it.

`ICloudLinkFile` (Core) defines the file. It holds the account identity, the `sync-v1` material and,
when there is a vault, its `kid`, salt, KDF parameters, the vault key wrapped under the code
(`keyWrap`) and the user's own recovery wrap unchanged (`wrapRecovery`). It is sealed with AES-GCM
under a key derived from the code's 128 random bits. The Android app reads it byte for byte;
`Tests/Vectors/I01-icloud-link.json` is a copy of that app's vector, so change neither side alone.

`CloudKitLinkPublisher` keeps the file away from sync:

- It lies in a **zone of its own**, `SnippetLink`, as the record `link`: type `SnippetRecord`,
  `rev = "link-v1"`, `deleted = 0`, `blob` = the file. That needs no schema change. In
  `SnippetLibrary`, one record that is not a snippet would halt every device. The CKSyncEngine
  driver limits its fetches to `SnippetLibrary`, so it never sees the other zone.
- It calls the database directly, in the named container, and never touches CKSyncEngine, its
  state or `SnippetLibrary`.

Rules of `ICloudPhoneLink`, each with a test that fails without it:

- **Nothing is minted.** No sync key, or no key for an existing vault, is a refusal; no vault is a
  file without one. The key comes from `SyncCoordinator.confirmedICloudLibrary()`, which answers
  only when the running engine's key is the stored one and a synced round has bound the account.
  The database's current account must be that account, before and after the save.
- **The owner is asked every time**, also without a vault.
- **The code shows only after iCloud confirmed the file.** It is never logged or stored.
- **A note is stored before the zone is made** (`SnippetsICloudLinkLeftBehind`, per account), and it
  stays until the zone was seen without a file. Removal is tried again at the next launch and while
  sync is well. The note keeps every link id not yet known to be gone; with only the newest, an old
  file would pass for another device's after a failed second attempt, and stay.
- **The file goes** when the phone took it, after ten minutes, when the sheet closes or the app
  quits, and when sync stops, halts, restarts or changes provider. The phone, too, refuses a file
  older than ten minutes by the server's clock.

Two devices can each make a code; the newer file replaces the older. The older device recognizes by
link id that the file is not its own, leaves it, and says that its code no longer works. Removing is
harder than it looks, because `CKModifyRecordsOperation` compares change tags on saves only: records
and zones are deleted by name, whatever is in them. So our own file is first **overwritten with an
empty record** (`deleted = 1`, no blob), `.ifServerRecordUnchanged`, which takes the sealed keys out
of iCloud or changes nothing. Then the zone is looked at again, and deleted only without a file.

**What remains.** Between that last look and the deletion, another device can save a new code, and
the deletion takes it along. CloudKit offers no condition that would prevent this. It costs a second
try, not a wrong answer: the phone removes the record and never the zone, so a device whose zone has
gone says "This Code No Longer Works" and never "linked".

### The loop

`SyncEngine` runs one round: journal, push, fetch, then apply. **Push first** — fetching and applying
first would rewrite local records before this device's own changes had left it. Before any network
operation, `Sync/journal.json` stores both the latest `desired` envelope and the exact immutable
`offered` snapshot, including the exact backend generation used for its conditional write. If the
backend commits and its acknowledgement is lost, restart retries those exact bytes with that same
generation and a fetched echo becomes a tentative ancestor; a later edit or tombstone therefore
cannot be mistaken for an unrelated conflict and silently discarded. Binding the generation to
the offer rather than only its UUID is essential: after fetch persists B/V2 but before it clears
older offer A/V1, a crash must retry A with V1, never with V2 that would authorize overwriting B.

Before even reading the local library, a CloudKit round binds that protocol state to the current
private database. The current `base.json` schema 7 keeps stable membership (`accountIdentity`) separate from
the physical remote generation (`datasetIdentity`); transport feed epochs remain cursor state and
may rotate without pretending the user changed accounts or the remote library was destroyed. For
CloudKit, the opaque SHA-256 account identity is derived from four separately length-prefixed
routing coordinates: the explicit container, private-database scope, the CloudKit environment
selected by the running binary's actual code-signing entitlement, and
`CKContainer.userRecordID()`. Development and Production are distinct even if CloudKit returns the
same user record name; that raw name is neither persisted nor logged. macOS reads the running
task's code-signing entitlements, avoiding a bundle-path race during an in-place app update. An
iOS device build reads the signed Mach-O entitlement blob once when the transport is created.
Neither path trusts a source plist, scheme, or build configuration, and the resulting environment
is immutable for that process lifetime. Missing authorization, malformed entitlements, or an
environment that cannot be verified fails closed before account lookup or data-plane access.
Simulator is the documented exception: it can address only Development, its code signature does
not expose the device authorization shape, and CloudKit itself rejects an unauthorized container
when the account/data operation is attempted. The transport then verifies the complete identity
before and after every awaited data-plane operation, scopes its zone cache to it, and labels every
submit/fetch response with the identity that produced it. The engine refuses a response from a
different or unknown scope before accepting an acknowledgement, applying a record, or advancing
a cursor.

A meaningful legacy checkpoint with no binding, or any binding mismatch, enters a sticky review
halt before projection or network access. A temporary account-status, authentication, or network
failure is only a retryable failure: it never masquerades as a new account and never mutates the
checkpoint. A truly empty legacy checkpoint can be bound directly. After an intentional account
switch, **Review Account Change → Use This Account** performs a journal-first reset: it reconciles
current primary storage against the old base, clears all old-account offers and CAS generations,
durably preserves the latest local intent, then writes an empty confirmed base bound to the new
account. `snippets.json` and the projection sidecar are not erased, so the next round merges this
device's library into the new private database instead of treating either account as authoritative.
The one-shot authorization is consumed before fallible work and cannot survive a crash or failed
account-resolution attempt.
Rekey, secure-snippet forget, rollback, and local-library recovery preserve both scope bindings.
Schema 2 introduced the account boundary; schema 3 also records the cursor family; schema 4 adds
the independent dataset generation and durable non-destructive library-recovery fence; schema 5
distinguishes an uncertain partial restore from an exact primary snapshot accepted by the user;
schema 6 can retain the readable confirmed ancestor from before checkpoint Repair; and schema 7
gives each explicit review a random durable transaction identity. Two byte-identical backup reviews
therefore cannot inherit one another's authority, while a crash retry retains the same identity.
`journal.json` schema 5 separately retains both the pre-review merge ancestor and exact reviewed
state (including reviewed absence), bound to that recovery fingerprint, until backend
acknowledgement. A deletion made while the full fetch/reset is pending therefore remains a deletion
after restart. An exact
legacy Snippets Cloud digest for the current membership/dataset/feed can be migrated before the
data plane even if Check Again already upgraded the file to schema 7; no fuzzy alias is accepted.
The schema-3 cursor-family downgrade fence prevents an older binary from feeding a CKSyncEngine
synthetic inbox cursor to the legacy CKServerChangeToken path.

CloudKit scheduling now belongs to `CKSyncEngine`, while the existing domain `SyncEngine` remains
the only merge reducer and `SyncJournal` remains the only durable outbound source of truth.
`hasPendingUntrackedChanges` is only a wake hint: snippet records are leased immutably from the
journal, and tombstones are still record saves rather than CloudKit physical deletes. Automatic
scheduling uses CKSyncEngine's subscription and silent APNs wake. Startup, foreground, and
**Sync Now** remain explicit triggers, a check every five minutes finds missed pushes, and a
six-hour timer starts a complete round. Each round asks the server itself (see "Asking the server
without a push").

CKSyncEngine's opaque state serialization may contain account-identifying CloudKit state. It is
therefore persisted only inside `Sync/cksync-checkpoint.bin`, an AES-GCM envelope encrypted with a
separate per-install, non-synchronizable, device-only Keychain key. The same atomic envelope holds
ordered inbound generations. A generation is removed only when a later round presents the cursor
that Core already wrote durably to `base.json`; the adapter exposes the complete inbox as one
`hasMore == false` fetch so an intra-round page cursor can never become a premature ACK. A missing
key, failed authentication tag, account mismatch, zone deletion, purge, or encrypted-data reset
fails closed and requires a reason-specific recovery. **Repair Sync** replaces only an unreadable
local scheduler checkpoint and does not authorize zone creation. **Restore Cloud Library → Restore
from This Device** is the separate authority to recreate a physically reset zone after local intent
is journaled. An established zone is never recreated automatically.

The opaque serialization is a scheduler watermark, not a Core fetch cursor. CKSyncEngine's serial
delegate is therefore treated as an ordered event log: every `fetchedRecordZoneChanges` appends to
an in-memory accumulator, and every `stateUpdate` atomically persists the newest serialization
with every accumulated record delivered before it. This rule is independent of will/did lifecycle
bookkeeping and of whether a submit lease is active. An empty send-only state update advances the
scheduler serialization but does not manufacture a Core inbox generation or an exhaustive empty
delta.

The inbox must never take a record backwards. Core submits first and fetches second, so it treats a
fetched record as newer than the submit's answer. A page sealed *before* the submit is older: the
server has since accepted the write or returned its current value with the CAS conflict. `submit`
therefore removes the answered records from pages sealed before it started, and from pages sealed
while it ran if they hold the exact generation the write replaced. The page itself stays until its
cursor is acknowledged. A conflict without a server record removes nothing. Without this rule an
echo left in the inbox by an interrupted round rewound the agreed base, and one iPhone typing alone
produced a conflict copy of its own previous edit (2026-12-11).

Issued records are tracked per submission, not per CKSyncEngine send. An automatic send can overlap
the manual one, and forgetting at `willSendChanges` lost the first send's acceptance and uploaded
the same record again. A record that was handed to CKSyncEngine but has no result when the submission
closes is reported as a conflict without a server value, never as a plain retry: its write may still
commit, so Core keeps the exact offer frozen until the server's value is known. Results carry their
submission's identity and are ignored by any later one.

#### Asking the server without a push

**What was measured** (2026-12-27, real iCloud, Development environment, macOS 27.2.1): records
written by another device did not reach the Mac, which reported Synced.
`CKSyncEngine.fetchChanges()` made no server request. The engine logged "no zone IDs needing to be
fetched, not fetching changes", and at start "not scheduling sync because we have nothing to do".
Five combinations of call options and delegate options made no difference, and neither did a
restart. The engine asks only when it already believes that the zone changed, and it learns that
from a push. The first push of that day arrived; three later writes produced none, and why is not
known. So startup, foreground, **Sync Now** and the health check could not repair a missed push;
only the daily full scan did. In a trial, `CKDatabase.recordZoneChanges(inZoneWith:since:)` with no
token returned all seven missing records, including a deletion, and they merged correctly.

An explicit fetch therefore has two steps. CKSyncEngine goes first: it owns the initial and the
daily full scan, and takes whatever a push told it about. Then the adapter reads the zone's change
feed itself (`CloudKitZoneChanges`), from its own change token. The second step is skipped only when
a CKSyncEngine fetch that delivered records ended at most ten seconds ago and nothing was submitted
since; an empty CKSyncEngine fetch is no proof that it asked. An idle round costs one small request
and writes nothing to disk. An inbox that Core has not seen yet is still returned at once, without
the network, and a second round then asks the server. An inbox that Core saw but could not finish,
for example while a secure snippet waits for its vault, no longer hides newer changes; offline it is
returned as before.

*Between rounds.* While the app runs on a Mac, or is on screen on an iPhone or iPad,
`CloudKitTransport.hasRemoteChanges()` asks the same feed every five minutes, counted from the last
round or check. It is one request with the stored token. When nothing changed it writes nothing to
disk, publishes no state (so no "Syncing"), and records no diagnostics: zero bytes a day. "Synced
at" therefore keeps the time of the last round. New records, further pages, an expired token, a
deleted zone and every failure except a rate limit start an ordinary round, which asks again and
draws the usual consequences; the check never delivers anything itself. When a push already brought
every returned record, only the token moves, so that later checks do not download them again.

`SyncCoordinator` owns the schedule. It checks only while sync is at rest (synced, or waiting for
the vault). Off, offline, signed out, needing attention or halted, nothing is asked, and the existing
retry or the user goes on. A Mac going to sleep, or the last window leaving an iPhone's or iPad's
screen, ends the checks. Waking asks once at once; coming to the screen starts a round anyway, which
takes the check's place. A rate limit postpones the next check by at least the server's delay, also
across sleep. A round cancels a running check and waits for its end, because the adapter allows one
request at a time. Only CloudKit declares `changeCheckInterval`: Git and the Snippets server keep
their own `pollInterval` and pacing.

*Durability.* All pages of one answer are collected in memory and stored as one published inbox
generation, and only then is the token stored. A crash or cancellation before that leaves the old
token, and the server repeats the same changes. An expired token starts again from nil. An answer
that began at nil counts as a full snapshot, so absence from it means nothing.

*Where the token lives.* In `Sync/cksync-zone-token.bin`, encrypted with the checkpoint's key, mode
`0600`, excluded from backup and never logged. It is not a checkpoint field: every released app
refuses a checkpoint with an unknown field or a newer schema and stops for review, so one downgrade
would have halted sync. The older app ignores the second file and reads the checkpoint unchanged.
Two files are as safe as one because the token names the checkpoint it belongs to: account scope,
epoch, and the sequence that made its records durable. If the checkpoint on disk does not match or
is older, the token is ignored and the zone is read from the beginning. Every reviewed reset creates
a new epoch and thereby retires the token; only the daily full scan carries it over. A checkpoint
from before this file existed starts from nil once.

*Order.* Each source alone is ordered, but the two together are not. An answer is used only if
CKSyncEngine delivered nothing, started no fetch and was not restarted, and nothing was submitted,
between the request and its storage. Otherwise it is dropped and requested again, up to three times.
A CKSyncEngine fetch that starts later asks later, so it cannot return an older version. As a last
guard, a CKSyncEngine page does not deliver a record whose server modification date is before that of
the version already stored or uploaded. The direct answer is never judged by date, so a wrong
date can only delay a record until the next request.

*This device's own writes.* The feed returns every upload once more. The adapter remembers in memory
which version is already in the inbox or was accepted from this device and drops exactly that one.
It also drops the version an unanswered write was conditioned on: Core already has it, and hearing it
again would release the frozen offer while the write can still commit, which is how one device
came to conflict with itself. After a restart such records may repeat, which merges to nothing.

*Failures.* A deleted or purged zone, an encrypted-data reset, a physical record deletion, a record
outside the zone and one this build cannot read are handed to the adapter as the CKSyncEngine event
they correspond to, so they end in the same review-required halt. The request never creates a zone.
Other errors use the same `CloudKitErrorMapping`, including the server's retry delay. Unlike
CKSyncEngine, a direct request is not bound to an account, so the account is verified again after
the answer and before anything is stored, and nothing is stored once the transport has shut down.

Each non-empty sealed page is durable immediately but remains marked unavailable to Core until the
outermost `didFetch`. That final boundary atomically publishes the whole sealed prefix. A crash
before `stateUpdate` keeps the old watermark and causes harmless redelivery; a crash after
`stateUpdate` but before `didFetch` resumes from the new watermark while retaining the sealed,
unpublished page. Core therefore never mistakes a partial incremental fetch for an exhaustive
delta. Full-snapshot classification and its in-progress state are durable too, so a crash cannot
replay a nil-origin page as an incremental delta or declare an incomplete scan successful.
Every Core fetch reply derives both records and cursor from one frozen checkpoint snapshot. Its
cursor advances only through the contiguous published prefix, and ACK rejects any cursor that
would cover a still-unpublished generation. A scheduler callback arriving while the reply is being
returned therefore remains queued for the next fetch instead of being silently acknowledged.
Core acknowledges at the end of a round, after the library, the journal and the base with its
cursor are on disk, and not at all while a record is deferred, unreadable or in an unresolved
conflict. Only then are the records removed from the encrypted inbox. A crash before that repeats
them from the inbox, and the next fetch acknowledges the stored cursor again.

Checkpoint schema 3 treats every established schema-1 watermark as suspect and requests a one-shot
reconciliation. Before that repair the adapter retires the old CKSyncEngine, waits for its delegate
callback and operation cancellation barriers, preserves any page sealed while those barriers
drained, and only then starts a replacement from nil state. Scheduler full-mode is installed before
the automatically-syncing replacement can emit its first callback. This repairs devices already
stranded by the old algorithm without reinstall, account review, or deleting local data. After a
confirmed full snapshot, a 24-hour anti-entropy deadline requests another complete snapshot; the
existing six-hour round bounds how late it can start while the app is able to sync.
It stays although every round now asks the server: it is the only pass that does not depend on any
change token.

Before deriving that snapshot, the bridge synchronously makes pending ordinary edits durable in
the primary `snippets.json`. A termination rescue copy is not sufficient: restart projects the
primary file, so sync stops before journaling or transport if that file cannot accept the current
in-memory value. The store marks this dirty ownership before notifying observers, which also closes
a synchronous **Sync Now** request from inside a change callback.

Local app edits and filesystem changes adopted from `snippets-cli` request an outbound round on a
one-second trailing debounce. The debounce resets across a burst, so an editor typing run or a
script invoking the CLI once per input line produces one round after the burst rather than one
CloudKit operation per mutation. A manual, startup, foreground, push, or health-check round consumes any
pending debounce because it already includes the current library. Changes written while applying
a fetched CloudKit batch are marked as remote and refresh the UI without scheduling a replay.

A record is recorded in the base only once the backend has *accepted* it or a fetched value has
been applied. Base and journal are durable protocol state, not disposable caches. Confirmation is
written before an exact offer is acknowledged. `base.json` pairs each confirmed envelope with an
opaque per-record version; CloudKit implements that version with
`CKRecord.encodeSystemFields(with:)`, including `recordChangeTag`. A save is accepted only when the
modify response returns a saved `CKRecord` whose new system fields can also be archived. A thrown
partial response may have committed unnamed items, but without those returned fields they remain
ambiguous offers rather than false successes.

For a different fetched value, its envelope and system fields are first written with the old
cursor, then journal ambiguity is resolved, and only then is the cursor advanced. A
`serverRecordChanged` result carries the authoritative server record directly into the same merge;
this is load-bearing while migrating a legacy base whose cursor may already be past that record.
Malformed fetched records or per-item fetch failures do not advance the cursor. An additive
`journalEstablished` marker distinguishes a legacy pre-journal base from a later missing journal
and makes the latter a sticky safety stop.

Current clients use `.ifServerRecordUnchanged`; old installed builds that still save with
`.allKeys` remain a fleet-wide compatibility risk until they are updated. No new client-side CAS
can stop an older binary from issuing an unconditional write.

`Sync/library-metadata.json` is the local projection sidecar. The frozen `snippets.json` format
cannot hold an HLC, origin, or forward-compatible wire extensions, so the bridge retains those
there and reuses the exact envelope while all persisted fields still match. It is derived state:
if it is missing or unreadable, `base.json` is the fallback and the cost is at most a conservative
re-push, not lost user data. This is what makes apply → export a fixed point instead of relabelling
every remote record as a new local edit on the next round. When a plain conflict copy leaves
primary storage, the sidecar keeps one body-free tombstone carrying only its `conflictCopy.v1`.
That tombstone is never sent; it lets a restored copy be re-published with the identity peers
verify (wire rule 3 above). Losing the sidecar loses only that memory.

Secure envelopes carry the originating vault's `kid` in that encrypted extension bag. The sealed
body is AEAD-bound to the same value but does not reveal it, so the stamp lets a receiver reject a
record from a rival vault before filing ciphertext it can never open. On merge, both the `kid` and
the keyed content hash follow the selected ciphertext rather than the whole-record HLC winner; a
plaintext result clears both. A scoped tombstone from a rival vault is classified as incompatible
and cannot delete a plaintext record that merely shares its UUID.

Deferral is per record when the vault has not arrived yet. Plaintext records in the same fetched
page still apply, while the cursor is held so that temporarily unfileable record is offered again
without backoff. A *different* `kid` cannot heal by waiting: the engine excludes its tombstones from
the deletion guard, applies the compatible records in the batch, then enters a sticky vault halt
instead of polling one cursor forever. Safety halts are written to `Sync/state.json` under the
library lock and restored before the first round after launch; a matching typed recovery action
removes that durable marker with a compare-and-swap, so acting on one halt cannot erase a newer stop
written by a peer.
A future-version state file fails closed without being rewritten. The independent
`Sync/library-quarantine` marker is written before unreadable primary bytes move aside. A missing
`snippets.json` with that marker is never seeded or projected as empty. Restoring a valid primary or
explicitly confirming a complete JSON export installs only a recovery candidate; ordinary import
cannot silently become replacement, and the confirmation shows the candidate's exact record count.
Ordinary edits, exports, and sync remain blocked. **Check Again** decodes and projects that candidate
through a read-only bridge path, writes schema 7's exact reviewed-snapshot full-merge fence when
prior sync ancestry exists, and binds it to the quarantine marker's random review identity. It clears
its matching durable halt while that independent marker still blocks writes, then retires the marker
and unlocks the in-process store. A crash at any boundary therefore resumes the same review epoch
without exposing a writable unfenced primary. With no prior base/journal,
the same action retires the marker without creating sync state, preserving opt-in. If another durable
transport halt exists, it remains intact after local recovery. If the halt cannot be locked or written
at all, the independent persisted sync preference is switched off and the engine is torn down after
its in-flight round drains. Conversely, an unreadable or unexpectedly missing local vault fails
closed before projection: it must never appear as an empty vault and manufacture tombstones. The engine
passes its live in-memory base into that check, because a failed `base.json` write cannot hide records
the running process knows were accepted.

Turning sync off cancels and drains the retained round task before local vault removal is allowed.
Cancellation checks bracket every awaited backend operation, so a CloudKit request that finishes
after cancellation cannot rewrite local protocol state or begin an apply. A synchronizable vault key
is not evidence that its records ever uploaded; the removal confirmation therefore warns that a
record which exists only on this Mac is permanently lost and promises restoration only for records
the backend actually received.

Two bugs the fake caught that a real backend would have taught us slowly and expensively:

- **A submit's cursor must not become the fetch position.** A cursor is a place in the change feed,
  and the one a submit returns points after our own writes — which is also after everything the
  backend already held and we had not fetched. Adopting it silently skipped remote records
  entirely.
- **An expired token is not a halt.** Treating a non-retryable rejection uniformly put a sticky,
  scary error in front of someone who just needed to sign in again.

Snippets Cloud uses generated account-key sign-in and opaque access/refresh tokens issued by
the build-pinned HTTPS server. Credential replacement and sign-out use device-only encrypted
journals so a pending or superseded interactive grant can be retired after interruption.
Access-token revocation affects the exact credential; refresh-token revocation closes its
entire grant family. Cleanup must therefore retain the committed family's refresh tokens,
including an earlier token from before rotation, while retiring superseded interactive grants.
Refresh reuse invalidates the family and requires fresh sign-in. The Apple mutation gate and
Android repository mutex serialize sign-in, refresh, cleanup and sign-out. The journals contain
no snippet data and never authorize a sync safety review.

CloudKit/iCloud is the shipping, user-facing sync path. Snippets Cloud remains dark-launched and is
integrated as an additional provider rather than as a replacement for iCloud.
`SyncTransport` is the seam. CloudKit and the Snippets Cloud HTTP v2 service are two implementations of it,
and `InMemoryTransport` — with fault injection for rejection, latency, partial batches, cursor
invalidation, and duplicate delivery — is what the engine is proven against **before** a single
byte reaches a real backend. The wire format cannot change after the first production deploy, so
it has to be right while it is still free to change.

An explicit delete/undo-to-delete through an updated Snippets UI adds a narrowly typed
`userDeletion.v1` marker to the resulting tombstone before the journal offers it. Its value is a
bounded list of exact live-envelope hashes that the action intended to remove. The marker is inside
the encrypted, hashed envelope, is valid only on a tombstone, and is stripped from every live
recreation. The cloud service therefore cannot manufacture or transplant it. A receiving device
accepts the marker only when one of those hashes matches its live causal ancestor; replaying an old
valid tombstone after a recreation remains review-required. Another updated device can therefore
treat the original delete action as the user's review instead of asking the same question again. A
process crash before the journal owns the marker loses this convenience only in the conservative
direction.

For tombstones without that authenticated UI-intent marker, `DeletionGuard` still refuses any remote
change that would delete more than `max(5, 20%)` of the remaining unapproved library. This covers
older clients, external valid-file rewrites, and unexplained/buggy deletion sources. **Confirm
Deletions → Apply Deletions** authorizes exactly one immediate attempt for the exact effective
unapproved deletion set. The durable review context contains counts plus a SHA-256 fingerprint of
the sorted record UUID set, never names or content; a changed set, even with the same count, requires
a fresh confirmation. A halt written by an older build without that fingerprint exposes only
**Refresh Deletion Details**; the refresh applies nothing, persists the exact batch, and then offers
the destructive confirmation. On macOS the same recovery action is available directly from the main
Sync menu; Settings remains an alternate entry point.

The Snippets Cloud client pins the server instance and protocol major from discovery. Every scoped
response echoes that instance, and each mutating batch carries it with the space, scope binding,
dataset generation, and feed epoch observed before the request.
The server requires and validates that complete scope inside its mutation transaction before the first
record write. This prevents a deployment replacement, membership change, dataset restore, or feed
rotation between preflight and POST from writing the local library into another scope.
A reviewed remote reset may rotate dataset/feed generations only while retaining the pinned owner
binding; only **Use This Account** may repin that binding.

### Snippets Cloud account UX contract

The account UI presents six distinct facts in order: account, selected library, library-key
access, recovery status, active sync provider, and current sync result. Account-key sign-in or a
locally available key means **Account connected**, never **Ready**. **Up to date** is reserved for
a completed sync round whose final engine state contains a successful timestamp.

The macOS, iOS/iPadOS, and Android clients expose a dedicated Snippets Cloud account screen.
Signed out, the screen offers **Create Account** and **Sign In with Account Key**; there is no
email, password choice, browser, WebView or Account Center. The server generates the account key
([ADR 0006](../server/ADR/0006-generated-account-key-authentication.md)); clients normalize typing
and reject a failed check locally. After creation, **Save Your Account Key** must be acknowledged
before continuing. Discovery and authentication requests remain on the configured HTTPS origin;
discovery cannot redirect keys or tokens to another host. Sessions retain the account key and the
opaque immutable account ID in device-bound secret storage, and sign-out removes both. The account
screen shows a short Account ID derived from that UUID and offers **Show Account Key** behind the
same device-owner authentication that protects recovery-kit disclosure.

**Sign In with Another Device** avoids typing the key
([ADR 0007](../server/ADR/0007-device-approved-sign-in.md)). The new device shows a QR code and
confirmation code; an approved device scans it, confirms the code, authenticates its owner, then
creates and approves an ordinary pairing for the new device's recipient key and binds the request
to its account. The new device receives a session for that account and claims the library key
through the existing pairing path. The server refuses the binding without that approved pairing,
so a bearer token alone cannot sign in another device.

The account screen also shows a short Library ID derived from the pinned server instance and
space. It is stable across that library's devices, independent of the account, and stays
out of diagnostics. Successful account sign-in does not provide an existing library's key:
that still requires approved-device pairing or the offline recovery kit.

A newly issued or replaced recovery kit remains a durable, encrypted pending setup step until the
user saves it and proves possession by entering the final eight normalized characters. Apple
clients provide Copy, Save, and Print; Android provides Copy and Save/Share. Clipboard disclosures
expire after two minutes where the platform supports expiry, or are conditionally cleared if the
app still owns the same clipboard entry. Backgrounding synchronously hides the secret, while the
pending state survives and requires fresh device-owner authentication to reveal again.

Recipient pairing polls automatically while showing the invitation's server-issued expiry as a
countdown. **Check Again** is only a recovery control after network trouble. Provider changes show
the old provider, new provider/account, library and local count, promise that the source is not
deleted, then expose the existing sync round as human phases: destination check, comparison,
upload, and verification. A failed round leaves the selected account visible with an actionable
attention state; it never reports completion.

The protocol revokes the exact access credential through `DELETE /v2/session` or
`POST /v2/auth/revoke`; the latter also accepts a refresh token to revoke its entire family.
Pairing resources are invitations, not a durable device registry. It also has no remote-space or account
deletion endpoint. Clients must therefore not synthesize a misleading Devices list, pretend that
another installation was revoked, or offer destructive remote deletion that only signs out the
current device. Device/session inventory and remote library/account deletion require an additive
server contract, authorization model, activity metadata, and cross-client implementation before
those account-management sections can ship.

### Recovery policy

The UI does not expose a generic Resume operation. Each condition is classified by whether a user
decision can authorize data mutation, whether external repair is enough, or whether retry is safe:

| Condition | Runtime policy | User action |
| --- | --- | --- |
| Network, throttling, transient service failure | Non-sticky exponential backoff | Automatic retry; **Sync Now** remains available |
| Authentication required | Non-sticky attention state | Fix sign-in, then **Sync Now** |
| Permanent backend/schema/quota/record refusal | Non-sticky attention state; no data decision is involved | Fix the reported condition, then **Sync Now** |
| Large remote deletion | Sticky before apply | **Confirm Deletions**, then destructive **Apply Deletions** for that exact batch; legacy stops first **Refresh Deletion Details** without applying |
| Account/environment binding changed | Sticky before local projection or data-plane access | **Review Account Change**, then **Use This Account** |
| Local scheduler checkpoint unreadable | Sticky before the data plane | **Repair Sync** directly; local snippets are retained |
| Remote dataset/zone physically reset | Sticky; never repopulates automatically | On the most complete device, **Restore Cloud Library**, then **Restore from This Device** |
| Local library, journal, vault, or legacy integrity state unreadable | Sticky and revalidated | Repair the local condition, then **Check Again** |
| State written by a newer app schema | Sticky downgrade fence | Update the app; there is no bypass button |

Confirmations that authorize deletion/account/remote mutation, and the direct checkpoint repair action,
are one-shot. They are consumed
before fallible work; cancellation, failure, process death, a changed deletion batch, or a newer
peer halt requires a new review. A retryable backend problem never writes a sticky halt merely to
attract attention.
`Sync/state.json` schema 5 atomically replaces the reviewed halt with a process/attempt claim before
any destructive apply or transport reset. A second live window therefore cannot execute the same
review in parallel; after the exact owner dies, another explicit action replaces the abandoned claim.
Older clients fail at the schema fence instead of ignoring this ownership marker.
Settings reports when the claim belongs to another Mac. There is deliberately no time-only
auto-takeover: reopening Snippets on the owning Mac lets that host prove its prior process is gone
and safely reclaim the interrupted action without trusting a foreign PID namespace.

---

## 7. Usage data never syncs

`README.md` promises that usage data "stays on this Mac and never travels in exports or share
links", and `docs/frecency-ranking.md` already argues that the boundary should be structural
rather than a filter. Nothing in the sync layer may reference `Usage/`. There is no opt-in toggle:
the payoff is roughly two weeks of better ranking on a new device against a 14-day half-life, and
that is not worth making a published promise conditional.

---

## 8. Before a backend can ship

Verified locally, by inspecting shipping apps rather than reading documentation:

- **CloudKit works in a non-sandboxed Developer ID app.** `Orion.app` (Kagi) is Developer ID,
  `sandbox=NO`, hardened runtime, and carries `com.apple.developer.icloud-services =
  [CloudKit, CloudDocuments]` plus `aps-environment` and `keychain-access-groups`. The app can
  never be sandboxed — it needs a session `CGEvent` tap and `AXUIElement` access — and that turns
  out not to matter for CloudKit. It *does* rule out iCloud Drive / ubiquity containers.
- **Developer ID provisioning profiles do not practically expire.** Orion's expires in 2042
  (`TimeToLive` 6570 days).
- **A bare Mach-O CLI can share a Keychain access group with the app.** `/usr/local/bin/orbctl`
  is a symlink into `OrbStack.app`, Developer ID signed with hardened runtime, carrying its own
  `application-identifier` and a shared `keychain-access-groups` — the same packaging
  `snippets-cli` already uses.
- `CKSyncEngine` is macOS 14+/iOS 17+ and `CKRecord.encryptedValues` is macOS 12+. The app's
  CloudKit transport itself needs macOS 15 (it uses Synchronization), so on macOS 14 iCloud
  sync is not offered and Git is (`SyncBackendSelectionStore.iCloudSyncAvailable`).

Still unverified, each with a fallback:

| Unknown | Fallback |
|---|---|
| CKSyncEngine subscription and push delivery in the exported non-sandboxed Developer ID build (in Development, pushes were seen to stop after the first of the day) | Every explicit fetch asks the server itself, and so does a check every five minutes. The six-hour round, foreground/startup refresh, and explicit **Sync Now** remain |
| Data-protection Keychain + access group after a Sparkle update, on a stapled build | Keep the entitlement-free login-keychain tier; recovery keys make a missing item recoverable |

**Requires the maintainer's Apple Developer account**: the App IDs and provisioning profiles must
authorize iCloud, Keychain Sharing, and APNs. Build scripts validate the entitlements on the signed
artifact and their exact profile authorization; simulator builds cannot prove push delivery.

Adding any of these entitlements means the app permanently carries
`Contents/embedded.provisionprofile`, which Gatekeeper evaluates at launch. That is a new single
point of total failure for an app that currently has none, so `Distribution/common.sh` should
assert the profile is present, unexpired, and authorizes every entitlement the app claims —
notarization does **not** check that.

---

## 9. Decisions worth not relitigating

| Decision | Why | Rejected |
|---|---|---|
| `snippets.json` frozen at nine keys | Old binaries strip unknown keys and write back | A `rev`/`hlc` field on `Snippet` |
| Secure snippets in a separate file | Old builds cannot leak what they cannot see | A `secure: true` flag in `snippets.json` |
| Three-way merge against `lastKnownDiskData` | The ancestor was already being tracked, for free | `updatedAt` LWW, which loses a field per cross-device edit |
| Tie broken by payload hash | The device-id version cannot converge | "Local always wins" |
| Conflict copies for content only | Content is the only irreplaceable field | A text CRDT — content is a *template*, and character-merging `{date:yyyyMMdd}` yields garbage |
| Keep JSON + `flock` + CAS | Human-readable, git-friendly, keeps old writers first-class | SQLite, directory-per-snippet — both give a stale CLI a silent split-brain library |
| Usage never syncs | An already-published promise | An opt-in toggle |
| A separate `K_sync` for the wire | Everything it protects is already plaintext on this disk, so a presence gate cost the whole feature and bought nothing; and it lets sync work with no vault at all | Reading `K_lib` without the presence check — same exposure, but it hollows out the one gate that matters |
| Vault identity rides iCloud Keychain | It has to be readable before the first round, and it is not secret; the key was already on that channel | A CloudKit record (needs a sealer that needs a vault); `NSUbiquitousKeyValueStore` (another entitlement) |
| First publisher wins the identity slot | Deterministic without a protocol, and it can never re-point an existing vault at a key its records were not sealed under | Last writer wins; merging two vaults automatically |
| CLI reveal is app-brokered | A CLI that can decrypt unattended makes every `curl \| sh` an exfiltration primitive; routing through the app puts a human in the loop | Never revealing at all (simpler, ~900 lines lighter); giving the CLI the Keychain group unconditionally |
| Terminal reveal is opt-in, per Mac, password-verified by the app | Remote users need a path without the desktop; the switch is MAC'd under `K_lib` so a same-user process cannot turn it on, and the password goes only to a signature-verified app | Accepting `sudo` success (cached/`NOPASSWD`); a `defaults` flag; giving the CLI the key; a synced switch |
| Peer check anchored to the team ID | The CLI is a bare Mach-O with its own signing identifier, so a bundle-id requirement would not match it | Checking the bundle id; trusting `LOCAL_PEERPID` alone (racy — pids are reused) |

Snippets Cloud account login now uses a server-generated account key backed by the server's
`nativeAuth` API ([ADR 0006](../server/ADR/0006-generated-account-key-authentication.md)). This
replaces both the unshipped browser/OIDC login of
[`server/ADR/0004-conventional-account-login.md`](../server/ADR/0004-conventional-account-login.md)
and the unshipped email-code login of ADR 0005.
Device proof of the library key still protects approval and recovery replacement. Recovery-kit
deferral allows sync and leaves a Settings reminder. CloudKit authentication is unchanged.


### Secure CLI input verification

The source options and file permission requirements are documented in the README.
The shipping input reader is tested with synthetic data, temporary files and disposable
PTYs. No test should read the operator's library or keychain:

```sh
xcrun swiftc snippets-cli/SecureInput.swift Tests/Harnesses/SecureInputHarness.swift \
  -o /tmp/snippets-secure-input-harness
python3 scripts/test-secure-input.py /tmp/snippets-secure-input-harness
python3 scripts/test-secure-cli.py /path/to/built/snippets-cli
```

The first verifies exact bytes, pipe/file/fd reads, UTF-8 and size bounds, unsafe files,
missing TTY, hidden prompt, and echo restoration after success, overflow and Ctrl-C.
The second verifies CLI source selection and that every source sends zero bytes to an
untrusted socket peer. Secure creation/storage tests are `SecureCLIAddTests` in the
macOS and iOS test targets; IPC validation lives in `SecureAddIPCTests`.
