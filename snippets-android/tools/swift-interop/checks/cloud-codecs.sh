#!/bin/sh
# Has the shipping Swift code read what Kotlin writes for other devices and the server of
# Snippets Cloud: payloads, envelopes, kits and proofs. The other direction is vector C01.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
android=$(cd "$here/../../.." && pwd)
work=$(mktemp -d "${TMPDIR:-/tmp}/cloud-codecs.XXXXXX")
trap 'rm -rf "$work"' EXIT

: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME
export CLOUD_CODECS_DIR="$work"

xcrun swift build --package-path "$here/.." --configuration debug
(cd "$android" && ./gradlew :core:test --rerun -q --tests '*.CloudSwiftVectorsTest.writesWhatSwiftChecks')
"$here/../.build/debug/swift-interop" check cloud-codecs "$work/kotlin-cloud.json"
