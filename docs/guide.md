# Using Snippets

The full guide. For an overview and downloads, see the [README](../README.md); for scripts and
agents, see [the command line](cli.md).

- [At a glance](#at-a-glance)
- [First steps](#first-steps)
- [Find and organize your information](#find-and-organize-your-information)
- [A shortcut away on Mac](#a-shortcut-away-on-mac)
- [Passwords, tokens, and private notes](#passwords-tokens-and-private-notes)
- [Sync](#sync)
- [Android](#android)
- [Clipboard history on Mac](#clipboard-history-on-mac)
- [Reusable text with live placeholders](#reusable-text-with-live-placeholders)
- [iPad workspace and iPhone companion](#ipad-workspace-and-iphone-companion)
- [Import, share, and take your data with you](#import-share-and-take-your-data-with-you)
- [Privacy you can inspect](#privacy-you-can-inspect)
- [Keyboard shortcuts](#keyboard-shortcuts)

## At a glance

| Capability | Mac | iPad / iPhone | Android |
|---|---|---|---|
| Local library, editing, search, tags, and pins | Yes | Yes | Yes |
| Use information in another app | Global expansion and paste picker | Copy and system sharing | Copy, sharing, and **Insert Snippet** text action |
| Secure bodies with authenticated access | Vault, protected editor, Secure Paste | Vault, protected editor, expiring secure copy | Vault, protected editor, expiring secure copy |
| Date, time, and clipboard placeholders | Yes | Yes, resolved on copy | Yes, resolved on copy |
| Encrypted iCloud sync | Opt-in | Opt-in | Opt-in; linked with a code from an Apple device |
| Sync through your own Git repository (GitHub, GitLab, Gitea, GitVerse), encrypted or as plain-text Markdown | Opt-in; HTTPS token or SSH with your ssh-agent | Opt-in; HTTPS token or SSH with a per-device key | Opt-in; HTTPS token or SSH with a per-device key |
| Encrypted clipboard history | Opt-in | — | — |
| JSON / Raycast import and encrypted library backups | Yes | Yes | Yes |
| CLI for scripts and agents | Bundled | — | — |
| Snippets Cloud sync | Internal opt-in build | Internal opt-in build | Internal opt-in build |

The sections below describe the Apple apps unless they name another platform.

## First steps

1. Create an entry, paste in a useful link, and set its keyword to `meet`.
2. On Mac, enable Snippets in **System Settings → Privacy & Security → Accessibility**
   using the app's permission banner, then click **Refresh**. Type `\meet` in a supported
   text field to insert the link. On iPad, select and copy an entry; on iPhone or Android, tap its row.
3. For a password or API token, enable **Secure** in the editor. On Mac, use `⌘\`
   to choose and authenticate a secure insertion. On a phone or tablet, authenticate to copy.

Accessibility permission is needed for cross-app insertion on Mac; library management
works without it. Some macOS configurations also require Input Monitoring. The Mac app
starts with an example entry. iPhone, iPad and Android start empty, ready for your own
entries, an import, or your existing cloud library.

## Find and organize your information

- **Search beyond the title.** The Apple library searches names, keywords, ordinary
  content, and tags. Names, keywords, and tags support fuzzy subsequences: `prjal`
  can find **Project Alpha**. Body search uses contiguous text matching.
- **Combine tags.** Select several tags to find entries matching all of them. Tag
  matching ignores case and diacritics; tag counts help you explore the library.
- **Keep essentials close.** Pin frequently used entries, and enable or disable a
  keyword without deleting the saved information.
- **Capture from where you work.** Create an entry from the clipboard. On Mac, the
  system **Services** menu can also turn selected text into a new snippet.
- **Edit with help.** Get keyword suggestions from the name or first line, warnings
  about duplicate or conflicting triggers, and previews of resolved placeholders.
- **Manage the whole library.** Create, edit, duplicate ordinary entries, delete,
  import, and export. Undo and redo ordinary library changes; iPhone also offers an
  inline Undo after deleting an ordinary entry.
- **Search settings too.** Find sync, vault, backup, diagnostics, and integration
  controls through a dedicated settings search.

Secure entries remain discoverable through their name, keyword, and tags while locked.
Their bodies never enter library search, even while a secure editor is unlocked.

## A shortcut away on Mac

### Insert without switching apps

<p align="center">
  <img src="images/keyword.png" width="100%" alt="Before and after Mac inline insertion: type backslash me, choose Meeting room in the native suggestion panel, then press Return to replace the keyword with the saved meeting link">
</p>

*The native suggestion view in an illustrative message; all content is fictional.*

Type `\` followed by a keyword to bring up suggestions next to the caret. An
unambiguous exact match expands automatically. For other matches, use `↑` / `↓`,
`Ctrl+N` / `Ctrl+P`, `Tab`, or `Return` to choose.

The suggestion panel supports fuzzy name and keyword matching, matched-letter
highlighting, pinned entries, optional usage-based ranking, and memory of what you
usually select for a prefix. That learning stays on this Mac and can be reset in Settings.

Ordinary insertion uses Accessibility replacement where supported. Clipboard-based
fallbacks restore the previous clipboard without overwriting something you copied in
the meantime. Browser compatibility includes Chrome, Chromium, Edge, Brave, Opera,
Vivaldi, and Arc; additional Chromium/Electron apps can be configured by bundle ID.
Automatic expansion pauses during Secure Keyboard Entry.

### Search and paste with one global shortcut

Press **`⌘\`** to open the library picker from another app. Search, then press Return
or `⌘1` through `⌘9` to select a result. With a supported field focused, Snippets
returns to that original field to insert the entry. Without one, it can copy an ordinary
entry and show a confirmation. Secure entries require an insertion destination and
authentication; the Mac picker does not copy their bodies to the clipboard.

Press **`⌥⌘\`** to show or hide the main library. The Mac app also offers a menu bar
item, launch at login, configurable quit-or-hide behavior, a collapsible sidebar,
keyboard-driven search overlay, and Sparkle updates in supported release builds.
Settings lets you adjust global shortcuts, match highlighting, usage ranking,
selection memory, and browser compatibility without rebuilding the app.

## Passwords, tokens, and private notes

Turn on **Secure** for an entry to move its body from the ordinary JSON library into
an AES-GCM encrypted vault. Use it for passwords, API tokens, credentials, or any
text you want to disclose deliberately. **Sensitive information belongs in the body of an
entry marked Secure**; ordinary entries and secure metadata remain readable in local storage.

| Protection | Behavior |
|---|---|
| Authenticated access | Reveal or edit through a device-owner-authenticated vault session. Secure Paste, iOS secure copy, and CLI reveal use one-use authentication. |
| Searchable while locked | Names, keywords, and tags remain visible locally; the encrypted body stays hidden. |
| Deliberate use | Secure entries never auto-expand and are excluded from ordinary exports, share links, and duplication. |
| Automatic locking | Five minutes without secure-content use, with a thirty-minute maximum session. Mac sleep, screen/session lock, screensaver start, and iOS backgrounding lock the vault immediately. |
| Recovery | An optional recovery key can restore the vault key if it is lost from Keychain. A password-protected full backup can include secure records. |

**Settings → Secure Snippets** shows vault and key-storage status, lets you lock the
vault immediately, and provides recovery-key setup and restoration.

**On Mac**, Secure Paste inserts into supported text and password fields without placing
the secure body on the clipboard. The destination is captured and revalidated before
insertion. Secure editor text uses capture-protected rendering and becomes visible only
while the pointer is over the active editor. Ambient copy, drag, Services, sharing,
Find, speech, Quick Look, text checking, and Writing Tools disclosure routes are disabled.

**On iPhone and iPad**, explicit secure copy authenticates on every use, stays local to
the device, and expires after **60 seconds**. Protected editors hide the body during
screen capture or when protected rendering is unavailable. Secure body text is excluded
from the accessibility tree, including after visual reveal; ordinary text and metadata
retain normal accessibility. This deliberately limits VoiceOver access to secure bodies.

<details>
<summary>Secure Paste compatibility and protection boundaries</summary>

Password fields use supported Accessibility replacement; capable browser fields use
range replacement with bounded readback. Other supported surfaces use a single
Unicode-bearing keyboard event addressed to the captured process. That direct-input
fallback rejects control characters such as Return, newline, and Tab, makes no retry,
and reports delivery as unconfirmed because macOS supplies no acknowledgement.
Multiline support therefore depends on the target and insertion route.

Secure Event Input can suppress third-party global shortcuts in password fields. The
frontmost app's Services menu provides **Secure Paste** and **Open Snippets** fallbacks.
Switching away from Snippets on Mac does not itself lock the vault, because secure
insertion happens while another app is active.

Protected rendering reduces accidental capture and shoulder-surfing exposure. It
cannot stop a physical camera or privileged software from observing disclosed content.
After insertion, copy, or an approved CLI reveal, the receiving app or process has the
plaintext. See the [input compatibility guide](text-input-detection.md),
[capture verification guide](secure-capture-manual-verification.md), and
[iOS accessibility boundary](ios-secure-accessibility-protection.md).

</details>

## Sync

Sync is optional and off until you choose it: your iCloud account, or
[a Git repository you own](git-sync.md). On Mac, iCloud sync needs macOS 15; Git works on macOS 14 too.

### iCloud

Enable **iCloud sync** independently on each installation. Local use needs no sync
account, and with sync off the app does not create a CloudKit transport or sync base.

- **Encrypted before upload.** Names, keywords, tags, and bodies are encrypted on-device
  before reaching the private CloudKit database. The wire key is shared through iCloud
  Keychain; secure bodies retain their separate vault encryption.
- **Works through offline edits.** Changes are reconciled when devices reconnect.
  Field-aware three-way merging preserves independent edits. Concurrent body edits
  retain the other version as a disabled conflict copy.
- **Checks before destructive changes.** Suspiciously large remote deletion batches
  require review. A changed iCloud account, environment, or remote zone also stops sync
  for explicit recovery instead of silently mixing libraries.
- **Updates automatically.** Startup, foreground and CloudKit push events trigger sync. While the app is
  open, a light check every five minutes finds changes whose push was missed. Use **Sync Now** or pull to refresh on iPhone
  whenever you want to request a round.
- **Keeps device history separate.** Clipboard history, usage rankings, and learned
  prefix choices are not synced with the library.

Local persistence uses coordinated writes and merge protection for concurrent Mac app
and CLI changes. An unreadable library is quarantined for recovery rather than treated
as an empty library that should erase other devices. See [sync design and safety](cloud-sync.md).

## Android

<p align="center">
  <img src="images/android-library-dark.png" width="36%" alt="Snippets on Android in dark mode, with search, pinned entries, tags and a secure snippet">
</p>

Download the signed APK from the
[Snippets for Android releases](https://github.com/wowlocal/snippets/releases?q=%22Snippets+for+Android%22&expanded=true)
and allow your browser to install apps. It needs Android 9 or later and runs on phones and
tablets. The source is in [`snippets-android/`](../snippets-android/README.md), in Kotlin and Compose.

It has the library, the editor, secure snippets, encrypted backups, and the **Insert
Snippet** text action, which replaces selected text in a compatible app or copies when the
selection is read-only. It syncs with an existing iCloud library or through your own Git
repository. There is no system-wide keyword expansion, custom keyboard or Accessibility service.

### Link an iCloud library

Sign in on Apple's web page on the phone. Then open the sync settings of a Mac, iPhone or iPad that
already syncs, choose **Add an Android Phone…**, and scan or type its one-time code. The Mac needs
Snippets 1.4.9 or later; an iPhone or iPad needs 1.3.126 or later. If the button is missing,
update the app or use another device. Accounts with
Advanced Data Protection cannot be used: Apple closes them to web access. iCloud sync on
Android is new, so export a backup before you link a library you depend on.

## Clipboard history on Mac

<p align="center">
  <img src="images/macos-clipboard-history.png" width="680" alt="Native Mac clipboard history picker with recent links, contact details, and notes, a full-text preview, numbered keyboard shortcuts, and Actions and Paste controls">
</p>

*The native history picker with fictional demo content: find a recent copy, preview
its full text, then paste it or turn it into a saved snippet.*

Enable **Settings → Clipboard History**, then press **`⌘⇧V`** to find text or links you
copied earlier. Recording is off by default; until enabled, it neither monitors the
clipboard nor registers that shortcut.

| In the history picker | Action |
|---|---|
| Type to search | Search copied text with a full, literal preview. |
| `Return` | Paste into the original supported field, or copy if no destination is available. Settings can make Copy the default. |
| `⌘Return` | Copy the selected entry. |
| `⌘1` … `⌘9` | Use one of the first nine results with the current primary action. |
| `⌘N` | Turn the selected item into a snippet draft. |
| `⌘Delete` | Delete an entry. |
| `⌘K` | Open the actions menu. |

History preserves whitespace and literal `{placeholder}` text. Pasting a history item
leaves it as the current clipboard. Temporary snippet insertions and clipboard restores
do not create history entries.

The history file is encrypted with a device-local key and excluded from sync, snippet
exports, and backups. It retains up to **7 days, 1,000 entries, and 32 MiB of text**
while enabled, with a **256 KiB** per-entry limit. Images and files are not captured.
You can exclude apps, stop recording while keeping existing history, or clear it even
when recording is off. Sensitive clipboard markers and default password-manager
exclusions reduce capture of secrets; unmarked secrets cannot be identified reliably.
See [clipboard history](clipboard-history.md) for the full behavior.

## Reusable text with live placeholders

On Mac, iPhone, and iPad, dates, times, and clipboard contents are resolved when you
copy or insert an entry. For example, save this as a recurring handoff note:

```text
Update for {date:yyyy-MM-dd}

Reference: {clipboard}
Next check: {date format="EEEE, MMMM d" offset=+1d}
```

| Placeholder | Result |
|---|---|
| `{clipboard}` | Current clipboard text |
| `{date}` / `{time}` / `{datetime}` | Current date, time, or both, using localized formatting |
| `{date:yyyy-MM-dd}` | Date using a compact custom pattern |
| `{date format="EEEE, MMMM d"}` | Date using an explicit quoted pattern |
| `{date locale="fr-FR"}` | Localized date in a selected locale |
| `{date offset=+1d}` | Tomorrow's date |
| `{datetime offset="+1d -2h"}` | Date and time shifted by multiple terms |

Offset units are `m` (minutes), `h` (hours), `d` (days), `M` (months), and `y` (years).
Quote offsets containing multiple terms. Choose either `format` or `locale` for a
single placeholder; an offset can accompany either. Supported Raycast date syntax is
accepted or converted during import. Unknown or unsupported placeholders remain literal.

The Mac editor offers placeholder completion after `{`. Ordinary entries have a
rendered preview; secure bodies are kept out of ordinary preview surfaces.

<p align="center">
  <img src="images/ipad-landscape-placeholders-dark.png" width="100%" alt="Native iPad landscape editor showing meeting notes with date placeholders and a resolved preview underneath">
</p>

*On iPad, the editor shows the saved template and its resolved preview together.*

## iPad workspace and iPhone companion

**iPad is the larger workspace away from your Mac.** Keep the library and editor side
by side, collapse the sidebar, and use a hardware keyboard to search, select, copy,
create, edit, move between fields, import/export, and undo/redo. `⌘K` opens the shortcut
reference; hold Option to see the full list. Edit reusable text with a resolved
placeholder preview, or authenticate to work with a secure entry.

<details>
<summary>See the iPad keyboard shortcut reference</summary>

<img src="images/ipad-landscape-shortcuts-dark.png" width="100%" alt="Native iPad landscape app with its keyboard shortcut reference open over the library and editor">

</details>

**iPhone is your pocket companion.** Tap a row to copy, swipe right to edit, swipe left
to pin or delete, and long-press for more actions. Search, multi-tag filters, and a
pinned section make quick retrieval easy. The editor separates **Content** and
**Details**, with a mode control that follows the keyboard, live keyword help, tags,
secure conversion, and an expandable placeholder preview.

<p align="center">
  <img src="images/iphone-library-dark.png" width="36%" alt="Native iPhone companion in dark mode, with saved meeting links, contact details, travel notes, search, and tag filters">
  <img src="images/iphone-editor-dark.png" width="36%" alt="Native iPhone editor in dark mode, showing meeting notes with a date placeholder and its expanded resolved preview">
</p>

*Browse your saved information, then edit reusable text with a live placeholder preview.*

Both use native UIKit, document import, system sharing for ordinary entries, encrypted
backups, and reviewed incoming links. Cross-app use on iPad and iPhone is explicit
copy and paste; system-wide `\keyword` expansion is a Mac feature.

## Import, share, and take your data with you

| Format or action | What it includes |
|---|---|
| Native JSON import | Raw arrays (`[...]`) or wrapped libraries (`{"snippets": [...]}`). |
| Raycast import | Snippet exports and supported date placeholders, with a choice to keep or remove leading `!` keywords. |
| **Export for Sharing** | Ordinary entries only, as portable JSON. |
| **Encrypted Backup** | Password-protected full library, including secure records; restore through import. |
| `snippets://share?...` | A link carrying one ordinary entry, reviewed before import. |
| `snippets://new?...` | A hand-writable link for creating a new entry from another workflow. |

Native imports merge by ID first, then by case-insensitive keyword, so importing the
same records again updates them instead of multiplying rows. Shared links show a
preview and confirmation. iPhone and iPad keep incoming link entries disabled until
you review and enable them. Share links carry readable content, so secure entries
cannot be shared this way.

Creation links accept optional `name`, `keyword`, `content`, and comma-separated `tags`.
Percent-encode values when building them in Shortcuts, Alfred, scripts, or other tools:

```text
snippets://new?name=Team%20dashboard&keyword=dashboard&content=https%3A%2F%2Fexample.com%2Fdashboard&tags=work,links
```

A creation link adds a new entry after confirmation; it does not overwrite an existing
one by keyword. For secrets, use the app's Secure workflow rather than putting them in
a URL. Keep encrypted-backup passwords safe: they cannot be recovered.

## Privacy you can inspect

| Data | Storage and disclosure boundary |
|---|---|
| Ordinary Apple library | Readable local JSON; encrypted before cloud upload. |
| Secure entries | Encrypted bodies in the vault; names, keywords, and tags remain readable locally. |
| Mac clipboard history | Separately encrypted, device-local, excluded from library sync and backups. |
| Mac usage learning | Local ranking history; never synced or exported with snippets. |
| Shared JSON and links | Ordinary plaintext content, disclosed by an explicit export or share action. |
| Encrypted backups | Password-protected ordinary and secure library records. |
| Diagnostics | Bounded plaintext structured logs; bodies, names, tags, clipboard contents, IDs, paths, ciphertext, and keys are excluded. Sanitized secure keywords may be present. |

Mac and iOS settings can export one validated diagnostic JSONL file or delete retained
logs. Retention is bounded to **14 days, 64 files, and 24 MiB**, with rotation at 1 MiB
or 24 hours. See the [privacy policy](privacy-policy.md) and
[diagnostics contract](diagnostics.md).

<details>
<summary>Where the Apple apps keep their data</summary>

The Mac storage root is `~/Library/Application Support/SnippetsClone`. iOS uses
`Library/Application Support/SnippetsClone` inside its app container.

```text
SnippetsClone/
├── snippets.json          # ordinary entries
├── Vault/vault.json       # secure metadata and encrypted bodies
├── Sync/                  # checkpoints, journal, merge state, and tombstones
├── ClipboardHistory/      # encrypted Mac clipboard history
├── Usage/usage.json       # Mac-only usage learning
├── Diagnostics/Logs/      # bounded structured logs
└── Backups/               # local safety snapshots
```

</details>

## Keyboard shortcuts

### Mac global actions

| Shortcut | Action |
|---|---|
| `\keyword` | Expand an ordinary entry in a supported text field |
| `⌘\` | Search the paste picker; authenticate for secure entries |
| `⌥⌘\` | Show or hide Snippets |
| `⌘⇧V` | Open clipboard history when enabled |

<details>
<summary>Mac library and iPad keyboard reference</summary>

These shortcuts act in the appropriate library or editor context. The in-app panel
shows essentials first; hold Option for the full reference.

| Shortcut | Mac | iPad |
|---|---|---|
| `Return` | Copy selected ordinary entry | Copy selected entry; authenticate if secure |
| `⌘Return` | Paste into the previously active app | — |
| `⌘F` | Search | Search |
| `⌘B` | Toggle sidebar | Toggle sidebar |
| `⌘K` | Toggle shortcut panel | Toggle shortcut panel |
| `⌘N` / `⇧⌘N` | New / new from clipboard | New / new from clipboard |
| `⌘E` | Edit selected entry | Edit selected entry |
| `⌘D` | Duplicate ordinary entry | — |
| `⌘/` / `⌘.` | Enable-disable / pin-unpin | — |
| `⌘Delete` | Delete selected entry | Delete selected entry |
| `⇧⌘C` | Copy share link | — |
| `⇧⌘I` / `⇧⌘E` | Import / export for sharing | Import / export for sharing |
| `⌘Z` / `⇧⌘Z` | Undo / redo | Undo / redo |
| `Ctrl+N` / `Ctrl+P` | Next / previous entry | Next / previous entry |
| `Tab` / `Shift+Tab` | Move between controls | Next / previous editor field |

</details>
