#!/bin/sh
# The Kotlin sync journal against the shipping Swift journal.
#
#   tools/swift-interop/checks/journal-differential/run.sh [--refresh-sample] [<work dir>]
#
# 1. builds this tool (`xcrun swift`, release with -enable-testing),
# 2. has Kotlin generate operation scripts (JournalDifferentialTest, JOURNAL_DIFFERENTIAL_DIR),
# 3. replays them on the Swift journal in several processes at once: Swift's dictionary
#    order differs from process to process, and some of its results depend on it,
# 4. has Kotlin compare, write report.txt and sample.json,
# 5. replays the scripts that disagreed in 16 more Swift processes, because four can agree on
#    one of two dictionary orders by chance, and compares those again.
#
# After a disagreement, recheck/input.json holds the scripts and recheck/dump.json Swift's
# full states.
# --refresh-sample copies the new sample.json over
# core/src/test/resources/fixtures/journal/differential-sample.json.
# JOURNAL_DIFFERENTIAL_SEED, JOURNAL_DIFFERENTIAL_COUNT (default 3000 scripts) and
# JOURNAL_DIFFERENTIAL_RUNS (default 4) pass through. Nothing touches the user's support
# folder: the tool reads and writes only the files named on its command line.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
android=$(cd "$here/../../../.." && pwd)
refresh=0
if [ "${1:-}" = "--refresh-sample" ]; then refresh=1; shift; fi
work=${1:-$(mktemp -d "${TMPDIR:-/tmp}/journal-differential.XXXXXX")}
mkdir -p "$work"
rm -rf "$work"/input.json "$work"/output-*.json "$work"/report.txt "$work"/sample.json "$work"/mismatches.json "$work"/recheck

: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME
export SNIPPETS_SUPPORT_DIR="$work/support"

(cd "$here" && xcrun swift build -c release -Xswiftc -enable-testing)
tool="$here/.build/release/journal-differential"

gradle_test() {
    (cd "$android" && JOURNAL_DIFFERENTIAL_DIR="$1" ./gradlew :core:test --rerun -q \
        --tests 'com.khm.snippets.core.sync.journal.JournalDifferentialTest.liveRunAgainstSwift')
}

# replay <directory> <processes>
replay() {
    pids=
    for run in $(seq 1 "$2"); do
        "$tool" "$1/input.json" "$1/output-$run.json" &
        pids="$pids $!"
    done
    for pid in $pids; do wait "$pid"; done
}

gradle_test "$work"
test -s "$work/input.json"
replay "$work" "${JOURNAL_DIFFERENTIAL_RUNS:-4}"
status=0
gradle_test "$work" > "$work/gradle.log" 2>&1 || status=$?
if [ ! -s "$work/report.txt" ]; then cat "$work/gradle.log"; exit "$status"; fi
cat "$work/report.txt"
if [ "$status" != 0 ]; then
    echo "--- the disagreements again, against 16 more Swift processes"
    mkdir "$work/recheck"
    cp "$work/mismatches.json" "$work/recheck/input.json"
    replay "$work/recheck" 16
    status=0
    gradle_test "$work/recheck" || status=$?
    cat "$work/recheck/report.txt"
    [ "$status" = 0 ] || "$tool" --dump "$work/recheck/input.json" "$work/recheck/dump.json"
fi
if [ "$refresh" = 1 ] && [ "$status" = 0 ]; then
    mkdir -p "$android/core/src/test/resources/fixtures/journal"
    cp "$work/sample.json" "$android/core/src/test/resources/fixtures/journal/differential-sample.json"
    echo "sample refreshed"
fi
echo "work directory: $work"
exit "$status"
