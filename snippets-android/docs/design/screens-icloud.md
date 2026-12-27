# Screens: iCloud sync

Covers the iCloud provider on Android and the matching screen on Mac, iPhone and iPad. Behaviour, formats and codes: `../spec/05-icloud.md` (cited as S§n). Components: `components.md` (C§n). Nothing here comes from the iOS app, so every Android string is new; the *(Android)* mark is left out.

Design (D45–D48): one screen with two states (set-up steps, connected summary), like Git. Apple’s own page does the sign-in. Keys come from an Apple device through one typed code. What iCloud cannot do on Android is said before the user signs in, not after it fails.

---

## 1. Availability

| Build | Behaviour |
|---|---|
| No Apple API token in the build | Nothing in this file exists in the UI: no chooser option, no settings-search entry, no route (`settings/sync/icloud` falls back to `settings/sync`) |
| Token present | Everything below. The provider chooser (`settings/sync/provider`) is used whenever the build offers more than one provider, so also in standard builds |

Routes:

```
settings/sync/icloud                 screen               ICLOUD
├─ icloud/link-code                  full-screen dialog   ICLOUD-LINK-CODE
├─ dialog/icloud-move-vault          dialog               ICLOUD-MOVE-VAULT
└─ dialog/icloud-unlink              dialog               ICLOUD-UNLINK
snippets://icloud-link?code=…        entry point → settings/sync/icloud, then icloud/link-code prefilled
```

Apple’s sign-in page is a system surface (an Auth Tab), not a route.

---

## 2. Provider chooser

New first option in SHEET-PROVIDER (`screens-settings-data.md` §3.1):

| Option | Supporting text | Tap |
|---|---|---|
| `iCloud…` | `The library on your Mac, iPhone or iPad` / when linked: `Linked` / when signed out: `Sign in again` | Not linked or current: `settings/sync/icloud`. Linked and not current: `dialog/switch` |

Order: `iCloud…`, `Git Repository…`, `Snippets Cloud…` (Cloud builds). No option is preselected. The provider name in sentences is `iCloud`. Tag: `provider.option.icloud`.

---

## 3. ICLOUD — `settings/sync/icloud`

Title `iCloud`. Not linked:

```
┌──────────────────────────────────────────────┐
│ [←]  iCloud                                  │
│ Use the library that Snippets keeps in       │  icloud.intro (bodyMedium)
│ iCloud on your Mac, iPhone or iPad.          │
│                                              │
│ Before you start                             │  section header
│ [devices] You need an Apple device with      │  icloud.need.device
│   Snippets, and iCloud sync turned on there. │
│ [key] You sign in on Apple’s page. Snippets  │  icloud.need.sign-in
│   never sees your password. Apple asks you   │
│   to sign in again from time to time, at     │
│   least every two weeks.                     │
│ [warning] It does not work with Advanced     │  icloud.need.adp
│   Data Protection. Use a Git repository      │
│   instead.                                   │
│ ┌──────────────────────────────────────────┐ │
│ │          Sign In with Apple…             │ │  icloud.sign-in
│ └──────────────────────────────────────────┘ │
│ Use Another Apple Account                    │  icloud.other-account (plain row), signed in only
│ Use a Git Repository Instead                 │  icloud.use-git (plain row)
│ (status area)                                │  icloud.status, progress.step.<n>, icloud.error.<code>
└──────────────────────────────────────────────┘
```

- The button carries no Apple logo and is not styled as "Sign in with Apple", which is a different product with its own rules. The browser page shows the app’s name.
- While a step runs, back and Up are disabled and the step is announced (C§13), except while the browser is open.

- `Use Another Apple Account` is there whenever the phone is signed in but not linked: the account the browser went on with may be the wrong one. The page then opens without the browser’s remembered sign-in, where the browser can do that.

Steps shown in the status area while they run, and when one has failed. Once all are done the list goes; the page then says that the phone is linked:

