#!/bin/bash
# Builds, signs and publishes the Android app (snippets-android/) as a pre-release on GitHub.
#
#   scripts/release-android.sh --create-key   once: the key every later update has to be signed with
#   scripts/release-android.sh --build        build, sign and check the APK; nothing leaves this Mac
#   scripts/release-android.sh --publish      tag the commit of that APK and put it on GitHub
#
# Read from ~/.config/snippets, never from the repository:
#   android-release.jks, android-release.password   the signing key (mode 0600; keep a backup elsewhere)
#   cloudkit-android.env                            PRODUCTION=…, the iCloud API token of release builds
set -euo pipefail

PROJECT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CONFIG="${XDG_CONFIG_HOME:-$HOME/.config}/snippets"
KEY="$CONFIG/android-release.jks"; PASSWORD="$CONFIG/android-release.password"; TOKENS="$CONFIG/cloudkit-android.env"
PACKAGE=com.khm.snippets.android
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"

fail() { echo "error: $*" >&2; exit 1; }
[ $# -eq 1 ] || fail "use --create-key, --build or --publish"
gradle_value() { sed -nE "s/^ *$1 = \"?([^\"]+)\"?\$/\1/p" "$PROJECT/snippets-android/app/build.gradle.kts"; }
VERSION="$(gradle_value versionName)"; CODE="$(gradle_value versionCode)"
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ && "$CODE" =~ ^[0-9]+$ ]] || fail "no version in build.gradle.kts"
OUT="${SNIPPETS_ANDROID_RELEASES_DIR:-$HOME/.local/share/snippets/releases/android}/$VERSION-$CODE"
APK="$OUT/snippets-android-$VERSION.apk"; TAG="android/v$VERSION"
private() { [ -f "$1" ] && [ ! -L "$1" ] && [ "$(stat -f %Lp "$1")" = 600 ] || fail "$1 is missing or not mode 0600"; }
clean() { [ -z "$(git -C "$PROJECT" status --porcelain)" ] || fail "the worktree is not clean"; }
java_tool() { if [ -n "${JAVA_HOME:-}" ]; then echo "$JAVA_HOME/bin/$1"; else echo "$1"; fi; }

case "$1" in
--create-key)
    [ ! -e "$KEY" ] && [ ! -e "$PASSWORD" ] || fail "there is a key already; replacing it would end updates of installed apps"
    umask 077; mkdir -p "$CONFIG"
    openssl rand -hex 32 > "$PASSWORD"
    "$(java_tool keytool)" -genkeypair -keystore "$KEY" -storetype PKCS12 -storepass:file "$PASSWORD" -alias snippets \
        -keyalg RSA -keysize 4096 -validity 18250 -dname "CN=Snippets" 2>/dev/null
    private "$KEY"; private "$PASSWORD"
    echo "created $KEY; back it up together with its password file"
    ;;
--build)
    clean; private "$KEY"; private "$PASSWORD"; private "$TOKENS"
    [ ! -e "$OUT" ] || fail "$OUT exists: raise versionCode, or move the old build away"
    SNIPPETS_ICLOUD_API_TOKEN_PRODUCTION="$(sed -n 's/^PRODUCTION=//p' "$TOKENS")"; export SNIPPETS_ICLOUD_API_TOKEN_PRODUCTION
    [ -n "$SNIPPETS_ICLOUD_API_TOKEN_PRODUCTION" ] || fail "no PRODUCTION token in $TOKENS"
    SOURCE="$(git -C "$PROJECT" rev-parse HEAD)"
    TOOLS="$(printf '%s\n' "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)"
    (cd "$PROJECT/snippets-android" && ./gradlew :app:assembleRelease --no-configuration-cache -q --console=plain)
    BUILT="$PROJECT/snippets-android/app/build/outputs"
    umask 077; mkdir -p "$OUT"; trap 'rm -f "$APK"' ERR
    "$TOOLS/zipalign" -c -P 16 4 "$BUILT/apk/release/app-release-unsigned.apk"
    "$TOOLS/apksigner" sign --ks "$KEY" --ks-key-alias snippets --ks-pass "file:$PASSWORD" --out "$APK" "$BUILT/apk/release/app-release-unsigned.apk"
    CERTIFICATE="$("$TOOLS/apksigner" verify --print-certs "$APK" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p')"
    [ -n "$CERTIFICATE" ] || fail "the APK is not signed"
    BADGING="$("$TOOLS/aapt2" dump badging "$APK")"
    grep -q "^package: name='$PACKAGE' versionCode='$CODE' versionName='$VERSION'" <<< "$BADGING" || fail "the APK has another name or version"
    ! grep -q '^application-debuggable' <<< "$BADGING" || fail "the APK is debuggable"
    # Needed to read a crash report of this build.
    cp "$BUILT/mapping/release/mapping.txt" "$OUT/"
    (cd "$OUT" && shasum -a 256 "$(basename "$APK")" > "$(basename "$APK").sha256")
    printf 'source=%s\nversion=%s\ncode=%s\ncertificate-sha256=%s\n' "$SOURCE" "$VERSION" "$CODE" "$CERTIFICATE" > "$OUT/release.txt"
    cat "$OUT/release.txt" "$APK.sha256"; echo "$APK"
    ;;
--publish)
    [ -f "$OUT/release.txt" ] || fail "no build of $VERSION ($CODE): run --build first"
    SOURCE="$(sed -n 's/^source=//p' "$OUT/release.txt")"; NOTES="$PROJECT/snippets-android/release-notes/$VERSION.md"
    [ -f "$NOTES" ] || fail "$NOTES is missing"
    (cd "$OUT" && shasum -a 256 -c "$(basename "$APK").sha256" >/dev/null) || fail "the APK changed since it was built"
    git -C "$PROJECT" fetch -q origin main
    git -C "$PROJECT" merge-base --is-ancestor "$SOURCE" origin/main || fail "the commit of the APK is not in origin/main"
    git -C "$PROJECT" rev-parse -q --verify "refs/tags/$TAG" >/dev/null || git -C "$PROJECT" tag -a "$TAG" "$SOURCE" -m "Snippets for Android $VERSION ($CODE)"
    [ "$(git -C "$PROJECT" rev-parse "$TAG^{commit}")" = "$SOURCE" ] || fail "$TAG names another commit"
    git -C "$PROJECT" push -q origin "refs/tags/$TAG"
    # Never "latest": that place on GitHub is the Mac app's.
    (cd "$PROJECT" && gh release create "$TAG" "$APK" "$APK.sha256" --verify-tag --prerelease --latest=false \
        --title "Snippets for Android $VERSION (beta)" --notes-file "$NOTES")
    ;;
*) fail "use --create-key, --build or --publish" ;;
esac
