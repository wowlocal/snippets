# Snippets for Android

Pure-Kotlin rebuild of the Android app. Self-contained Gradle project; it does not use the
old Android build in the repository root. The plan is in `docs/PLAN.md`.

## Modules

- `:core` (`core/`): Kotlin/JVM library, package `com.khm.snippets.core`, JVM target 17.
  Model, codecs, crypto, sync. No Android dependency, but it runs on Android, so main
  code may only use JDK APIs that exist on Android API 28. Animal Sniffer enforces that:
  `./gradlew :core:animalsnifferMain` (also part of `:core:check`). Tests are not checked.
- `:app` (`app/`): Android app, Compose + Material 3, namespace `com.khm.snippets.android`.
  Debug builds install as `com.khm.snippets.android.debug`, next to the old app.
  minSdk 28, compileSdk and targetSdk 36.
- `:baselineprofile` (`baselineprofile/`): records which code the app needs early, on a device.
  The result is committed in `app/src/release/generated/baselineProfiles/` and goes into every
  release build.

Versions are in `gradle/libs.versions.toml`. Some libraries are held one release back
because their newer releases require compileSdk 37; the catalog says which.

## Build and test

Run everything from `snippets-android/` with JDK 17:

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home

./gradlew :core:test :app:testDebugUnitTest :app:assembleDebug
./gradlew :app:assembleRelease        # R8, unsigned
scripts/check.sh                      # the tests above, the API 28 check and lint
```

`local.properties` (git-ignored) must hold `sdk.dir=` followed by your Android SDK path
(usually `$HOME/Library/Android/sdk`), unless `ANDROID_HOME` is set.

For iCloud sync a build needs an API token of the CloudKit container, one per environment, also in
`local.properties`: `snippets.icloud.apiToken.development=` for debug builds and
`snippets.icloud.apiToken.production=` for release builds. Without one the app has no iCloud.

Snippets Cloud is off. `snippets.cloud=true` puts it into a build, and
`snippets.cloud.url=https://host[:port]` names the one server that build may ever talk to. Without
both, no account, no server and no screen of it exists.

A build type with iCloud or Snippets Cloud contains Google's code scanner (what it sends:
`docs/spec/05-icloud.md` §9). `snippets.scanner=false` leaves it out; codes are then pasted or typed.

## Release

Raise `versionCode` and `versionName`, write `release-notes/<version>.md`, merge into `main`, then on
the machine that holds the signing key:

```sh
../scripts/release-android.sh --build      # signed APK in ~/.local/share/snippets/releases/android
../scripts/release-android.sh --publish    # tag android/v<version> and a GitHub pre-release
```

Try that APK before you publish it: only there R8 has run (`docs/PLAN.md`, "Before each release").
An installed app takes updates signed with the same key only, so a lost key ends its updates.

## Devices

Use the dedicated emulator `emulator-5556` (AVD `snippets-api35`, API 35, 192 MB app heap) and
nothing else. Start it when it is not running:

```sh
"$HOME/Library/Android/sdk/emulator/emulator" -avd snippets-api35 -port 5556 -no-window -no-audio -no-boot-anim &
```

It is a tablet image. For phone layouts it is set to `wm size 1080x2400` and `wm density 420`;
`wm size reset` and `wm density reset` give the 2560x1600 tablet. Put it back to the phone size
when you finish. `emulator-5554` belongs to other projects and the attached phone is personal:
never target either. Always pass `-s emulator-5556` to adb and set `ANDROID_SERIAL=emulator-5556`
for Gradle.

```sh
ADB="$HOME/Library/Android/sdk/platform-tools/adb"

$ADB -s emulator-5556 install -r app/build/outputs/apk/debug/app-debug.apk
$ADB -s emulator-5556 shell am start -W -n com.khm.snippets.android.debug/com.khm.snippets.android.MainActivity

ANDROID_SERIAL=emulator-5556 ./gradlew :app:connectedDebugAndroidTest
```

The Git tests need a server on this machine, reached from the emulator through `adb reverse`:

```sh
ANDROID_SERIAL=emulator-5556 tools/git-host/run.sh ./gradlew :app:connectedDebugAndroidTest \
    -Pandroid.testInstrumentationRunnerArguments.class=com.khm.snippets.android.live.LiveGitTest
```

`scripts/seed-demo.sh` opens the installed debug app with the fictional library of the
screenshots; with `--install` it builds and installs the app first.

Record the baseline profile again when the start, the library, the editor or Settings changed a
lot. It takes about ten minutes and uses the emulator:

```sh
ANDROID_SERIAL=emulator-5556 ./gradlew :app:generateBaselineProfile
```

`connectedDebugAndroidTest` uninstalls the debug app when it finishes, which also deletes
its data. Install it again afterwards if you need it on the emulator.

### Other Android versions

The app supports API 28 and later. `snippets-api28`, `snippets-api31` and `snippets-api36` are phones
for the versions the regular emulator does not cover. Start one at a time, headless, on port 5560:

```sh
"$HOME/Library/Android/sdk/emulator/emulator" -avd snippets-api28 -port 5560 -no-window -no-audio \
    -no-snapshot -no-boot-anim -memory 2048 -gpu host
```

`-gpu host` matters: with software rendering every UI test takes many times longer. The API 28 image
limits an app's heap to 48 MB, far below real phones, and the large-library tests run out of memory.
Raise it after every start, and wait for the second boot:

```sh
$ADB -s emulator-5560 root
$ADB -s emulator-5560 shell "setprop dalvik.vm.heapgrowthlimit 192m; stop; sleep 1; start"
```

Only one Git host can run at a time; `tools/git-host/run.sh` refuses to start when another run has it.