| # | Step label (the running form ends with `…`) | When |
|---|---|---|
| 1 | `Signing in` | from the tap until the browser returns |
| 2 | `Looking for your library` | after sign-in |
| 3 | `Checking the link code` | after §5 |
| 4 | `Reading your library` | after the code opened |
| 5 | `Saving the keys on this device` | last |

After step 5 `dialog/switch` opens (`screens-settings-data.md` §5): `Start Syncing with iCloud?` / `The 12 snippets on this device will be merged with iCloud, and sync will turn on.` Declining leaves the phone linked with the line `Not syncing with iCloud yet: tap Switch and Sync.`

Process death: before the code was entered, the screen returns to `Sign In with Apple…` or, with a stored sign-in, to step 2. A typed code is never saved.

---

## 4. Coming back without a sign-in

Apple’s page returns to Snippets only when the sign-in worked. With Advanced Data Protection, or with web access switched off, the browser stays on an error page and the user closes it. The app cannot tell these cases from a changed mind, so it shows one card and no error tone:

`icloud.error.sign_in_incomplete`, severity `warning`:

| Part | Text |
|---|---|
| Title | `Sign-In Not Finished` |
| Message | `Apple’s page didn’t send you back to Snippets. If you closed it, try again. If Apple showed an error, one of these may be the reason:` |
| List | `Advanced Data Protection is on. Apple then keeps iCloud data to Apple devices, and Snippets can’t reach it from Android.` |
| | `“Access iCloud Data on the Web” is off. You can turn it on in iCloud settings on your Apple device.` |
| | `Your work or school manages this Apple Account and blocks it.` |
| Actions | `Try Again` · `Use a Git Repository Instead` |

The first line must not suggest that switching web access on helps with Advanced Data Protection (S§6.1). The app never tells anyone to turn Advanced Data Protection off.

---

## 5. ICLOUD-LINK-CODE — `icloud/link-code`

Full-screen dialog. Opens after step 2 when the library exists. `FLAG_SECURE` while the field has input.

```
┌──────────────────────────────────────────────┐
│ [X]  Link This Device                        │
│ On your Mac, iPhone or iPad, open Snippets   │  bodyLarge
│ and go to Settings › Sync › Add an Android   │
│ Phone. Scan the QR code it shows. It works   │
│ for 10 minutes.                              │
│ ┌──────────────────────────────────────────┐ │
│ │            [qr] Scan QR Code             │ │  icloud.link-code.scan
│ └──────────────────────────────────────────┘ │
│ Or type the link code                        │
│ ┌──────────────────────────────────────────┐ │
│ │ 3HVN-T7QC-9KXA-M2PD-W6RF-8   [scan][paste]│ │  icloud.link-code.field (C§11.4 code field), .field.scan
│ └──────────────────────────────────────────┘ │
│ 22 of 27 characters                          │  icloud.link-code.field.counter
│ ┌──────────────────────────────────────────┐ │
│ │                   Link                   │ │  icloud.link-code.submit
│ └──────────────────────────────────────────┘ │
└──────────────────────────────────────────────┘
```

| Element | Behaviour |
|---|---|
| Field | As the Git recovery code: upper-cased and grouped as typed, no learning, accepts lower case, spaces and stray hyphens |
| Scan icon in the field | `qr_code_scanner` in `primary`, 48 dp, `Scan QR Code`, before Paste. Always there: empty, while typing, with an error. Off only while a code is checked |
| `Scan QR Code` | The same, as a full-width button. Filled while the field is empty, tonal once it has input, because `Link` is the filled one then (C§18). *Provisional*: it stays only if the page is clear with both (pictures: `LinkCodePicturesTest`) |
| A scan | Opens Google’s scanner (D44). The code of an Apple device fills the field **and is submitted**: the user asked for it here. Anything else is a field error and links nothing. Cancelled: back, silent. The page can be used while the scanner is open, so one that never answers blocks nothing; what was typed stays, also when the activity is made again. The code is in memory only |
| Build without a scanner | No icon and no button. Text `… It shows a code that works for 10 minutes.`, caption `Link code`, and under the field `You can also scan the QR code there with your camera app.` |
| Link from another app | `snippets://icloud-link?code=…`, for example from the camera app, fills the field. It never submits by itself. The scanner’s reader (`ICloudLinkAddress`) reads it too: one whole code with a right check symbol and nothing else, or it is a plain launch. Any app or page can open that link, but in the user’s own account a stranger’s code opens nothing. It is dropped while Apple’s page is open (S§3.4). |
| `Link` | Enabled when the field is not empty; spinner while it runs |
| `X`, back | Closes; status line `Not linked. You are still signed in to iCloud.` |

