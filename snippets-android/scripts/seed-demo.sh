#!/usr/bin/env bash
# Opens the debug app with the fictional library of the README screenshots
# (app/src/debug/.../app/DemoLibrary.kt; docs/design/screens-system.md §8).
#
#   scripts/seed-demo.sh [--install] [approve|cancel|fail]
#
# The library lives in memory: the one of the app is neither read nor changed, and the next
# ordinary launch shows it again. The word is what the scripted owner prompt answers.
set -euo pipefail

SERIAL="${ANDROID_SERIAL:-emulator-5556}"
PACKAGE=com.khm.snippets.android.debug
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
adb() { "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb" -s "$SERIAL" "$@"; }

answer=approve
for argument in "$@"; do
    case "$argument" in
        --install) (cd "$ROOT" && ./gradlew -q :app:assembleDebug) && adb install -r "$ROOT/app/build/outputs/apk/debug/app-debug.apk" >/dev/null ;;
        approve | cancel | fail) answer="$argument" ;;
        *) echo "usage: scripts/seed-demo.sh [--install] [approve|cancel|fail]" >&2; exit 64 ;;
    esac
done

adb shell pm path "$PACKAGE" >/dev/null || { echo "The debug app is not installed on $SERIAL. Try --install." >&2; exit 1; }
# -S: the extras count only for the first activity of a process.
adb shell am start -S -W -n "$PACKAGE/com.khm.snippets.android.MainActivity" --es demo-seed standard --es ui-testing-auth "$answer" >/dev/null
echo "Demo library open on $SERIAL."
