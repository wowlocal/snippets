# Developing Snippets

- [Build](#build)
- [Repository map](#repository-map)
- [Verification](#verification)
- [Further reading](#further-reading)
- [Linux](#linux)
- [Snippets Cloud](#snippets-cloud)

## Build

| Target | Minimum OS | Native interface |
|---|---|---|
| Mac | macOS 14.0 (Sonoma); iCloud sync needs macOS 15, Git sync works on 14 | AppKit |
| iPhone and iPad | iOS / iPadOS 26.0 | UIKit, one universal app |
| Android | Android 9 / API 28 | Kotlin and Compose |

Open `Snippets.xcodeproj` in Xcode, select **Snippets** or **Snippets iOS**, choose a
destination, and build. iOS requires an Xcode version with the iOS 26 SDK. The iOS
target is a native universal app, not Catalyst or a wrapper around the Mac app.
Android toolchain setup is covered in the [Android README](../snippets-android/README.md).

For a paired iPhone or iPad, the install helper builds Release, validates the signed
artifact and provisioning profile, installs in place, and launches without removing data:

```sh
./scripts/install-ios.sh
```

Use `--device <name>` with multiple paired devices, `--no-build` to reuse the current
artifact, or `--no-launch` to install without opening. Production iCloud access depends
on the artifact's actual signed entitlements and matching provisioning profile, not
the configuration name. See [AGENTS.md](../AGENTS.md) for signing and storage safeguards.

<details>
<summary>Remote iOS installation and release tooling</summary>

`./scripts/share-ios.sh` can expose a temporary, tokenized OTA installation link through
ngrok for registered devices. It defaults to two hours; `--ttl`, `--status`, `--stop`,
and `--reuse-ipa` control its lifecycle. The Mac and ngrok must remain online during
download, and the device must be authorized by the embedded provisioning profile.
Run the script with `--help` for the full options.

TestFlight and App Store workflows preserve validated archives, dSYMs, source receipts,
and release tags. See [iOS release automation](ios-release.md). Building or testing
the project does not require publishing a release.

</details>

## Repository map

| Path | Responsibility |
|---|---|
| `snippets/` | Mac app, expansion, clipboard history, platform integrations |
| `snippets-ios/` | Native iPhone and iPad interfaces |
| `snippets/Core/`, `snippets/Sync/`, `snippets/Vault/`, `snippets/SnippetStore.swift` | Model, storage, crypto, merge, sync, and vault logic, with platform boundaries |
| `snippets-cli/` | Mac CLI and app-mediated secure reveal |
| `CorePackage/` | Foundation-only shared-core test overlay |
| `snippets-android/` | Android app: Kotlin core and Compose interface |
| `snippets-linux/` | Rust and GTK desktop app and CLI for Linux |
| `app/`, `AndroidCorePackage/` | Earlier Android prototype on a shared Swift/JNI core, replaced by `snippets-android/` |
| `server/`, `api/` | Go sync service and HTTP protocol |
| `Tests/`, `snippets-ios-tests/`, `snippets-ios-uitests/`, `snippets-cross-platform-tests/` | Core, app, UI, and cross-platform checks |
| `scripts/`, `Distribution/` | Build, install, verification, diagnostics, and release tooling |

CloudKit remains at the Apple app boundary. The shared core does not unconditionally
import AppKit, UIKit, CloudKit, CocoaLumberjack, or MetricKit. The Android core is written in
Kotlin and tested against the same formats.

## Verification

Run checks for the layer you change. For shared Apple code:

```sh
swift test --package-path CorePackage

xcodebuild \
  -project Snippets.xcodeproj -scheme Snippets -configuration Debug \
  -destination 'platform=macOS,arch=arm64' \
  -derivedDataPath /tmp/snippets-macos-derived \
  CODE_SIGNING_ALLOWED=NO build

xcodebuild \
  -project Snippets.xcodeproj -scheme 'Snippets iOS' -configuration Debug \
  -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath /tmp/snippets-ios-derived \
  CODE_SIGNING_ALLOWED=NO build
```

Run iPhone and iPad unit/UI tests using available simulators as described in
[AGENTS.md](../AGENTS.md). UI tests reset into temporary storage and disable sync.
Never use the live support directory for tests.

<details>
<summary>Android, server, integration, and performance checks</summary>

The Android app has its own Gradle project; run its checks from `snippets-android/`
([setup](../snippets-android/README.md#build-and-test)):

```sh
scripts/check.sh
```

The cross-platform lane still builds the earlier Android prototype:

```sh
./scripts/test-cross-platform-sync.sh
ruby scripts/cross-platform-tls-edge-tests.rb
```

It uses disposable macOS, iOS, Android, and PostgreSQL/HTTPS
fixtures to verify convergence, offline deletion, interrupted acknowledgements, and
scope isolation. It expects a sibling `../snippets-server` worktree by default;
override with `SNIPPETS_SERVER_WORKTREE`. See the
[test strategy](test-strategy.md) for prerequisites and exact gates.

`./scripts/seed-android-demo.sh [adb-serial]` installs demonstration entries of that prototype into a
chosen test device without changing entries that already use those keywords. Server
checks and their isolated database fixtures are in [server/README.md](../server/README.md).

Synthetic search benchmarks initialize no real library or vault:

```sh
./scripts/benchmark-library-search.sh
./scripts/benchmark-suggestion-search.sh
./scripts/benchmark-expansion-matching.sh
```

</details>

## Further reading

- [Clipboard history](clipboard-history.md) — actions, retention, exclusions, and encryption.
- [Input detection and insertion](text-input-detection.md) — native fields, browsers, and compatibility.
- [Usage ranking](frecency-ranking.md) — local learning and privacy.
- [Library search](library-search-performance.md) and [suggestion search](suggestion-search-performance.md) — behavior, benchmarks, and performance work.
- [Sync design](cloud-sync.md) — encryption, merging, and recovery; its historical phase table predates the implemented CloudKit and iOS clients.
- [Diagnostics](diagnostics.md) — logging, validated exports, privacy, and collection.
- [Git sync](git-sync.md) — repository layout, keys, recovery, and pacing.
- [Android](../snippets-android/README.md) — modules, build, tests, and release; the [earlier prototype](android/README.md) has its own notes.
- [Test strategy](test-strategy.md) — verification across apps, providers, and server.


## Linux

A native Rust and GTK desktop app with its own CLI is in development in
[`snippets-linux/`](../snippets-linux/README.md), for Omarchy first and with a GNOME preview.
[Current verification and remaining desktop work](linux/IMPLEMENTATION.md).

## Snippets Cloud

**Snippets Cloud** is implemented in source and switched off in every normal build. Its
account and sync controls require explicit internal build configuration; the hosted service
is not publicly launched.

The implementation includes:

- Native sign-in on Apple, Android and Linux with a server-generated account key (no email),
  or by approval from an already signed-in device without typing the key, with rotating
  sessions.
- Trusted-device pairing through a short-lived QR invitation and comparison code,
  plus an offline recovery kit. Signing in alone does not unlock an existing library.
- One active writable sync provider, with provider switching designed to retain local
  intent and the source cloud library.
- A self-hostable Go/PostgreSQL service that stores encrypted records and opaque
  pairing/recovery envelopes, with no snippet decryption keys or plaintext search.
- An open [HTTP protocol](../api/snippets-sync-v2.yaml) and cross-platform compatibility tests.

Self-hosted builds pin their own service origin; a runtime Custom Server picker is not
currently a shipped feature. Start with the [implementation
guide](android/IMPLEMENTATION.md) and [server documentation](../server/README.md).