Field errors (text kept, haptic `Reject`):

| Case | Text |
|---|---|
| Typo (length, alphabet, check symbol) | `That is not a valid link code. Check it for typos.` |
| Another code | `That code doesn’t match the one your Apple device is showing.` |
| No link file | `No link is waiting in the iCloud you signed in to here. Choose Add an Android Phone on your Apple device, then enter the new code. If that device uses another Apple Account, sign in with that one.` + `Use Another Apple Account` (`icloud.link-code.other-account`; not on a linked phone) |
| Too old | `That code has expired. Create a new one on your Apple device.` |
| Newer format | `Update Snippets on this device to use this code.` |
| Scanned something else, or a damaged code | `That isn’t the QR code of a link code. Scan the one your Apple device shows under Add an Android Phone.` |
| Scanner still being downloaded | `The scanner is still being downloaded. Try again in a minute, or type the code.` |
| Scanner not usable, for example without Play services | `The scanner can’t be used right now. Type the code instead.` |
| Written under another account | `Your Apple device uses a different Apple Account than the one you signed in with here.` + the same button |

A link opened while the phone is not signed in keeps the code in memory for ten minutes and starts at §3 with the line `Sign in first. Your code is ready.`

---

## 6. Decisions

| Situation | Presentation | Title | Message | Buttons |
|---|---|---|---|---|
| Secure snippets on this phone were never synced and use their own key (ICLOUD-MOVE-VAULT) | `dialog/icloud-move-vault` | `Move Secure Snippets to iCloud?` | `This device has %d secure snippet(s) of its own. Snippets will protect them with the key your Apple devices use, so they can open them too.` | `Cancel` · `Move and Link`, then `BiometricPrompt` `Move your secure snippets` |
| Same, but they were synced with another provider | problem card `different_vault` (§8) | | | |
| The phone has secure snippets, the Apple device has none | problem card `vault_setup_required` (§8) | | | |

`Cancel` ends with `Not linked. Nothing on this device was changed.`

---

## 7. Linked

```
│ Linked with your Apple devices.              │  icloud.summary, .state (rowName)
│ On. Last synced at 9:04 PM.                  │  .sync (bodyMedium)
│                                              │
│ Sync Now                                     │  icloud.sync-now (the one coloured row)
│                                              │  24 dp
│ Sign In Again…                               │  icloud.sign-in-again
│ Link Again with a New Code…                  │  icloud.relink
│ Unlink This Device…                          │  icloud.unlink (destructive)
│                                              │
│ Secure snippets are ready on this device.    │  .vault, bodySmall
│ Snippets checks iCloud when you open it and  │  footer, bodySmall
│ every minute while it is open.               │
```

| Row | Behaviour |
|---|---|
| `Sign In Again…` | Always shown. When Apple has ended the sign-in the card `sign_in_required` stands in the place of the `.sync` line, without a button of its own, and `Sign In Again…` moves under it as the filled button; `Sync Now` is then a plain row. So the warning is said once and has one button. Another Apple Account is refused (`other_account`) |
| `Link Again with a New Code…` | §5. Needed when the keys changed or secure snippets were set up later |
| `.vault` line | `Secure snippets are ready on this device.` stands quietly at the end. What is missing stands under the state, in `onSurface`: `This device can’t open secure snippets from your Apple devices. If you have some there, link again with a new code.` The vault on this device is asked, not what was true when it was linked |
| Not the active provider | first row `Switch and Sync` instead of `Sync Now` |

