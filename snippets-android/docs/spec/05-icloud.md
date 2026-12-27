# 05. iCloud sync on Android

Status: design of 2026-12-25. K1 to K4 and the vault half of K5 (§13) are built in `core.icloud` and
`core.vault` and tested against `FakeCloudKit`; no real account has been reached. The owner
reversed the earlier "no iCloud on Android" decision: an Android phone must read and write the
library that a Mac, iPhone or iPad keeps in iCloud, ordinary and secure snippets alike.

Authority: the Swift sources in this repository for formats and semantics; Apple for the service.
Screens: `../design/screens-icloud.md`. Owner tooling: `../../tools/icloud-probe/icloud_probe.py`.

## 0. Summary

- **Access**: CloudKit Web Services over HTTPS, with one API token per environment built into the
  app and one web auth token per user from Apple's own sign-in page.
- **Sign-in**: Apple's page in an Auth Tab and in nothing else (§3.4), returning to the
  container's own scheme `cloudkit-icloud.com.khm.snippets://signed-in`.
- **Data**: the existing zone `SnippetLibrary`, the existing record type and fields, conditional
  writes with `recordChangeTag`. No schema change. Android never creates or deletes that zone.
- **Keys**: an Apple device seals `K_sync`, the vault identity and `K_lib` under a one-time
  27-symbol code and leaves the sealed file for ten minutes in a **separate zone** `SnippetLink` of
  the user's own private database. The phone reads it after sign-in and asks for the code.
- **Hard limit**: accounts with Advanced Data Protection cannot use this at all (§6). They keep Git.
- **Standing cost**: Apple ends a web sign-in after at most two weeks by its documentation (§3.5),
  so the user signs in again now and then. Local work never waits for that.
- **Verdict**: conditional go (§14). Six short experiments (§11) that only the owner can run decide it.

How sure each statement is:

| Mark | Meaning |
|---|---|
| **[D]** | Documented by Apple or Google; source linked |
| **[O]** | Observed by us on 2026-12-25 with no token or an obviously invalid one, or read in the code Apple serves |
| **[R]** | Reported by other developers. Not verified by us |
| **[C]** | Read in this repository, or proven by a test here |
| **[A]** | Assumed. An experiment in §11 settles it |

---

## 1. What the Apple side stores [C]

| Fact | Value | Where |
|---|---|---|
| Container | `iCloud.com.khm.snippets` | `snippets/Sync/CloudKitRecordMapping.swift:35` |
| Database, zone | private, custom zone `SnippetLibrary` | `:42` |
| Record type | `SnippetRecord` | `:44` |
| Fields | `rev` STRING, `deleted` INT64 0/1, `blob` BYTES. Plain fields, not `encryptedValues` | `:479-508`; vector `I01` |
| Record name | the snippet UUID in lower case | `:475` |
| Blob ceiling | 900,000 bytes | `:75` |
| Compare-and-swap | `recordChangeTag`, save policy "unchanged", not atomic | `CloudKitSyncEngineDriver.swift:451-455` |
| Batch | at most 200 records and 1,500,000 bytes | `CloudKitTransport.swift:45-46` |
| Deletion | a record save with `deleted = 1` | `docs/cloud-sync.md` §6 |
| Environment | Production in every shipped build | `AGENTS.md`, "Production versus Development" |
| Wire key `K_sync` | 64 bytes (key, salt), scope `sync-v1`, iCloud Keychain only | `SyncKeyStore.swift:54` |
| Vault identity | `vault.json` without records, iCloud Keychain item `vault-identity` | `VaultIdentityStore.swift:41` |
| Vault key `K_lib` | 32 bytes, iCloud Keychain item named by `kid` | `KeychainSecretStore.swift` |

### 1.1 Three rules shipped Apple versions impose on anyone else who writes there

1. **No other record type in `SnippetLibrary`.** One record that is not a `SnippetRecord` with a UUID
   name makes the whole fetched page fail: `CloudKit returned a snippet record this build cannot map`
   (`CloudKitSyncEngineDriver.swift:289-302`), a permanent rejection on every Apple device.
2. **No physical deletion in `SnippetLibrary`.** Any removed record, whoever removed it, is treated as
   data loss and stops sync until the user reviews it (`:285-289`).
3. **Other zones are invisible.** Every fetch is limited to `.zoneIDs([zoneID])` (`:216`, `:462`) and a
   database change matters only when it deletes that zone (`:304-308`).

Rule 3 is what makes the linking design in §7 possible without a new Apple release on every device.
It is read from the code and must still be seen once on a shipped build (E6).

### 1.2 A record sealed under the wrong key hurts Apple devices silently

A record that does not open is quarantined, the cursor is held, and the round still ends as
`idle`, shown as "Synced" (`SyncEngine.swift:1810-1843`, `:1894`, `:1268`). So a phone that
wrote with an outdated `K_sync` would leave every Mac refetching for ever with no message. Android
must prove its key before it writes (§5.6).

---

## 2. The web service

Base address **[D]** ([Composing Web Service Requests][ws-setup]):

```
https://api.apple-cloudkit.com/database/1/iCloud.com.khm.snippets/{development|production}/{public|private}/{path}
    ?ckAPIToken=<API token>&ckWebAuthToken=<web auth token, percent-encoded>
```

- The body is JSON. Apple's own client sends `Content-Type: text/plain` **[O]**; another project sends
  `application/json` successfully **[R]**. Use `text/plain`, as Apple does.
- Both tokens travel in the query, so **a request address is a secret**: never in an exception
  message, a log, a crash report or an OkHttp event listener. Redirects off, retries off.
- Apple's reference is an archived document from 2016 **[D]**. CloudKit JS, which Apple still serves
  (`cdn.apple-cloudkit.com/ck/2/cloudkit.js`), uses the same endpoints and fields **[O]**.
  Its licence forbids porting it to another platform; this design uses Apple's published reference
  and observed responses only, and the Kotlin code must not be derived from that file.

---

## 3. Sign-in

### 3.1 The API token

Created in CloudKit Console by the container's owner, one per environment. The options:

