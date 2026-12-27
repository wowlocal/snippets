#!/usr/bin/env bash
# Runs a command while the device can reach a throwaway Git host on this machine, for example
#   tools/git-host/run.sh ./gradlew :app:connectedDebugAndroidTest \
#       -Pandroid.testInstrumentationRunnerArguments.class=com.khm.snippets.android.live.LiveGitTest
# The device is ANDROID_SERIAL. Without this script the tests that need the host are skipped.
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
adb="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
: "${ANDROID_SERIAL:?set ANDROID_SERIAL to the emulator the tests may use}"
http_port=18480
ssh_port=18422

# Another run's host would answer just as well, and the two would disturb each other.
if curl -sS -m 1 -o /dev/null "http://127.0.0.1:$http_port/control/ping" 2>/dev/null; then
    echo "port $http_port is in use, probably by another run's Git host: wait until it has finished" >&2
    exit 1
fi
# An sshd left over from a run that was killed would answer with its old host key.
if nc -z 127.0.0.1 "$ssh_port" 2>/dev/null; then
    echo "port $ssh_port is in use, probably by an sshd that a killed run left behind: stop it first" >&2
    exit 1
fi
python3 "$here/git_host.py" --port "$http_port" --ssh-port "$ssh_port" &
host=$!
finish() {
    "$adb" reverse --remove "tcp:$http_port" 2>/dev/null || true
    "$adb" reverse --remove "tcp:$ssh_port" 2>/dev/null || true
    kill "$host" 2>/dev/null || true
    wait "$host" 2>/dev/null || true
}
trap finish EXIT
for _ in $(seq 100); do
    curl -fsS -m 1 "http://127.0.0.1:$http_port/control/ping" >/dev/null 2>&1 && break
    kill -0 "$host" 2>/dev/null || break
    sleep 0.1
done
kill -0 "$host" 2>/dev/null || { echo "the Git host did not start" >&2; exit 1; }
"$adb" reverse "tcp:$http_port" "tcp:$http_port" >/dev/null
"$adb" reverse "tcp:$ssh_port" "tcp:$ssh_port" >/dev/null
"$@"