ICLOUD-UNLINK — `dialog/icloud-unlink`:

| Part | Text |
|---|---|
| Title | `Unlink This Device?` |
| Message | `Sync stops, and this device forgets your iCloud sign-in and the key to your iCloud library. Your snippets stay on this device and in iCloud. To link again you need a new code from an Apple device.` |
| Buttons | `Cancel` · `Unlink` (destructive) |

Sync with iCloud is turned off first. If that is refused, nothing is unlinked (`still_syncing`). If the keys cannot be deleted then, the phone is not linked any more all the same and the card `unlink_failed` offers the rest; the next start does it too (S§9).

Afterwards: status line `Unlinked. Your snippets are still on this device.` Secure snippets stay; removing them is in Settings › Secure Snippets.

---

## 8. Problem cards and runtime codes

Set-up problems, tagged `icloud.error.<code>`:

| Code | Title | Message | Actions |
|---|---|---|---|
| `sign_in_incomplete` | §4 | | |
| `no_browser` | `You Need a Current Chrome` | `Apple’s sign-in must come back to Snippets and to no other app. Chrome 137 or later can do that, and so can other browsers that support Auth Tab. No browser on this device does. Install or update Chrome, then try again.` | `Get or Update Chrome` (its page in the store), `Use a Git Repository Instead` |
| `library_missing` | `No Snippets Library in This iCloud` | `Snippets found no library in this Apple Account. On your Mac, iPhone or iPad, turn on iCloud sync in Snippets and let it finish, then try again. An Android phone can’t create the library.` | `Check Again` · `Use Another Apple Account` · `Use a Git Repository Instead` |
| `key_mismatch` | `The Keys Don’t Match` | `The code opened, but its key doesn’t open the snippets in iCloud. Let your Apple devices finish syncing, then create a new code. Nothing was changed.` | `Enter a New Code` |
| `different_vault` | `Secure Snippets Use a Different Key` | `This device has %d secure snippet(s) that also sync with %s. Export an encrypted backup, choose Remove Secure Snippets from This Device in Settings, link again, then import the backup.` | `Open Backup` |
| `vault_setup_required` | `Set Up Secure Snippets on Your Apple Device First` | `This device has %d secure snippet(s), but your Apple devices have no secure snippets yet. Make one there, then create a new link code.` | `Enter a New Code` |
| `save_failed` | `Couldn’t Save the Keys` | `This device could not save the keys, so it is not linked. Create a new code and try again.` | `Enter a New Code` |
| `still_syncing` | `Couldn’t Turn Sync Off` | `Sync with iCloud could not be stopped, so nothing was unlinked. Try again in a moment.` | `Try Again` |
| `unlink_failed` | `Couldn’t Finish Unlinking` | `This device could not delete your iCloud sign-in or the key to your iCloud library. Sync with iCloud is off, and your snippets are unchanged. Try again.` | `Try Again` (does not ask again) |
| `reset_required` | `Reset iCloud on This Device` (`warning`) | `This device still keeps something from an earlier link with iCloud and can’t use it. Reset iCloud here, then link again with a new code. Your snippets stay on this device and in iCloud.` | `Reset iCloud…` → ICLOUD-UNLINK |
| `offline` | `Couldn’t Reach iCloud` (`warning`) | `Check your connection, then try again.` | `Try Again` |
| `app_token` | `Update Snippets` | `This version of Snippets can no longer use iCloud. Update the app.` | — |

Runtime codes while iCloud is the active provider. The detail is embedded in the status sentence (`screens-settings-data.md` §4) and is the card’s message here:

