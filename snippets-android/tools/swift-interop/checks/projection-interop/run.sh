#!/bin/sh
# Secure-snippet sync between the Kotlin projection and the shipping Swift code.
#
#   tools/swift-interop/checks/projection-interop/run.sh [--refresh-sample] [<work dir>]
#
# Builds this tool (`xcrun swift`, debug: `@testable import` needs -enable-testing) and runs
# the live tests against it. They start the tool and talk to it over a pipe:
#
# - "agreement": the same generated library, knowledge and batch goes through both
#   implementations, and every envelope, record, outcome and written file must match;
# - "sync": a Kotlin device and a Swift device (the real engine, bridge, stores and vault
#   session) share one backend through edits, promotions, demotions, deletions and conflicts
#   on both sides, and must end with the same library and readable bodies;
# - "icloud" (ICloudInteropTest): the same through one zone of the Kotlin tests' FakeCloudKit,
#   with the Kotlin iCloud transport on one side and the shipping one on the other. Only
#   CKSyncEngine is replaced (Sources/projection-interop/CloudKit.swift). Apple is never contacted;
# - "engine, library" and "engine, icloud-library" (SwiftEngineInteropTest): two to four devices
#   with the real engines of both sides, over the in-memory backend and over FakeCloudKit. The
#   Kotlin processes also die in the middle of rounds and lose replies;
# - "engine, differential" and "engine, icloud-differential": the same script on Kotlin devices
#   and on Swift devices, compared to the byte after every round.
#
# --refresh-sample replaces core/src/test/resources/fixtures/projection/interop-sample.json.gz.
# PROJECTION_INTEROP_SEED, PROJECTION_INTEROP_COUNT (default 600 cases of each kind) and
# PROJECTION_INTEROP_LIBRARIES (default 300) pass through, and for the engine tests
# PROJECTION_INTEROP_SCRIPTS (default 400) and PROJECTION_INTEROP_CASE (only this one).
#
# Every device gets a support folder below the work directory and an in-memory Keychain;
# the user's own support folder and Keychain are never used.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
android=$(cd "$here/../../../.." && pwd)
refresh=0
if [ "${1:-}" = "--refresh-sample" ]; then refresh=1; shift; fi
work=${1:-$(mktemp -d "${TMPDIR:-/tmp}/projection-interop.XXXXXX")}
mkdir -p "$work"
rm -f "$work/report.txt" "$work/sync-report.txt" "$work/icloud-report.txt" "$work"/engine-*-report.txt "$work/sample.json.gz"

: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME
export PROJECTION_INTEROP_DIR="$work"
export PROJECTION_INTEROP_TOOL="$here/.build/debug/projection-interop"

(cd "$here" && xcrun swift build)

status=0
(cd "$android" && ./gradlew :core:test --rerun -q \
    --tests 'com.khm.snippets.core.projection.ProjectionInteropTest.live*' \
    --tests 'com.khm.snippets.core.icloud.ICloudInteropTest.live*' \
    --tests 'com.khm.snippets.core.sync.engine.SwiftEngineInteropTest.live*') || status=$?
cat "$work/report.txt" "$work/sync-report.txt" "$work/icloud-report.txt" "$work"/engine-*-report.txt || true
if [ "$refresh" = 1 ] && [ "$status" = 0 ]; then
    mkdir -p "$android/core/src/test/resources/fixtures/projection"
    cp "$work/sample.json.gz" "$android/core/src/test/resources/fixtures/projection/interop-sample.json.gz"
    echo "sample refreshed"
fi
echo "work directory: $work"
exit "$status"
