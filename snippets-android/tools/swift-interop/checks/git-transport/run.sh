#!/bin/sh
# The Kotlin Git transport against the shipping Swift one.
#
#   tools/swift-interop/checks/git-transport/run.sh            # everything
#   tools/swift-interop/checks/git-transport/run.sh interop    # taking turns on one repository
#   tools/swift-interop/checks/git-transport/run.sh setup      # libraries made by GitSyncSetup
#   tools/swift-interop/checks/git-transport/run.sh codec      # damaged and hand-made files
#
# interop  GitSwiftInteropTest: both implementations share bare repositories served by
#          `git http-backend` on 127.0.0.1, in both storage modes. Libraries made by either
#          side, key files opened by the other, turns of edits and deletions, simultaneous
#          pushes, files edited by hand, replaced keys. After every turn both hold the same
#          records, versions and cursors, and `git fsck --strict` is clean.
# setup    GitSyncSetupInteropTest: a library made by the Kotlin setup is joined by Swift with
#          nothing but its recovery code, the vault and a secure snippet included, also after
#          New Recovery Code and Replace Keys; and the reverse.
# codec    GitCodecDifferentialTest: thousands of generated manifests, record files, key
#          files and Markdown files, each read by both. GIT_CODEC_DIFFERENTIAL_SEED and
#          GIT_CODEC_DIFFERENTIAL_COUNT pass through.
#
# Needs JDK 17, `xcrun swift` and git. All data is fictional and temporary; the Swift
# program opens no Keychain and no support directory.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
android=$(cd "$here/../../../.." && pwd)
tests=com.khm.snippets.core.git
case "${1:-all}" in
    all) set -- --tests "$tests.GitSwiftInteropTest" --tests "$tests.GitSyncSetupInteropTest" \
        --tests "$tests.GitCodecDifferentialTest" ;;
    interop) set -- --tests "$tests.GitSwiftInteropTest" ;;
    setup) set -- --tests "$tests.GitSyncSetupInteropTest" ;;
    codec) set -- --tests "$tests.GitCodecDifferentialTest" ;;
    -h|--help) sed -n '2,28p' "$0"; exit 0 ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
esac

: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME
(cd "$here" && xcrun swift build)
export GIT_SWIFT_INTEROP="$here/.build/debug/git-transport"
cd "$android"
exec ./gradlew :core:test --rerun "$@"