| Code | Class | Title | Detail | Action |
|---|---|---|---|---|
| `icloud_sign_in_required` | authentication | `Sign In to iCloud Again` | `Apple ended your sign-in. Your changes are kept on this device until you sign in again` | `Sign In Again…` |
| `icloud_blocked` | authentication | `iCloud Refused Snippets` | `This Apple Account doesn’t let Snippets read iCloud from Android. Advanced Data Protection is the usual reason` | `Use a Git Repository Instead` |
| `icloud_key_changed` | attention | `Link This Device Again` | `Your Apple devices use a new key for this library. Nothing was uploaded with the old one` | `Link Again with a New Code…` |
| `icloud_vault_setup_required` | (when making a snippet secure) | `Couldn’t Set Up Secure Snippets` | `Secure snippets have to be set up on your Apple device first. Then link this device again` | `Open iCloud Settings` |
| `icloud_unmappable_record` | attention | `Update Snippets to Sync` | `iCloud holds a record this version doesn’t understand` | none |
| `icloud_app_token` | attention | `Update Snippets` | `This version of Snippets can no longer use iCloud` | none |
| `quota_exceeded` | attention | `iCloud Storage Is Full` | `Your iCloud storage is full` | `Sync Now` |
| `record_too_large` | attention | `One Snippet Is Too Large` | `One snippet is larger than iCloud accepts` | none |
| `icloud_zone_missing`, `icloud_record_removed` | halt `remote_data_reset` | Review | see below | `Check Again` |
| `icloud_other_account` | halt `account_changed` | not reachable by signing in (refused there) | | |

- **Waiting for the vault**: `Waiting: secure snippets were set up on another device. Link this device again to open them.`
- **Review for `remote_data_reset`**, instead of `Restore Cloud Library`: heading `The Library in iCloud Is Gone`; what happened `The library was removed from iCloud, or part of it was deleted there. Nothing on this device was deleted or uploaded.`; what this does `Restore it from the Apple device with the most complete library. Then choose Check Again here.`; primary `Check Again`. Android never offers `Restore from This Device` for iCloud.
- Signed out is not an emergency: the library row shows `Sign in to iCloud again` with `person_alert`; no notification, no dialog. Copying, editing and searching are unaffected.

---

## 9. Mac, iPhone and iPad: “Add an Android Phone”

One new row or button, shown only while iCloud is the selected provider and sync is on:

| Platform | Place | Control |
|---|---|---|
| iPhone, iPad | Settings › Sync, under the status row | row `Add an Android Phone…`, SF Symbol `plus.circle` |
| Mac | Settings › Sync, beside `Sync Now` | button `Add an Android Phone…` |

Sheet on both. States as in S§7.5:

```
┌──────────────────────────────────────────────┐      ┌──────────────────────────────────────────────┐
│ Add an Android Phone                 Cancel  │      │ Add an Android Phone                  Close  │
│                                              │      │ Enter this code in Snippets on the phone.    │
│ Snippets on Android can use this iCloud      │      │        ┌──────────────┐                      │
│ library, secure snippets included.           │      │        │   [ QR ]     │                      │
│                                              │      │        └──────────────┘                      │
│ 1. On the phone, open Settings › Sync ›      │      │   3HVN-T7QC-9KXA-M2PD-W6RF-8YTB-4ZC          │
│    iCloud and sign in with this Apple        │      │   [ Copy Code ]                              │
│    Account.                                  │      │ Expires in 9:41                              │
│ 2. Come back here and create a code.         │      │                                              │
│                                              │      │ Anyone who has this code and can open your   │
│ It doesn’t work with Advanced Data           │      │ iCloud account can read your library,        │
│ Protection.                                  │      │ secure snippets included. Don’t send it to   │
│                                              │      │ anyone.                                      │
│            [ Create Code… ]                  │      │ Waiting for the phone…                       │
└──────────────────────────────────────────────┘      └──────────────────────────────────────────────┘
```

| State | Title | Text | Controls |
|---|---|---|---|
| `explain` | `Add an Android Phone` | as drawn | `Create Code…` · `Cancel` |
| owner check | system prompt | `create a link code that opens your library on an Android phone` | cancelled: back, silent |
| `publish` | — | `Creating a code…` | `Cancel` |
| `show` | as drawn | countdown from 10:00 | `Copy Code` · `Close` |
| `linked` | `Phone Linked` | `The phone has your library’s keys. The code no longer works.` | `Done` |
| `expired` | `Code Expired` | `The phone didn’t use the code in time. Nothing was shared.` | `New Code…` · `Close` |
| `failed` | `Couldn’t Create a Code` | the reason, then `Nothing was shared.` | `Try Again` · `Close` |

