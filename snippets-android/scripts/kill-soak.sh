#!/usr/bin/env bash
# Kills the debug app at random moments while it edits a library of its own, and lets every new
# process check that nothing acknowledged is missing (src/debug/.../testing/SoakActivity.kt).
#
#   scripts/kill-soak.sh [rounds]        (default 40; needs an installed debug build)
#
# Two kills in three are `am force-stop`, the third is an exception inside the app.
set -euo pipefail

ROUNDS="${1:-40}"
SERIAL="${ANDROID_SERIAL:-emulator-5556}"
PACKAGE=com.khm.snippets.android.debug
adb() { "${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb" -s "$SERIAL" "$@"; }

last_report() { adb logcat -d -s SnippetsSoak:I | grep -E 'SnippetsSoak: (OK|FAIL)' | tail -1 | sed 's/.*SnippetsSoak: //'; }

extra=(--ez restart true)
for ((round = 1; round <= ROUNDS; round++)); do
    crash=0
    if ((round % 3 == 0)); then
        crash=$((RANDOM % 1500 + 1))
        extra=(--ei crash-after-ms "$crash")
    fi
    adb logcat -c
    adb shell am start -n "$PACKAGE/com.khm.snippets.android.testing.SoakActivity" ${extra[@]+"${extra[@]}"} >/dev/null
    extra=()
    report=""
    for ((wait = 0; wait < 100; wait++)); do
        report="$(last_report || true)"
        [[ -n "$report" ]] && break
        sleep 0.1
    done
    echo "$round: ${report:-no report}"
    [[ "$report" == OK* ]] || exit 1
    # Somewhere in the middle of whatever it is doing.
    sleep "$(printf '0.%03d' $((RANDOM % 1000)))"
    if ((crash)); then sleep 1.6; fi
    adb shell am force-stop "$PACKAGE"
done
echo "survived $ROUNDS kills"