| Option | Choice | Why |
|---|---|---|
| Sign in callback: *Post Message* | no | The page hands the token to `window.opener` **[O]**. An app has no opener page |
| *URL Redirect*, `https://…` | no | The token would reach a web server's request log. A verified App Link avoids that only when the browser hands the address to the app; when it does not, the token is on the server |
| *URL Redirect*, `cloudkit-icloud.com.khm.snippets://signed-in` | **yes** | The console accepts only `https://` and the container's own scheme **[R]** ([justspeaktoit #1815][jst1815]); it refuses the scheme with nothing after it **[R]** ([shellwing #365][sw365]). Reported working end to end on an Android emulator, API 36, through a Custom Tab **[R]** ([shellwing #369][sw369]) |
| *URL Redirect*, `http://localhost…` | no | Refused by the console today **[R]**; earlier the port was dropped **[R]** ([shellwing #359][sw359]) |
| Allowed origins | any origin | Restricts browsers through CORS only. A native client sends no `Origin` |
| Discoverability | off | It adds a consent page ("look me up by email") the app has no use for **[O]** |

### 3.2 Is it acceptable to ship the token in a public APK?

Yes, by design: Apple's flow puts it in the address of every request from every visitor's browser
**[D]**, so it identifies the app and is not a secret. What a copy of it allows:

- signing **oneself** in to one's own private database of this container. It opens no one else's data;
- reading and writing the container's **public** database as far as its security roles allow. Snippets
  stores nothing there, but by default signed-in users may create records, which would count against
  the app's quota. Owner action O4 closes that.

The token is injected at build time (`snippets.icloud.apiToken.production` / `.development` in
`local.properties` or an environment variable), not committed: a fork must create its own container,
and Apple's terms forbid sharing the entitlement ([DPLA][dpla], Attachment 4, 1.1). A build without a
token does not show iCloud at all, like the Snippets Cloud flag (`DESIGN.md` D42). Revoking the token
switches iCloud off in every installed APK; the app then says `Update Snippets` (`icloud_app_token`).

### 3.3 The flow

1. `GET public/users/caller?ckAPIToken=…` without a web token. Answer **[D]**: HTTP 421,
   `AUTHENTICATION_REQUIRED`, `redirectURL`. Accept only an `https` address whose host is `apple.com`
   or `icloud.com` or a subdomain of either.
2. Open it in an **Auth Tab** (`androidx.browser` 1.9 `AuthTabIntent`, redirect scheme as above). Chrome 137
   and later return the address to the caller through an activity result and not through an intent; other
   browsers open a Custom Tab instead, whose return is an intent **[D]** ([Auth Tab][authtab]). That is not
   used (§3.4). So the app looks for a browser with Auth Tabs and names it in the intent: the default one,
   then Chrome, then any other. `CustomTabsClient.isAuthTabSupported(context, package)` tells it for each
   package **[D]** ([CustomTabsClient][cctclient]). It looks for the category
   `androidx.browser.auth.category.AuthTab` at the browser's Custom Tabs service **[C]**. Any app can declare
   that, so Chrome goes before browsers the user has not made the default. Since Android 11 an app sees other
   packages only if its manifest says so; a `<queries>` entry for
   `android.support.customtabs.action.CustomTabsService` is enough **[D]**. The documentation names Chrome
   only; whether another browser has Auth Tabs is found out on the phone. Without any there is no sign-in: the
   card `no_browser` offers Chrome in the store, and Git. No manifest claims the callback scheme. For
   `Use Another Apple Account` the tab is ephemeral where the browser can do that, or a remembered sign-in
   would come back at once.
3. The user signs in with Apple, including the two-factor code. Apple's landing page exchanges the
   result and navigates to
   `cloudkit-icloud.com.khm.snippets://signed-in?ckWebAuthToken=<encoded>&ckSession=<same>` **[O]**.
4. Parse it (§3.4), then `GET public/users/caller` with the token. Nothing is stored before that answers 200.
5. Derive the account identity (§5.1). For a repeated sign-in it must equal the bound one.

**Not a WebView.** In a WebView the app could read the Apple Account password, so users should refuse
it; passkeys and saved passwords do not work there; Apple can block it at any time. It stays technically
possible (an existing plugin does it **[R]**, [capacitor-cloudkit][capck]) and is the last resort only if E2
fails and the owner decides so.

### 3.4 The callback

`CloudKitTokenRules.callbackToken` with its test is the reference **[C]**:

- a literal `+` belongs to the token (base64 has no spaces). A form decoder turns it into a space and
  CloudKit then rejects the token without saying why **[R]** ([Gainsbook][gains]). When sending, encode
  `+`, `/`, `=` as `%2B`, `%2F`, `%3D` **[D]**;
- read the query and the fragment; Apple has been seen to use the fragment **[R]** ([Gainsbook][gains]);
- 1 to 4,096 printable ASCII characters, exactly one distinct value. Tokens can exceed 2 KB **[R]**;
- accept a callback only while a sign-in started by this process in the last ten minutes is pending, once;
- an address without exactly one usable token does not end that wait: anybody can send one, and the real
  callback may still come.

#### What ties a callback to the sign-in, and what does not

**Nothing in the address does.** The CloudKit Web Services Reference names one value that comes back,
`ckWebAuthToken`, and no parameter that is passed through **[D]** ([Getting the Web Authentication
Token][ws-setup]). A developer who added a `state` to the sign-in address got an error from
`idmsa.apple.com` **[R]** ([thread 74283][state], 2017, unanswered; also [justspeaktoit notes][jstdoc]). The address of the
sign-in page has an `oauth_token` of its own; nothing says that it comes back **[A]**, E10. So the app
cannot tell whose sign-in an address holds. What follows from that:

| Attack | What stops it |
|---|---|
| Another app claims the scheme and takes the token | the browser hands the address to the app that opened the tab, and to no other |
| Another app or a page sends its own token while a sign-in is waiting | the app takes the address from the result of its own tab only. It claims no scheme, so there is nothing to send it to |
| It sends a link code of a stranger's account (`snippets://icloud-link`) | dropped while the browser is open. One sent before or after is only text in a field, and the account is the user's own: it opens nothing there |
| It *persuades* the user to type or paste that code | the same: the code opens nothing in the user's own account |

**Decision of 2026-12-26: no sign-in without an Auth Tab.** With a Custom Tab the address comes as an intent,
which any app can claim and any app or page can send. Then the first two attacks are not prevented, and
neither is the last one: with a stranger's token and code the library would go to the stranger.

This rests on Apple's page returning to an Auth Tab, which nobody has shown yet **[A]**, E2. If it does not, the
owner decides again; the app must not go back to intents by itself.

The two checks after the sign-in are worth less than an earlier version of this section claimed. "The link
code opens only a file in the signed-in account's database, which carries that account's identity" (§7.3)
finds a *mistake*, not an attack: a stranger who supplies both the token and the code passes it, because the
two match each other. The bound identity protects only a phone that is linked already. What protects the first
link is that the token came through the Auth Tab.

Debug and release builds are different apps with the same scheme. No manifest claims it, so they do not get
in each other's way. The Development token has a callback of its own all the same, `…://signed-in-dev`.

### 3.5 The web auth token's life

| Claim | Mark |
|---|---|
| Expires 30 minutes after it is created; two weeks when the user chooses "Keep me signed in" | **[D]** |
| Each token is for one round trip; every response carries the next, and the old one is then invalid | **[D]** |
| The next token arrives in the header `X-Apple-CloudKit-Web-Auth-Token`, else `X-Apple-CloudKit-Session` | **[O]** (read in CloudKit JS), **[R]** |
| Older tokens keep working for some time after a newer one was issued | **[R]**, measured by one project ([shellwing #359][sw359]) |
| The old token fails at once, and a parallel second request gets `AUTHENTICATION_FAILED` | **[R]**, by another ([Gainsbook][gains]) |
| Whether renewed tokens extend the two weeks | unknown **[A]**, E7 |

The two reports contradict each other, so the client is built for the strict reading and gains nothing
from the lenient one:

- **One request at a time.** A fair mutex around "read token, send, read headers, store token".
- **Store first.** The new token is durable before the body is used or the mutex is released.
- **Cancellation never loses a token.** The exchange runs in the client's own scope with a 60 s limit
  and keeps the mutex until it ends; a cancelled caller stops waiting for it at once.
- An error response renews the token too **[R]**: read the headers before the status. The same holds for an
  answer whose body breaks off or is too large, so the HTTP engine hands over headers without a body.
- A token that could not be stored stays in memory; the next exchange stores it first and sends nothing until
  that works. The answer it came with counts as failed.
- What cannot be saved: with strict tokens, an answer that never arrives takes the sign-in with it. If E7 shows
  strict tokens, expect a new sign-in after some network failures, not only every two weeks.
- Never compare an old with a new token, and never fall back to an older one.

### 3.6 Refusals

| Answer | Meaning | Action |
|---|---|---|
| 421, `AUTHENTICATION_REQUIRED` **[D]** | signed out or expired | needs sign-in; keep all local state |
| 421 right after a successful sign-in **[R]** (forum thread 841292) | usually an encoding mistake in the token | parse again as in §3.4, one retry after 2 s, then report failure |
| 401, `AUTHENTICATION_FAILED` with a web token | web token **or** API token refused | call `users/caller` **without** a web token: 421 means the API token is fine and the user must sign in; 401 means the API token is refused |
| 401 without a web token **[O]** | wrong or revoked API token | `icloud_app_token` |

Observed bodies (no token; a made-up token of 64 characters):

```
HTTP 401  {"uuid":"…","serverErrorCode":"AUTHENTICATION_FAILED","reason":"no auth method found"}
HTTP 401  {"uuid":"…","reason":"Authentication failed, please check you have the correct API Token for this container","serverErrorCode":"AUTHENTICATION_FAILED"}
```

`reason` is prose, not a contract: no decision depends on it.

### 3.7 Sign-out

There is no documented endpoint that revokes a web token; CloudKit JS only forgets it **[O]**. Signing
out deletes the stored token. The user can end every web session by changing the Apple Account password.

---

## 4. Data plane

### 4.1 Endpoints used

| Need | Request |
|---|---|
| Who is signed in | `GET public/users/caller` → `userRecordName` (at the top level **[R]** or in `users[0]` **[D]**: accept both) |
| Is there a library, is there a link file | `GET private/zones/list` |
| Read | `POST private/changes/zone` (`records/changes` is deprecated **[D]**) |
| Value of a conflicting record | `POST private/records/lookup` |
| Write | `POST private/records/modify` |

`zones/lookup` is not used: developers report odd results for it (threads 850775, 850824), and
`changes/zone` answers the same question. Those threads could not be opened by our tools; the statement
rests on the task's summary.

### 4.2 Read

```json
{"zones":[{"zoneID":{"zoneName":"SnippetLibrary"},"syncToken":"<omitted the first time>","resultsLimit":200}]}
```

```json
{"zones":[{"zoneID":{"zoneName":"SnippetLibrary","ownerRecordName":"_…"},"syncToken":"…","moreComing":false,
  "records":[{"recordName":"<uuid>","recordType":"SnippetRecord","recordChangeTag":"…",
    "fields":{"rev":{"value":"…","type":"STRING"},"deleted":{"value":0,"type":"INT64"},"blob":{"value":"<base64>","type":"BYTES"}},
    "created":{"timestamp":0},"modified":{"timestamp":0}}]}]}
```

- At most 200 records per response **[D]**. Continue with the returned `syncToken` while `moreComing` **[D]**.
- An error can sit **inside** `zones[0]` of an HTTP 200 answer **[D]**. It must never read as an empty page.
- `{"recordName":"…","deleted":true}` at record level is a *physical* deletion **[D]**, unrelated to the field `deleted`.
- A missing `deleted` field reads as "not deleted", as in Swift (`CloudKitRecordMapping.swift:536`).
- The feed holds each record's current state, not its history, and a web client sees records written by
  devices with their tags **[R]** ([shellwing #359][sw359]).
- Web `syncToken`s and device change tokens are different formats. Nothing is shared between devices
  except the records, so CKSyncEngine devices do not notice how a record was written **[R]** (a vault
  shared by iPhone, Mac and Linux), E4.
- An answer above 8 MiB is not read. The page is asked for again with `resultsLimit` 40, then 5, which always fits.
- Which error an expired or foreign `syncToken` gives is undocumented; one project treats `BAD_REQUEST`
  on a request that carried a token as that case **[R]**. Rule: any 400 on a call with a `syncToken` is
  retried **once without it**. If that works, it was the token (§5.3).

### 4.3 Write

`CloudKitRequests.save` is the reference **[C]**:

```json
{"zoneID":{"zoneName":"SnippetLibrary"},"atomic":false,"desiredKeys":["rev","deleted"],
 "operations":[{"operationType":"update","record":{"recordName":"<uuid>","recordType":"SnippetRecord",
   "recordChangeTag":"<tag>","fields":{"rev":{"value":"…","type":"STRING"},
   "deleted":{"value":0,"type":"INT64"},"blob":{"value":"<base64>","type":"BYTES"}}}}]}
```

- `create` when the record has no generation, `update` with the tag otherwise. `update` changes only the
  named fields **[D]**, which keeps a field that a later Apple version adds, as the native save does.
- **Never** `forceUpdate`, `forceReplace`, `replace`, `delete` or `forceDelete` in this zone. The request
  builder has no way to express them.
- `atomic` is `true` by default for custom zones **[D]**; it must be sent as `false`.
- A shipped Apple app reads the INT64 as the deletion flag: proven with the shipping mapper (vector `I01`) **[C]**.
- Limits: 200 operations, 1 MB per record without assets **[D]**. Whether 900,000 raw bytes, 1.2 MB as
  base64, are accepted is **[A]**, E8. If not, the Android ceiling is the measured one and larger
  records are refused locally with `record_too_large`; never use an asset.
- A saved record comes back with its new `recordChangeTag`. Accept it only when `recordName`, `rev` and
  `deleted` match what was sent and the tag is not empty (as `CloudKitTransport.submissionOutcome`).

### 4.4 Errors

Documented codes and statuses ([Error Codes][ws-err]), plus `ZONE_BUSY` and `UNIQUE_FIELD_ERROR`, which
CloudKit JS also knows **[O]**:

| Code (HTTP) | For the whole call | For one record |
|---|---|---|
| `CONFLICT` (409), `EXISTS` (409) | not expected: treat as busy | conflict; look the record up (§5.4) |
| `NOT_FOUND` (404) | not expected: `internal_error` | on `update`: conflict without a value, then §5.5 |
| `ZONE_NOT_FOUND` (404) | §5.5 | §5.5 |
| `TRY_AGAIN_LATER` (503 **[D]**, 409 **[R]**), `THROTTLED` (429), `ZONE_BUSY`, `INTERNAL_ERROR` (500), any other 5xx | §4.5 | rate-limited, `retryAfter` or 5 s |
| `ACCESS_DENIED` (403) | private database blocked (§6) | permanent `forbidden` |
| `QUOTA_EXCEEDED` (413) | `quota_exceeded` | permanent `quota_exceeded` |
| 413 without a code | the request is halved until the record is found | permanent `record_too_large` |
| `BAD_REQUEST` (400) | with a `syncToken`: §4.2; else permanent `internal_error` | permanent `internal_error` |
| `ATOMIC_ERROR`, `VALIDATING_REFERENCE_ERROR` | permanent `internal_error` | same |
| `AUTHENTICATION_*` | §3.6 | whole call |
| unknown code | unreachable, back off | rate-limited (never refuse a record for ever over an unknown word) |

`retryAfter` is in the error dictionary; without it Apple says the operation cannot be retried **[D]**,
yet contention answers come without it **[R]**, so the table decides, not its presence.

### 4.5 Contention and throttling

Two writes to one zone at once: one of them gets `409 TRY_AGAIN_LATER`, "Sync zone CAS Op-Lock failed"
**[R]** ([shellwing #359][sw359]). Another device's write can cause it. Retry the same body after 1, 2
and 4 s, or after `retryAfter` when it is given and at most 10 s, then return a rate limit and let the engine
back off. Repeating is safe: a `create` or `update` that did land answers `CONFLICT` with our own value.

### 4.6 Notifications and polling

APNs does not reach Android. The web service's own `tokens/create` gives browsers a long-poll address **[R]**;
its reference pages now redirect to general APNs documentation **[O]**, so it is not used. Android polls:

| Trigger | Requests |
|---|---|
| Quiet poll, every 60 s while the app is visible | 1 (`changes/zone` from the cursor) |
| Local change, 3 s after the last edit, at most 15 s | 3 (key probe, `modify`, `changes/zone`), plus 1 for conflicts |
| Return to the foreground (unless synced in the last 30 s) | 1 |
| WorkManager, every 6 hours, network required | 1 |

One request takes about 0.6 to 1 s, 200 small records in one write 4.6 s **[R]**. An idle hour with the
app open costs 60 small requests. CloudKit's per-user limits are not published.

---

## 5. Mapping to `SyncTransport`

`ICloudTransport`, package `core.icloud`, identifier `icloud` (the persisted value Swift uses,
`SyncBackendSelectionStore.swift:355`), `supportsPush = true` (the backend accepts writes),
`pollInterval = 60.0`, `roundPacing = (3.0, 15.0, 30.0)`. State directory
`Sync/Providers/<key>/` by the existing scheme (brief 01, `protocolLocations`): key = first 16 bytes,
lower-case hex, of SHA-256 over `"snippets.sync.provider.v1" NUL "icloud" NUL container NUL environment`.
Not the legacy `Sync/base.json` that Apple devices use for iCloud.

### 5.1 Scope

- `accountIdentity` = `CloudKitAccountIdentity.derive`: SHA-256 over five fields, each preceded by its
  length as a 64-bit big-endian number: `snippets-cloudkit-account-v1`, container, `private`,
  environment, user record name (`CloudKitRecordMapping.swift:95-122`). Proven equal in Kotlin **[C]**.
  That the web and the device report the same user record name is **[R]** ([shellwing design][swdoc]), E5.
- The raw name is held in memory only. The session store keeps the token and the identity together.
- `datasetIdentity` = `null`, as in the Swift transport. CloudKit has no generation id for a zone.
- A web token belongs to one user, and only a new sign-in can change that. So `preflightScope` answers
  from the session store **without a request**; a missing token throws `Rejected(AuthenticationRequired)`.
  Each feed answer's `zoneID.ownerRecordName` is checked against the identity when present; a mismatch
  throws `AccountChanged`.

### 5.2 Method by method

| Contract | iCloud |
|---|---|
| `resolveAccountIdentity`, `preflightScope` | §5.1. `checkpointIssue` is always `null`: there is no private checkpoint |
| `fetchChanges(since)` | one `changes/zone` page. Cursor `ck1:<syncToken>`, kind `LEGACY` |
| `submit(records, at)` | key probe (§5.6); batches of at most 200 records and 1,500,000 blob bytes, one after another; conflicts looked up |
| `resetAfterAccountReview`, `resetAfterCheckpointReview`, `resetForLocalFullResync` | check both expected values, forget the in-memory notes of §5.4 and §5.5 |
| `resetAfterRemoteDataResetReview` | the same, and refused while there is no zone: only an Apple device may recreate it |
| `acknowledgeFetched` | default |
| `shutdown` | stop accepting calls, wait for the running exchange (at most 60 s) |
| `events` | `AuthenticationRequired` when a call meets a refused sign-in; `CursorInvalidated` with §5.3 |

`recordVersion` = the UTF-8 bytes of `recordChangeTag`. It is not interchangeable with the archive that
Apple devices store, and never leaves the phone.

### 5.3 A cursor that is no longer valid

When §4.2 had to drop the token, the page is returned with `isFullResync = true` and, if a cursor had been
given, `replacesPriorPages = true`, as `InMemoryTransport` does. A cursor without the `ck1:` prefix is
treated the same way. The flag stays set on every page of that read (the engine refuses a mix,
`SyncEngine.swift:1784-1790`); the transport marks it in the cursor: `ck1f:<syncToken>` while a full read
continues, `ck1:` on its last page. A read that starts from `null` is not flagged, as in the in-memory fake, but
its cursor is `ck1n:<syncToken>` until its last page, because a physical deletion means nothing during a first
read and data loss after it (§5.5). If a token of the full read is refused as well, the call fails as
unreachable: starting over again could go on for ever.

### 5.4 Never an older generation than an answered submit

The rule: `snippets/Core/SyncTransport.swift:585-588`, history in `docs/cloud-sync.md:748-756`. This
transport satisfies it by construction:

- it keeps **no inbox**: a page is requested after the submit was answered, never before;
- the pages read by the key probe are thrown away, not reused;
- as a guard, the transport remembers, per submitted id and for as long as it lives, every tag that a later one
  has *replaced*. A feed entry that carries one of them is older than the answer: the page is requested once
  more, then the call fails as unreachable. The cursor does not move. The notes go when a full read replaces an
  invalid cursor: a recreated zone could issue the same tags again.

A `CONFLICT` answer names no server value **[D]**, so the transport looks up all conflicting ids of the
batch in one `records/lookup` and returns `Conflict(remote)`. A lookup that fails gives `Conflict(null)`,
and the engine holds the cursor. If the value found has our own `rev` and flag, the first attempt had landed:
it is still reported as a conflict, and the engine settles the exact echo.

When a call of several batches fails halfway, the answers that did come are returned. The records of the batch
without an answer are `Conflict(null)`, because only that keeps the engine from forgetting an offer that may have
landed (`finishSubmit` in `CloudKitSyncEngineAdapter.swift`); those never sent are rate-limited. If nothing was
accepted yet, the call throws.

### 5.5 Data that disappeared

| Seen | Before this phone ever synced (`since == null`) | Later |
|---|---|---|
| `ZONE_NOT_FOUND` | linking or first sync stops with `icloud_library_missing`. The zone is **never** created | `RemoteDataReset("icloud_zone_missing")` |
| physical deletion in the feed | ignored | `RemoteDataReset("icloud_record_removed")`, as on Apple devices |
| `NOT_FOUND` for an `update` | cannot happen | `Conflict(null)` for the record (the conformance suite requires it), and the next `fetchChanges` with a cursor throws `RemoteDataReset("icloud_record_removed")`. Without a cursor the first full read may show the record; if the same record is missing again, the next one throws. Otherwise the engine would wait for ever for a value that never comes |

The review offers no "Restore from This Device" on Android: text and button say to use an Apple device.
After an Apple device recreated the zone, `Check Again` finds it and the whole library is merged with it. It
is the engine's `RESTORE_CLOUD_FROM_THIS_DEVICE`, which starts over with an empty base. Clearing the stop alone
would not do: a record that the Apple device did not have would go on counting as sent and reach nobody.

### 5.6 The key probe

The engine submits before it fetches, so a changed `K_sync` would be noticed only after damage (§1.2).
Before the first batch of a `submit`, the transport reads the feed from `at` and judges each record's seal
(`ICloudKeyCheck`: opens, refused, or a format this build does not know, which says nothing about the key):

- one record since `at` that **refuses the key** stops the submit: `Rejected(Permanent("icloud_key_changed"))`,
  nothing written. A record that opens beside it proves nothing. It may be older than the change of keys, or be
  this phone's own write from the moment between check and write;
- a transport that has not yet seen any record of the library open also reads the library until one does. This
  covers a start, or a new key, with nothing new since `at`. An empty library passes;
- records known not to speak against the key do not count. They are in `unreadable.json` beside `base.json`, by id
  and tag, and are written **only when a link has just proven the key** (`proveKeyAfterLinking`, §7.6). The file is
  disposable: without it one old damaged record causes one false stop, which linking again clears;
- otherwise go on. The pages are discarded.

The first version of this section noted unreadable records at every fetch and left them out of the check, and
stopped only when *none* opened. A poll between the change of keys and the next edit would then have noted every
re-uploaded record, and the edit would have gone out under the old key. The engine holds its cursor before the
first record that does not open, so those records stay in the feed from `at`; no note is needed to see them.

When two Macs settle on the other key, the losing side uploads every record again
(`SyncCoordinator.swift:1494`), so the check stops the phone. The window that remains is the time between two
requests.

### 5.7 Conformance

`ICloudTransportConformanceTest` extends the abstract suite with a fake service on a loopback server
(`FakeCloudKit`, on `com.sun.net.httpserver`): zones, tags, `CONFLICT`, paging at 7 records, token
rotation in **strict** and in lenient mode, and fault switches for §4.4. Suite cases
that need care: *update of a record the backend does not hold is a conflict* (§5.5), *a cursor never
issued is not answered with silence* (§5.3), *every reset refuses another scope* (§5.1).

---

## 6. Advanced Data Protection and other account states

### 6.1 Advanced Data Protection (ADP): impossible today

- Apple: with ADP the service keys are removed from Apple's servers, and web access re-uploads keys "only
  … corresponding to an allow list of services normally accessible on iCloud.com" **[D]**
  ([Platform Security][adp]). A third-party container is not on that list. Apple says so nowhere explicitly.
- Tested by another developer on 2026-09-14 with web access on and a trusted device approved **[R]**
  ([MistKit #486][mk486]): password and two-factor code succeed, then Apple's landing page gets
  `{"status":13}` and shows "Authentication Error". Without web access it gets `12` and shows "iCloud
  Data Web Access is Off".
- We read the landing page's script **[O]** (`cdn.apple-cloudkit.com/ck-auth/scripts/ckauth.js`, sha256
  `ce044c73…9676`): `0` success, `7` terms, `11` wait, `12` web access off, anything else the generic
  error. **Only `0` redirects.** In every other case the browser stays on Apple's page.
- A token from before ADP was turned on, or one minted by an Apple device through
  `CKFetchWebAuthTokenOperation`, gets HTTP 403 `ACCESS_DENIED`, "private db access disabled for this
  account" **[R]** (thread 723945; [wdk-backup-cloud #16][wdk16]). So an Apple device cannot hand its
  own web token to the phone instead of a sign-in.

Consequences: the app **cannot detect** ADP at sign-in. It only sees that the user came back without a
token, and must explain the likely causes itself. Turning on "Access iCloud Data on the Web" does **not**
help with ADP; no text may suggest it does. The honest choices are Git, or turning ADP off.

### 6.2 States

| State | What the app sees | Code | What it says |
|---|---|---|---|
| ADP on | returns from the browser without a callback | `icloud_sign_in_incomplete` | the checklist in `screens-icloud.md` §4 |
| ADP turned on later | 403 `ACCESS_DENIED` on a private call **[R]** | `icloud_blocked` | iCloud refuses this app; ADP is the usual cause |
| Web access off, standard protection | no callback; Apple's page explains it **[O]** | `icloud_sign_in_incomplete` | same checklist |
| User cancelled | no callback | `icloud_sign_in_incomplete` | same; no error tone |
| Managed Apple Account | unknown **[A]** | whichever of the above | same checklist names it |
| Apple Account without iCloud, terms not accepted | Apple's page handles terms (`7`) **[O]**; the rest unknown **[A]** | same | same |
| Signed in, library zone missing | `zones/list` without `SnippetLibrary` | `icloud_library_missing` | turn on iCloud sync on an Apple device first |
| Zone there, no records | an empty feed | none | links normally; the library starts with this phone's snippets |
| Another Apple Account than linked | identity differs | `icloud_other_account` | refused, nothing changed |
| iCloud storage full | `QUOTA_EXCEEDED` **[D]** | `quota_exceeded` | iCloud storage is full |

**An Android user with no Snippets library in iCloud** cannot start one from the phone. The key could not
reach a later Apple device (only iCloud Keychain carries it), which would then mint its own and split the
library. The app says this and offers Git.

---

## 7. Linking a phone

The phone needs, once: `K_sync` (64 bytes), and, if secure snippets are set up, `kid`, `vaultSalt`, the KDF
parameters, the user's own recovery wrap and `K_lib`.

### 7.1 Designs compared

| | (a) everything in a QR code | (b) sealed file in iCloud, one-time code | (c) ephemeral key agreement |
|---|---|---|---|
| How | about 1.2 KB sealed in a QR; its key typed or in the QR | file in the zone `SnippetLink`; the code is typed, or scanned | phone publishes a P-256 key; Apple device seals to it (`LibraryKeyBootstrap.swift`) |
| Phone without a camera | impossible: 1.2 KB cannot be typed | **works**: 27 symbols | works only if the phone's key travels through iCloud |
| From a Mac (cannot scan) | works | **works** | same |
| One-time, expiring | only by the reader's goodwill: a photo of the QR works for ever unless the key is separate | **yes**: file removed on use, on closing, after 10 minutes | yes |
| Attacker with the user's iCloud account | not involved | has a file sealed with 128 random bits: useless | can swap the phone's public key. The existing 8-symbol check is 40 bits and the nonce is free to vary: findable by brute force. Needs a longer code or a commitment round |
| Proves the phone is in the right account | no | **yes**: the file is only readable there | yes |
| Secrets stored in plain text | none | none | none |
| Production schema change | no | **no** (§7.2) | no, same trick |
| Vetted formats reused | bundle | **`RecoveryKey`, `PortableKeyBundle`, `KeyWrap`, the shape of `GitSyncRecovery`** | `LibraryKeyBootstrap`, built around a server that authenticates the pairing |
| Apple-side work | small | small: one sheet, one direction, no waiting for the phone | larger: list requests, compare, answer |

**Recommendation: (b).** The user types one code; it works from a Mac and without a camera or Play
services; it is stronger than (c) against the one party that matters, someone inside the iCloud account.

### 7.2 Where the file lives

- Zone **`SnippetLink`**, one record named `link`, record type **`SnippetRecord`**, fields `rev = "link-v1"`,
  `deleted = 0`, `blob` = the file. Zones are data, not schema, and the type and fields already exist in
  Production, so **no schema deployment is needed** **[D]** (record types belong to the container's schema).
- Shipped Apple versions never fetch that zone (§1.1 rule 3). It must not be `SnippetLibrary`: a record
  named `link` there would stop sync on every device (rule 1), and removing it would halt them (rule 2).
- The zone is deleted as a whole when linking ends.

### 7.3 Bytes

Compact JSON, sorted keys, `/` not escaped, no trailing newline, explicit `null`. Standard base64 with
padding unless noted. Vector file `I01-icloud-link.json`: three files written by Swift, opened by Kotlin **[C]**.

```
code      = RecoveryKey.formatted(secret)            16 random bytes → XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXX
linkID    = random UUID, lower case
aad       = "snippets-icloud-link-v1" 00 linkID
key       = HKDF-SHA256(ikm = secret, salt = "snippets-icloud-link-salt-v1", info = aad, 32 bytes)
plaintext = {"accountIdentity":"<base64, 32 bytes>",
             "library":{"key":"…","salt":"…","schemaVersion":1,"scopeID":"sync-v1"},     PortableKeyBundle, unchanged
             "schemaVersion":1,
             "vault":null | {"kdf":{"alg":"…","iterations":600000,"saltP":"…"},
                             "keyWrap":"v1.….…", "kid":"k-…", "vaultSalt":"<base64url, no padding>",
                             "wrapRecovery":null | "v1.….…"}}
keyWrap   = KeyWrap.wrap(K_lib, under: secret, purpose: .recovery, kid, salt: vaultSalt)
file      = {"algorithm":"snippets-icloud-link-hkdf-sha256-aes256gcm-v1",
             "ciphertext":"<base64 of nonce(12) ‖ ciphertext ‖ tag(16), AES-256-GCM, aad>",
             "linkID":"…","schemaVersion":1}         at most 8,192 bytes
```

Two traps:

- `keyWrap` and `wrapRecovery` are different things. `keyWrap` is under the one-time code and is used once.
  `wrapRecovery` is copied from the Apple device's `vault.json` and answers to the recovery key the user saved.
  `joinLibraryVault` stores the identity's wrap in a new `vault.json` (`SecureSnippetStore.swift:1037-1040`,
  Kotlin `:766`); given `keyWrap` there, the one-time code would become a permanent key to the phone's vault,
  and the user's real recovery key would not work. The Kotlin call must take both (§13, K5).
- `wrapPass` and `wrapCLI` are never sent (the reasons in `VaultIdentityStore.swift:108-119`).

The reader checks, in this order: the code's check symbol (a typo is reported as a typo), size, version
before shape, exact key sets, the tag, the account identity, then the two inner formats. The version check
comes first so that a newer file reads as "update Snippets".

What the Kotlin reader insists on, so S1 must not write anything else: the exact key sets above at every level;
integers without a fraction; `linkID` in lower case; `kid`, `saltP` and `alg` as printable ASCII without `"` or `\`,
at most 128, 128 and 64 characters; `vaultSalt` of 32 bytes; `iterations` from 1 to 100,000,000; `wrapRecovery` at most
1,024 characters. The record needs `rev = "link-v1"`; another `rev` reads as "update Snippets".

### 7.4 Expiry

Neither device's clock is trusted. The record carries the server's `modified.timestamp` **[D]** and every
answer an HTTP `Date` header **[O]**. The phone refuses a file when `Date − modified` exceeds 600 s, or is
negative by more than 60 s. The Apple device removes the zone at 10 minutes by its own timer. An answer without
either time counts as expired. An old file put back by someone in the account would look fresh, and still opens
only with the code it was made for.

### 7.5 Apple device: "Add an Android Phone"

Conditions: iCloud selected, sync on, last round ended synced, environment as the signed app reports it,
`SyncKeyStore.material()` present and equal to what the running engine uses, and the vault either absent or
present with its key. "Vault here, key not here yet" is refused with an explanation.

| State | Leaves on | Next |
|---|---|---|
| `explain` | `Continue` | `authenticate`; `Cancel` closes |
| `authenticate` | owner check passes (Touch ID, Face ID, password) | `publish`. Cancelled: back to `explain`, silent |
| `publish` | zone saved, then record saved with overwrite | `show`. Error: `failed` |
| `show` (code, QR code, 10:00) | the record is gone (lookup every 3 s while visible) | `linked` |
| | timer ends; sheet closes; app quits | zone deleted → `expired` or closed |
| `linked` | `Done` | zone deleted |
| `expired`, `failed` | `New Code` | `authenticate` with a new secret and link id |

- With a vault, the owner check and the wrap are one call that exists: `libraryVaultIdentity(wrappingUnder:reason:)`
  (`SecureSnippetStore.swift:910`). Without a vault, the same owner check that New Recovery Code uses.
- The code is shown only **after** the save succeeded. It is never logged or stored; the clipboard rules are
  those of the Git recovery code.
- Before the zone is created a flag is stored, and at the next launch or sync a flagged zone is deleted. A crash
  therefore leaves, for a while, a file nobody has the code for.
- One link at a time per account: a second device's code overwrites the first, whose code then fails as wrong.
- Never minted here: a missing `K_sync` or vault is not created for the phone's sake.

### 7.6 Phone

| State | Work | Next |
|---|---|---|
| `signed-out` | | `signing-in` |
| `signing-in` | §3.3 | `checking`, or back with the checklist |
| `checking` | `zones/list` | `no-library`, or `needs-code` |
| `needs-code` | the user scans or enters the code; read `SnippetLink`/`link` | no file: "create a code on your Apple device"; too old: expired; wrong code: field error, file untouched |
| `verifying` | open the file (§7.3); `proveKeyAfterLinking` on a transport with the new key: reads `SnippetLibrary` once and requires that at least one record opens if there are any | `icloud_key_mismatch`: nothing stored |
| `vault-check` | §7.7 | `different-vault`, or go on |
| `saving` | in this order: `K_sync`, `K_lib`, `vault.json`, provider record | crash at any point: repeat from `needs-code` with a new code, every step replaces its own result (`ICloudLinkCrashTest`). A crash between `K_lib` and `vault.json` leaves a `K_lib` that nothing names; it opens nothing on the phone, and the next link replaces it. An error or a cancelled prompt after `K_sync` puts back what was there before |
| `consuming` | `delete` of `link` in `SnippetLink`, with its tag. Failure is ignored: the Apple device's timer cleans up | `linked` |
| `linked` | the provider-switch dialog, then the first round | |

`K_lib` is held only between opening the file and storing it, and its store asks for the user's fingerprint, face
or screen lock where the Keystore policy requires it.

### 7.7 A vault already on the phone

| Vault on the phone | What happens |
|---|---|
| none, or never used (`isUnusedVault`) | replaced by the iCloud vault |
| same `kid` and salt | kept, with its own recovery wrap; the key is stored if it was missing |
| different, used, and **never synced** by any provider | offer to move: `resealIntoLibraryVault` re-seals every record under the iCloud key in one write, after authentication. Nobody else has the old scope |
| different and used with Git or Snippets Cloud | refuse with `differentVault(count)`. Other devices still use that scope. Way out: export an encrypted backup, remove secure snippets from this phone, link, import the backup |
| the file has no vault, the phone has one | link ordinary sync; the phone's secure snippets would reach Apple devices under a scope they do not know. Refuse until the user sets up secure snippets on the Apple device, then treat as above |
| the file has no vault, the phone has an unused one | the unused `vault.json` is removed. Otherwise the next `Make Secure` would seal under it, since only *minting* is refused (G3) |

Built as `SecureSnippetStore.planLinkedVault`, `adoptLinkedVault` and `moveIntoLinkedVault`. "Never synced" is
`SecureSyncBookkeeping.hasSecureSyncHistory`, asked before and again after the owner's prompt.

### 7.8 Keys that change later

| Event | Effect on the phone |
|---|---|
| Two Macs minted different `K_sync` before iCloud Keychain agreed (`SyncKeyStore.swift:40-50`: only the first time, within about a minute) | the loser re-uploads everything; the probe (§5.6) stops the phone; it needs a new link. The conditions in §7.5 make a link during that minute unlikely, not impossible |
| Link again with the same keys | nothing changes except the sign-in |
| Link again with another `K_sync` | the port of `discardAgreedBaseIfWireKeyChanged` runs: all records are offered again, their tags kept |
| Secure snippets set up **after** linking without a vault | records arrive with a `kid` the phone lacks: they wait (`waitingForVault`), ordinary ones sync. Text: link again |
| `K_lib` changes | not possible for an iCloud library today: the first published identity wins and is never replaced |
| Provider changed to Git on the Mac | the Mac leaves iCloud; the phone keeps syncing with the iCloud copy. As between two Apple devices today |

---

## 8. Secure snippets in both directions

Question: does a shipped Apple version accept secure records an Android phone creates or edits, unchanged?

**Yes, once the phone holds the same `kid`, salt and `K_lib`.** The path on the Apple side **[C]**:

1. `makeWireRecord` checks type, UUID name, zone, size, and a server tag. Nothing names a platform.
2. The envelope opens under `K_sync`, scope `sync-v1`. Kotlin seals identically (vectors `V10`–`V12`, `V18`).
3. `classifyRemote` compares `x.vaultKID` with the local `kid` (`SnippetLibraryBridge.swift:468-531`).
4. `vaultRecord(from:)` copies the sealed text and `x.vaultContentHash` (`SyncLibraryProjection.swift:245-311`).
5. Reveal opens the body with the per-record key and the associated data built from `kid` and id (vectors
   `V01`–`V03`, `V05`).

What Android must therefore always write (all covered by the existing ports or their tests):

| Requirement | Consequence if missing |
|---|---|
| `x.vaultKID` on every live secure envelope **and** on secure tombstones (`SyncEnvelope.swift:1344`) | an unstamped tombstone for an existing record is "incompatible" and halts the Apple device |
| `x.vaultContentHash`, the keyed hash | merges while locked see a false change |
| `origin` as eight lower-case hex digits | the whole envelope is refused |
| promotion and demotion through `transitionEnvelope` semantics | the plain copy stays in `snippets.json` elsewhere |
| secure conflicts as `contentConflict.v1.*` carriers | the losing text is lost |

Gaps:

- **G1.** Kotlin's journal, projection, engine and bridge are still being built on other branches. The
  statement is about formats, and must be re-tested with real engines (K8) before release.
- **G2.** A vault set up on an Apple device after linking needs a second link (§7.8).
- **G3.** Android cannot publish a vault identity (that is an iCloud Keychain item). With no vault in the
  link, `Make Secure` must be refused with `icloud_vault_setup_required`; it must never mint a vault while
  iCloud is the provider. Same rule as Git's `libraryVaultSetupRequired`.
- **G4.** A user with two rival `kid`s from before the identity was shared has a halted device already. The
  phone gets the linking device's vault and halts on the other's records in the same way.
- **G5.** Very old Apple versions save without a condition (`docs/cloud-sync.md`, "fleet-wide compatibility
  risk"). They can overwrite a phone's edit, as they can another Mac's.
- **G6.** The tag-list loop between devices described in `PLAN.md` also applies between Apple and Android.

---

## 9. Trust and privacy

| Item | Where on the phone | Protection |
|---|---|---|
| Web auth token, account identity | one file in `noBackupFilesDir` | AES-256-GCM with a Keystore key, no user presence (background rounds need it); replaced atomically |
| `K_sync` | the wire-key store the Git provider uses, under scope `icloud-v1-<environment>` | same class as a Git library key |
| `K_lib` | `VaultKeyStore`, by `kid` | user authentication, as today |
| Link code, link file | memory only, the typed or scanned code until its screen closes | arrays wiped after use; never in saved state or a log |
| User record name | memory only | never stored, logged or shown |
| API token | in the APK | not a secret (§3.2) |

- **Apple learns** the phone's address and the times it syncs, as for any iCloud client. Record contents are
  sealed before they leave the phone. Unlike an Apple device, the phone reaches Apple as a web session.
- **Snippets' developer learns nothing**: no server of ours is involved.
- **Google learns that the scanner is used**, in builds that contain it (`hasCodeScanner`), but not what was
  scanned. In Google's words:
  - "All image processing occurs on the device and Google doesn't store the results or image data"
    ([code scanner][gscan]); ML Kit "does not send that data and the resultant outputs to Google servers"
    ([terms][gterms]).
  - ML Kit does send "metrics about the performance and utilization of the APIs in your app" (terms). The
    [data disclosure][gdata] names `play-services-code-scanner` and lists for all features: manufacturer,
    model, OS version and build; the app's package name and version; per-installation identifiers, and for
    "thin" features also a "device identifier"; latency, API configuration, input and output size, event
    types and error codes. All "for diagnostics and usage analytics", over HTTPS, not passed to third
    parties. The page does not say which features are "thin"; the scanner is delivered through Play
    services, so assume that it is one. It names no way to turn this off.
  - With auto zoom it would also send a session id, zoom changes and the place of the code in the picture. The
    app leaves auto zoom off, which is the default.
  - "You are responsible for informing users of your app about Google's processing of ML Kit metrics data as
    required by applicable law" (terms): the privacy policy and the Data safety form have to name it.

  Nothing of it runs before the first scan: the app removes ML Kit's initializer from the manifest and calls
  `MlKit.initialize` itself, as [Google documents][gmlkit]. An install from Google Play fetches the
  scanner module with the app (`com.google.mlkit.vision.DEPENDENCIES`); otherwise the first scan does.
- **The web session is limited** to this container: it is issued for the container's API token, so it should not
  reach mail or photos **[A]**. It does let its holder read the sealed records and delete them.

Unlinking the phone turns sync off, or stops there if that is refused. Then the link record is replaced by the
mark `unlinking`: from here on the phone counts as not linked. `K_sync` for iCloud and the web token go next, the
mark last. After a failure or the end of the process the next start, the next sign-in or `Try Again` does the
rest, always before anything new is stored. If the record is damaged, or a key is there without a record, the
screen offers `Reset iCloud…`, which is the same operation.
Snippets stay. Secure snippets and `K_lib` stay too, since they are the user's local vault; `Remove from
This Device` in Secure Snippets removes them.

**A lost phone.** Nothing can take the keys back from it: `K_sync` and `K_lib` cannot be replaced for an
iCloud library today. The owner can cut its access to *new* data by changing the Apple Account password, which
should end web sessions **[A]**. The Keystore and the screen lock protect what is there. The Apple-side text
must not promise a "remove this phone" button. Key replacement for iCloud libraries is a separate project.

`docs/privacy-policy.md` ("Optional iCloud sync") needs one paragraph: on Android the user signs in on Apple's
page, the app stores the resulting token on the phone, and keys move from an Apple device by a one-time code. In a
build with the scanner it also needs the sentence about Google's metrics above.

[gscan]: https://developers.google.com/ml-kit/vision/barcode-scanning/code-scanner
[gterms]: https://developers.google.com/ml-kit/terms
[gdata]: https://developers.google.com/ml-kit/android-data-disclosure
[gmlkit]: https://developers.google.com/android/reference/com/google/mlkit/common/MlKit

---

## 10. Policy risks

| Risk | Source | Assessment |
|---|---|---|
| Is a native Android app allowed to use the CloudKit APIs? They are for "Your Applications, Web Software, and/or Your end users". An "Application" is software "for specific use with an Apple-branded product"; "Web Software" is "web-based versions of Your software applications". Use there must be "comparable", "as determined in Apple's sole discretion" | [DPLA][dpla], Definitions; Attachment 4, 1.1 | **Unclear, and the main non-technical risk.** A native Android app fits neither definition word for word. Apple's reference says an API token is for "a website or an embedded web view in a native app" **[D]**. At least two other projects ship a native Android client **[R]**. Ask Apple in writing (O7). This is a reading of the text, not legal advice |
| No fee for iCloud access through the app | DPLA, Attachment 4, 2.2 | fine while Snippets is free; never put iCloud behind a payment |
| Copying or porting CloudKit JS | notice at the top of the file **[O]** | avoided (§2) |
| Apple changes or closes the web service | "Apple has no express or implied obligation to provide, or continue to provide, the iCloud service" ([DPLA][dpla]); the reference is from 2016 | cannot be mitigated; Git stays the alternative, and the phone keeps its whole library locally |
| Google Play, from April 2027: apps with optional sign-in must restore the signed-in state on a new device | [Play Console Help][playq] | the app excludes all data from backup and has no accounts of its own. Whether an optional Apple sign-in counts needs the owner's reading. Restoring an iCloud session without the keys is useless, and restoring the keys breaks the rule that they never leave the device |
| Google Play Data safety form | Play policy | sync data leaves the device, encrypted, at the user's request: declare as for Git |
| App Review, Apple side: "don't include names, icons, or imagery of other mobile platforms … in your app or metadata, unless there is specific, approved interactive functionality" | [App Review Guidelines 2.3.10][arg] | **medium.** Linking a phone is interactive functionality, but it must be *approved*: explain it in the review notes of the first release that has it, with a video. No Android robot, nothing in screenshots or the description. If it is refused, the title becomes `Add a Phone` and the texts say "your other phone"; nothing else changes |

---

## 11. Owner actions and experiments

### 11.1 Actions

| # | Where | Exactly |
|---|---|---|
| O1 | CloudKit Console → container `iCloud.com.khm.snippets` → **Development** → Tokens & Keys → API Tokens → + | Name `Snippets Android (development)`; Sign In Callback: *URL Redirect*, `cloudkit-icloud.com.khm.snippets://signed-in-dev`; Allowed Origins: *Any domain*; user discoverability: *off*; Save. Keep the token out of the repository |
| O2 | the same under **Production** | Name `Snippets Android`; callback `cloudkit-icloud.com.khm.snippets://signed-in`; the rest as O1 |
| O3 | both environments → Schema → Record Types | Confirm `SnippetRecord` has `rev` String, `deleted` Int(64), `blob` Bytes. Change nothing |
| O4 | Development → Schema → Security Roles, then deploy | Optional: for `SnippetRecord` remove *Create* from `_icloud` and *Read* from `_world` (public database only). Check first that the private database is unaffected in Development |
| O5 | an iPhone or Mac on a **test** Apple Account without ADP | needed for every experiment; a second account with ADP for E9 |
| O6 | build machine | `snippets.icloud.apiToken.development` and `.production` in `local.properties` or CI secrets |
| O7 | Apple Developer Support | Ask: "May our native Android app, the counterpart of our Mac and iOS app, use CloudKit Web Services with an API token and the user's web sign-in to reach the same private container?" Keep the answer |

### 11.2 Experiments

`P` stands for `snippets-android/tools/icloud-probe/icloud_probe.py`, after
`export SNIPPETS_CK_API_TOKEN=<the token for that environment>`. The script prints no tokens, names or
bodies, and never writes to `SnippetLibrary`: `writes` works in Development only, in its own zone
`SnippetProbe`, and `linkzone` in `SnippetLink`. It was run against Apple with an
invalid token and, for every command except `signin` and `soak`, against a loopback imitation **[C]**.

| # | Question | Do | Pass | Otherwise |
|---|---|---|---|---|
| E1 | Is the token good? | `P status`, both environments | HTTP 421, `sign-in page: idmsa.apple.com` | redo O1/O2 |
| E2 | Does Apple's page return to the **Auth Tab**? | §11.3 on `emulator-5556` and one phone, Chrome 137 or later | `token: yes`, no app chooser | **stop: the owner decides again** (§3.4): the intent path with its risks, a WebView (§3.3), or no-go |
| E3 | Is the right browser found? | the app itself, with Chrome installed and another browser as default: first one with Auth Tabs, if there is any, then one without. Then with Chrome disabled | the default one if it has Auth Tabs, else Chrome; without any the `no_browser` card, and its button opens Chrome in the store | the choice in `AppleSignInTab` |
| E4 | Is the real library readable? | `P --env production signin`, `callback`, `zones`, `feed` (all read-only) | the one record shape of §1; counts plausible; `physically-removed=0`; note the answer to "a cursor never issued" | mapping changes in §4.2 |
| E5 | Same account name on both sides? | on a Mac: `P --env production --base ~/Library/Application\ Support/SnippetsClone/Sync/base.json whoami` | `MATCH` | the identity check in §7.3 becomes "same as last time" only |
| E6 | Do **shipped** Apple apps ignore `SnippetLink`? | with the Debug Mac app syncing in Development: `P linkzone`, `Sync Now`, edit a snippet, Return (deletes the zone), `Sync Now`. Then `P --env production linkzone` with a **test** account and the released iPhone app | status stays "synced" throughout | the link file moves into the QR code (design a), phones without a camera are left out |
| E7 | How long does a sign-in last? | after signing in with "Keep me signed in": `P tokens`, then leave `P soak --minutes 60` running for 16 days | `renewed` still works after day 14 | the app announces the two-week limit in its texts (they already allow for it) |
| E8 | Limits and error words | `P writes`, `P --zone SnippetProbe feed` (Development) | 900,000 bytes `saved`; second create and stale update `CONFLICT`; update of a missing record not `saved` | lower ceiling; adjust §4.4 |
| E9 | ADP | on the ADP test account: `P signin` | stays on Apple's error page | if it signs in, ADP works after all and §6.1 is rewritten |
| E10 | Does anything of the sign-in address come back? | after E2: write down the parameter **names** of `redirectURL` and of the callback, and whether the value of `oauth_token` (or of any other) is in both. Twice, in two sign-ins | a value that differs per sign-in is in both: check it as well (§3.4), and tell the owner: with it a browser without Auth Tabs could be allowed again | nothing changes: the Auth Tab ties the callback to the sign-in |

E1 to E5 are the go/no-go set together with E6; each is about a minute of hands-on time once O1 to O3 are done.

### 11.3 A test activity for E2

A debug-only activity, not to be merged (`androidx.browser:browser:1.9.0`):

```kotlin
class SignInProbeActivity : ComponentActivity() {
    private val scheme = "cloudkit-icloud.com.khm.snippets"
    private lateinit var result: TextView
    private val authTab = AuthTabIntent.registerActivityResultLauncher(this) { show("auth tab ${it.resultCode}", it.resultUri) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // The page address comes from `users/caller` (421): adb shell am start -n <pkg>/.SignInProbeActivity -d '<redirectURL>'
        val page = intent.data
        result = TextView(this)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(Button(context).apply { text = "Auth Tab"; setOnClickListener { AuthTabIntent.Builder().build().launch(authTab, page!!, scheme) } })
            addView(result)
        })
    }
    // Never show the token itself.
    private fun show(how: String, uri: Uri?) { result.text = "$how, token: ${if (uri?.getQueryParameter("ckWebAuthToken").isNullOrEmpty()) "no" else "yes"}, host: ${uri?.host}" }
}
```

```xml
<activity android:name=".SignInProbeActivity" android:exported="true" />
```

`auth tab -1` (`RESULT_OK`) with `token: yes` is a pass. A browser without Auth Tabs opens a Custom Tab here
and ends with `auth tab 0`. Also press back in the middle of a sign-in, and rotate the phone while the page is open.

---

## 12. What is already proven here

| Statement | By |
|---|---|
| Kotlin derives the same account identity as the shipping Swift code | `ICloudSwiftVectorsTest`, vector `I01` (emitted from the unmodified `CloudKitRecordMapping.swift`) |
| A link file written with Swift's crypto opens in Kotlin; typos, other codes, other accounts, damage, age and newer versions are told apart | `ICloudLinkFileTest` |
| The user's recovery wrap survives linking and does not answer to the one-time code | same, and `LinkedVaultTest` |
| Every row of §7.7, and a crash before and after every durable step | `LinkedVaultTest`, `SecureStoreCrashTest` |
| A process that ends before or after any durable step of link, link again, move or unlink: the next start tells the truth, the phone's own secure snippets open, and both linking and unlinking go on from there | `ICloudLinkCrashTest` in `:app`, over real files, with test stores for secrets and keys |
| A sealed record survives the web form bit for bit | `ICloudTransportTest` |
| The fields written are exactly those of the shipping mapper, and shipped Swift reads INT64 0/1 as the deletion flag | `ICloudSwiftVectorsTest` |
| An error inside a successful answer never reads as an empty feed; every known refusal has its own class | `CloudKitWebClientTest`, `ICloudTransportTest` |
| The transport contract, with strict and with lenient tokens | `ICloudTransportConformanceTest` |
| Secure snippets created, edited, promoted, demoted, deleted and in conflict from both sides, through one zone | `ICloudInteropTest`: the shipping Swift engine, bridge, stores, vault and `CloudKitTransport` with only `CKSyncEngine` replaced, against this transport. The Kotlin side is still the harness's stand-in for the engine |
| §1.1 rules 1 and 2 and §1.2: another record type stops an Apple device, a physical deletion halts it, a record under another key leaves it "synced" for ever | same, with the shipping adapter and engine. Rule 3 is only read from the code: E6 |
| Error bodies for a missing and a wrong API token | requests to Apple, 2026-12-25 |
| Which sign-in outcomes return to an app (only success) | Apple's `ckauth.js`, 2026-12-25 |

### 12.1 Where an experiment's answer goes

| Assumption | The one place | Experiment |
|---|---|---|
| Header names, encoding, length, callback, wait before the retry of a fresh token | `CloudKitTokenRules` | E1, E2, E3, E7 |
| Error words and statuses, and which one means a stale cursor | `CloudKitErrorWords` | E1, E4, E8, E9 |
| Blob, batch, page and answer sizes | `CloudKitLimits` | E8 |
| What a place in the feed is, and its cursor | `CloudKitPosition` | E4 |
| Whose name the service reports, and how | `CloudKitAccount` | E5 |
| Names of container, zones, record type and link record | `CloudKitSchema` | E6 |

`FakeCloudKit` has a switch for each open question (token mode, words, sizes, where the user is named).

Not proven, because it needs an account: everything marked **[A]**, and every **[R]** in §3 and §4.

---

## 13. Work breakdown

Sizes: S under 300 lines with tests, M under 1,000, L more.

### Kotlin `:core`

| # | Item | Size | Needs |
|---|---|---|---|
| K1 | **Built.** `core.icloud.CloudKitWebClient`: addresses, mutex, token rotation, error classes, limits on answer size | M | E1, E4 to confirm |
| K2 | **Built.** `FakeCloudKit` test server, strict and lenient token modes, fault switches | M | none |
| K3 | **Built** against K2. `ICloudTransport` + conformance + the cases of §5.3 to §5.6 | L | K1, K2 |
| K4 | **Built.** `ICloudLinkFile` reader in main (strict JSON from `core.canonical`, wiped arrays) and `ICloudLinkMailbox`, which reads and removes the record | S | none |
| K5 | **Vault half built.** `LinkedVault` carries the key itself and `wrapRecovery`, so the one-time wrap cannot reach `vault.json`; the table of §7.7. `icloud_vault_setup_required` is `Failure.LibraryVaultSetupRequired`, given by `VaultProviderPolicy.libraryOwnsVault`, which the provider selection (K7) must set for iCloud | M | K7 |
| K6 | **Built** as `CoreICloudLinking` in `:app`: the state machine of §7.6. `ICloudLinkCrashTest` ends the process before and after every durable step of link, link again, move and unlink | M | K3, K4, K5 |
| K7 | Provider selection: raw value `icloud`, state directory, wire-key fingerprint per provider | S | the coordinator port |
| K8 | Two-engine tests: Kotlin engine against a Swift engine through a shared `FakeCloudKit`, secure create, edit, delete, promote, demote, conflict. **The harness exists** (`ICloudInteropTest`); replace its stand-in with the ported engine | S | the engine port |

### Kotlin `:app`

| # | Item | Size | Needs |
|---|---|---|---|
| A1 | **Built.** `androidx.browser` dependency, Auth Tab without fallback, build-time tokens | S | E2, E3 to confirm |
| A2 | Keystore-backed session store; `noBackupFilesDir` | S | the key store port |
| A3 | Screens of `screens-icloud.md`, provider chooser, status and problem texts | M | K6 (fakes first) |
| A4 | Polling, foreground rounds, WorkManager job | S | the coordinator port |

### Swift

| # | Item | Files | Size | Needs |
|---|---|---|---|---|
| S1 | `ICloudLinkFile` writer and reader | new `snippets/Core/ICloudLinkFile.swift` (Foundation and CryptoKit only); tests `Tests/Core/ICloudLinkFileTests.swift` with vector `I01` | S | none |
| S2 | `CloudKitLinkPublisher`: zone save, record overwrite, lookup, zone delete, crash flag | new `snippets/Sync/CloudKitLinkPublisher.swift` (app targets, macOS 15); protocol for a fake; tests in `snippets-ios-tests/` | M | S1, E6 |
| S3 | `ICloudPhoneLink`: conditions, owner check, bundle, state machine of §7.5 | new `snippets/Sync/ICloudPhoneLink.swift`; small accessor on `SyncCoordinator` for "engine key equals stored key" | M | S2 |
| S4 | iPhone and iPad sheet | new `snippets-ios/AndroidPhoneLinkViewController.swift`; row in `SettingsViewController.swift`; `SettingsCatalog` entry | M | S3 |
| S5 | Mac sheet | new `snippets/AndroidPhoneLinkViewController.swift`; button in `SettingsWindowController.swift` (Sync) | M | S3 |
| S6 | Diagnostics event, privacy policy, `docs/cloud-sync.md` section | per `AGENTS.md`, "Adding or changing a diagnostic event" | S | S3 |

New files must be added to the iOS target by hand. `snippets-cli` gets none of this. Linux is not affected.

### Order

O1–O3, E1–E6 → decision → K1, K2, K4, S1 in parallel → K3, S2 → K5–K7, S3 → A1–A4, S4–S6 → K8, two-device
run → E7 and E8 results into the texts → release behind the build-time token.

---

## 14. Risks and recommendation

| # | Risk | Likelihood | Damage | Answer |
|---|---|---|---|---|
| R1 | ADP users cannot use it, and privacy-minded users of a snippet manager with secure snippets often have ADP on | certain for them | feature missing | say so before sign-in, on both sides; keep Git |
| R2 | Sign-in ends every two weeks or sooner | likely (E7) | annoyance; stale phone | quiet status, one tap to renew, local work never blocked |
| R3 | Apple's page does not return to an Auth Tab | low to medium | no sign-in at all | E2; then the owner decides again (§3.4) |
| R11 | The phone has no browser with Auth Tabs | low where Chrome is kept up to date | no sign-in until one is installed | the `no_browser` card: get or update Chrome, or use Git |
| R4 | Apple objects (§10) or withdraws the service | unknown | feature gone in every APK | O7; build-time switch; local library stays whole |
| R5 | A phone with an outdated key writes unreadable records | very low | silent on Apple devices | probe (§5.6), conditions (§7.5) |
| R6 | A shipped Apple version reacts to the second zone | low | halted devices | E6 **before** any release; fallback (a) |
| R7 | Web limits below 900,000 bytes | medium | very large snippets stay local, visibly | E8 |
| R8 | A lost phone keeps the keys | as with any device | old and, until the password changes, new snippets | honest text; key replacement later |
| R9 | The Kotlin engine is not finished | certain today | schedule | K8 gates release |
| R10 | Our main evidence for a working Android flow is other projects' reports | — | design rests on it | E2 to E5 before K3 starts |

**Recommendation: go, on condition.** Run O1–O3 and E1–E6 first; they cost the owner little and answer every
question that could sink the design. Start K1, K2, K4 and S1 meanwhile: they are small and stay useful for the tests.

**No-go** if any of these holds: E2 fails and the owner accepts neither the risks of §3.4 nor a WebView; E4 shows the private database is
unreadable for a standard account; E6 shows shipped Apple apps stop, and fallback (a) is not acceptable; Apple answers
O7 with no. In that case Git remains the way to share a library between Apple devices and Android.

---

## 15. Sources

Apple's forum could not be opened by our tools (it blocks automated readers). Forum statements come from search
excerpts and from the MistKit research note, which quotes the threads.

[ws-setup]: https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/SettingUpWebServices.html
[ws-err]: https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/ErrorCodes.html
[adp]: https://support.apple.com/guide/security/advanced-data-protection-for-icloud-sec973254c5f/web
[dpla]: https://developer.apple.com/support/downloads/terms/apple-developer-program/Apple-Developer-Program-License-Agreement-English.pdf
[authtab]: https://developer.chrome.com/docs/android/custom-tabs/guide-auth-tab
[cctclient]: https://developer.android.com/reference/androidx/browser/customtabs/CustomTabsClient
[arg]: https://developer.apple.com/app-store/review/guidelines/#accurate-metadata
[playq]: https://support.google.com/googleplay/android-developer/answer/17492799
[mk486]: https://github.com/brightdigit/MistKit/issues/486
[jst1815]: https://github.com/crmitchelmore/justspeaktoit/issues/1815
[state]: https://developer.apple.com/forums/thread/74283
[jstdoc]: https://github.com/crmitchelmore/justspeaktoit/blob/main/Docs/windows-cloudkit-sync.md
[sw359]: https://github.com/hivepaas/shellwing/pull/359
[sw365]: https://github.com/hivepaas/shellwing/pull/365
[sw369]: https://github.com/hivepaas/shellwing/pull/369
[swdoc]: https://github.com/hivepaas/shellwing/blob/main/docs/design/sync.md
[gains]: https://gainsbook.app/notes/cloudkit-mcp
[capck]: https://github.com/nkalupahana/capacitor-cloudkit
[wdk16]: https://github.com/tetherto/wdk-backup-cloud/pull/16

Apple, documented:

- [Composing Web Service Requests][ws-setup], [Error Codes][ws-err], and in the same book:
  [records/modify](https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/ModifyRecords.html),
  [records/lookup](https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/LookupRecords.html),
  [changes/zone](https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/FetchingRecordZoneChanges(changeszone).html),
  [users/caller](https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/FetchCurrentUserIdentity.html),
  [Types and Dictionaries](https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/Types.html),
  [Data Size Limits](https://developer.apple.com/library/archive/documentation/DataManagement/Conceptual/CloudKitWebServicesReference/PropertyMetrics.html)
- [Advanced Data Protection for iCloud][adp], [Manage web access to your iCloud data](https://support.apple.com/en-us/102630)
- [Apple Developer Program License Agreement][dpla], [App Review Guidelines][arg]

Google, documented: [Auth Tab][authtab], [CustomTabsClient][cctclient], [Play Console technical quality requirements][playq].

Developers' reports: [MistKit #486][mk486] and its
[research note](https://github.com/brightdigit/MistKit/blob/main/.claude/docs/research/adp-web-auth-signin.md);
shellwing [#359][sw359], [#365][sw365], [#369][sw369], [design][swdoc]; justspeaktoit [#1815][jst1815],
[notes][jstdoc]; [Gainsbook][gains]; [capacitor-cloudkit][capck]; [wdk-backup-cloud #16][wdk16]; Apple forum threads
[723945](https://developer.apple.com/forums/thread/723945), [856561](https://developer.apple.com/forums/thread/856561),
[841292](https://developer.apple.com/forums/thread/841292), [850775](https://developer.apple.com/forums/thread/850775),
[850824](https://developer.apple.com/forums/thread/850824).