Reasons that keep `Create Code…` disabled, shown in its place:

| Condition | Text |
|---|---|
| Sync has not finished once, or stopped | `Let iCloud sync finish on this device first.` |
| The vault is here but its key is not | `The key for your secure snippets hasn’t reached this device yet. Check that iCloud Keychain is on, or use a device that can open them.` |
| No vault | not a refusal; an extra line: `You have no secure snippets. If you add some later, link the phone again.` |
| macOS 14 | the control is absent: iCloud sync needs macOS 15 |

- `Close` and the countdown both withdraw the code. The sheet keeps the display awake while the code shows, and hides the code in the app switcher (iOS) and from screen recordings where the existing secret screens do.
- `Copy Code` follows the Git recovery code: concealed on the Mac, local-only and expiring on iOS.
- After `linked` there is no list of phones and no remote removal. One footer says so: `To stop a phone, choose Unlink This Device on it. If you lost it, change your Apple Account password.` It must not promise that a lost phone forgets the keys (S§9).
- App Review allows the name of another platform only for approved interactive functionality (S§10). If it is refused, the title is `Add a Phone`, and “Android phone” becomes “your other phone”. No robot, no Android colours in either case.
- Settings search: title `Add an Android Phone`, pane Sync, keywords `android`, `link`, `phone`, `code`.
- Accessibility identifiers: `androidLink.create`, `.code`, `.qr`, `.copy`, `.countdown`, `.close`, `.done`, `.retry`.

---

## 10. Accessibility and test tags

- The code is spelled out character by character, on Android as in C§9 and on Apple as in the Git recovery sheet. The countdown is announced at 5:00, 1:00 and at the end, not every second.
- The step list and `icloud.status` are polite live regions; cards are assertive when they appear.
- The three “Before you start” lines are one group each: icon hidden, text read whole.
- Coming back from the browser puts focus on the status area.

Tags: `icloud.screen`, `icloud.intro`, `icloud.need.device`, `.sign-in`, `.adp`, `icloud.sign-in`, `icloud.other-account`, `icloud.use-git`, `icloud.status`, `progress.step.<n>`, `icloud.error.<code>` (+ C§7.4 parts), `icloud.link-code` (root), `.scan`, `.field` (+ `.scan`, `.counter`, `.paste`), `.how`, `.source`, `.other-account`, `.submit`, `icloud.summary` (+ `.state`, `.sync`, `.vault`), `icloud.sync-now`, `icloud.switch`, `icloud.sign-in-again`, `icloud.relink`, `icloud.unlink`, `dialog.icloud-move-vault`, `dialog.icloud-unlink` (+ shared dialog tags), `provider.option.icloud`.

UI tests replace the browser with a fake that returns a callback address, returns nothing, or never returns, and CloudKit with the fake server of S§13 K2. No test opens Apple’s page.

---

## 11. Strings that change elsewhere

Applied in the same change as this file:

| File | Change |
|---|---|
| `DESIGN.md` | D20 and D21 amended; D45–D48; route map; `FLAG_SECURE` list; `link code` among the fixed terms; `cloud` icon |
| `screens-settings-data.md` | chooser rule and option, provider row, encryption line, search catalog, status sentences, changed-strings table |
| `screens-library-editor.md` | provider names; first-run line unchanged |
| `screens-secure.md` | the iCloud rows for a missing vault |
| `parity.md` | item 173 split |
| `open-questions.md` | questions 4 and 31–34 |
| `../PLAN.md`, `../ux-inventory.md`, `../spec/01…`, `../spec/02…`, `../../../docs/android/*` | the statements that iCloud is unavailable |

---

## 12. Not in the first version

- Creating an iCloud library from Android; restoring a removed one; replacing its keys.
- A list of linked phones on Apple devices.
- A notification when the sign-in ends.
- Any workaround for Advanced Data Protection.
