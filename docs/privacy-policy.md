# Snippets Privacy Policy

Last updated: December 27, 2026

Snippets is designed so the developer does not receive or read your snippet library.

## Data stored on your devices

Your snippet library, settings, secure vault, usage ranking, and diagnostics are stored
locally on your devices. Snippets does not include advertising, tracking, or third-party
analytics SDKs.

Secure snippet bodies are encrypted at rest. Their names, keywords, and tags remain
searchable on the device while the vault is locked. A secure body is revealed, copied,
or edited only after device-owner authentication.

On macOS, Snippets marks the secure editor as protected accessibility content, blocks
ambient text-export features, displays the body through a capture-protected system
layer, and reveals those protected pixels only while the pointer is over the editor.
This reduces accidental accessibility scraping, screen capture, and shoulder-surfing
exposure, but cannot prevent a physical camera from recording a body while it is visible
or protect against sufficiently privileged software. The vault auto-locks after five
minutes without secure-content use, no later than thirty minutes after authentication,
and immediately on system/session lock, sleep, screensaver start, or iOS backgrounding.

## Optional clipboard history on macOS

Clipboard history is off by default. The library may show a nonmodal invitation;
choosing **Not Now** dismisses it permanently. You can enable history later in Settings.
Before you enable it, the history feature does not read the clipboard or register its shortcut.

When enabled, history records new copied text and links, with a copy timestamp and a
local entry identifier. Contents are encrypted on disk using a separate, non-synchronizable
Keychain key. History is excluded from app sync, snippet exports, app backups, and diagnostics;
its storage directory is marked excluded from system backup. While recording is enabled,
retention is limited to seven days, 1,000 entries, and 32 MiB of text. Individual entries
larger than 256 KiB, images, and files are not recorded.

Snippets ignores clipboard contents marked sensitive, concealed, transient, or generated,
and skips its temporary insertion writes. These markers depend on the app that copied the
text; an unmarked password or other secret can still be captured. You can exclude apps in
Settings. App exclusions use the frontmost app at capture time and may miss a source if
you switch apps immediately after copying.

Turning history off stops new recording and releases its shortcut, retaining saved data.
Expired saved entries are pruned when history is enabled again. **Clear History** deletes
retained history whether recording is enabled or disabled. Saving an entry as a snippet
creates an ordinary library item subject to your snippet sync and export settings.

## Optional iCloud sync

iCloud sync is off by default. If you enable it, Snippets encrypts the library on your
device before storing records in your private CloudKit database. The synchronization key
is stored through iCloud Keychain. The developer does not operate a synchronization
server and cannot view the contents of your private CloudKit database. Apple's handling
of iCloud data is governed by Apple's privacy policy and your iCloud agreement.

The Android app can use the same iCloud library. You sign in on Apple's own web page;
Snippets does not see your Apple Account password. The session token Apple returns is
stored on the phone and sent only to Apple's iCloud service. The phone cannot read iCloud
Keychain, so an iPhone, iPad or Mac that already syncs has to hand over the library key
and, if you use secure snippets, the key of your secure vault. After you confirm it is
you, that device puts the keys, encrypted, into your private CloudKit database and shows a
one-time code that opens them. The phone removes them after use, and the Apple device
removes them after ten minutes or when you close the window. If it cannot reach iCloud
then, it tries again later; the phone refuses keys older than ten minutes. The code is not
stored, not included in diagnostics and not sent to the developer.

The Android app can scan that code with Google's code scanner, which is part of Google Play
services. The picture and the code are processed on the phone and are not sent to Google.
Google does receive usage and diagnostic data about the scanner: the phone's manufacturer,
model and Android version, the app's name and version, identifiers of the installation or
device, and figures such as duration, sizes and error codes. Nothing of this happens before
you open the scanner for the first time; you can also paste or type the code instead.

## Optional Snippets Cloud and custom-server sync

Snippets Cloud sync is optional. Before upload, the app encrypts the library on your
device; the sync service receives opaque records and encrypted key envelopes, not
snippet plaintext or library keys. It stores a keyed pseudonymous account identifier,
space membership and bounded routing, quota, cursor, and concurrency metadata needed to
operate synchronization.

Snippets Cloud does not ask for an email address or any other personal identifier.
Creating an account makes the server generate a random account key, which is shown once
and is the only way to sign in on another device. Sign-in sends that key to the
build-pinned Snippets Cloud server over HTTPS. The server stores an opaque, immutable
account ID and a keyed digest of the account key, never the key itself; access and
refresh credentials are stored as keyed digests. Abuse controls use bounded counters
keyed from the network address. No email or messaging service is involved. Because the
service holds no contact details, it cannot recover a lost account key or contact you.
Account-key sign-in is not a passkey or multifactor authentication.

A new device can also be signed in by a device that already has the library. For up to
ten minutes, plus an hour before automatic deletion, the server keeps that request's
public pairing key, a random nonce, a keyed digest of its claim token and, once approved,
the approving account and library. No account key is transferred.

Each app keeps its pinned server and selected library coordinates, account key,
opaque account ID, short-lived access token, refresh token and expiry time. Account
profile and session secrets stay in device-bound secret storage: the device-only
Keychain on Apple platforms, or storage encrypted with a non-exportable Android
Keystore key and excluded from backup and device transfer on Android. Each installation
has a separate refresh credential. Credential replacement and sign-out can temporarily
retain old and rotated access/refresh generations in encrypted cleanup journals until
the required revocation completes. A separate cleanup journal removes the local
library-key copy before account credentials; interrupted cleanup resumes on launch.
Account keys, account IDs and tokens are not included in app diagnostics.

Account access and library decryption are separate. The library encryption key is
created locally. A new device receives it through short-lived, one-time encrypted QR
pairing approved by a device that already has the key, or decrypts it with the user's
offline recovery kit. Pairing approval and recovery replacement require device-owner
authentication and a cryptographic proof made with the existing library key; an account
key alone cannot authorize them. Pairing invitations contain public routing and
handshake material, never the plaintext library key. Recovery QR codes and long random
codes are secrets that should be stored offline; the service keeps their encrypted
envelope. A pending recovery kit stays encrypted on the device, and later on-screen
reveal requires Face ID, Touch ID, or the device's equivalent authentication. If every
approved device and the recovery kit are lost, restoring account access does not restore
the old library encryption key. The service cannot decrypt that library.

A custom-server distribution pins its own HTTPS origin at build time. Its operator
receives the same account and synchronization data as the hosted service and controls
its infrastructure and retention. Review that operator's
policy before installing that distribution.

## Diagnostics

Snippets keeps bounded diagnostic logs locally for troubleshooting. It does not send
those logs automatically. You decide whether to export and share them. Exported logs do
not contain snippet bodies, display names, tags, record identifiers, filesystem paths,
ciphertext, or encryption keys. They may contain aggregate operation counts and closed
CloudKit callback and scheduler states. A sanitized secure-snippet keyword may be present.

## Backups, exports, and sharing

Files and links you intentionally export or share are handled by the destination you
choose. Ordinary sharing exports exclude secure snippet bodies. A complete encrypted
backup includes secure snippets and is protected by the password you provide.

## Contact

For privacy questions, support requests, or deletion guidance, open an issue at
<https://github.com/wowlocal/snippets/issues>.

## Changes

This policy may be updated when Snippets changes. The date above identifies the latest
revision.
