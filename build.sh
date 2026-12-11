#!/usr/bin/env bash
# Build and sign the Phone Mirror app with the Android SDK tools alone, without Gradle.
set -euo pipefail

MIRROR_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_SDK="${ANDROID_HOME:-/opt/homebrew/share/android-commandlinetools}"
BUILD_TOOLS_VERSION="${ANDROID_BUILD_TOOLS_VERSION:-36.0.0}"
BUILD_TOOLS="$ANDROID_SDK/build-tools/$BUILD_TOOLS_VERSION"
ANDROID_JAR="$ANDROID_SDK/platforms/android-34/android.jar"
OUT="${PHONE_MIRROR_BUILD_DIR:-$MIRROR_DIR/out}"
APK="${PHONE_MIRROR_APK:-$MIRROR_DIR/phone-mirror.apk}"
MIN_API=29

if [[ -n "${PHONE_MIRROR_BUILD_DIR:-}" && -e "$OUT" ]]; then
  printf 'Custom build directory must not already exist: %s\n' "$OUT" >&2
  exit 1
fi

# Sign with your own key by setting PHONE_MIRROR_KEYSTORE, PHONE_MIRROR_KEY_ALIAS and
# PHONE_MIRROR_KEYSTORE_PASSWORD. Without them the build uses a debug key that it makes
# here on first use; Android only updates an installed app from the same key.
if [[ -n "${PHONE_MIRROR_KEYSTORE:-}" ]]; then
  KEYSTORE="$PHONE_MIRROR_KEYSTORE"
  KEY_ALIAS="${PHONE_MIRROR_KEY_ALIAS:?Set PHONE_MIRROR_KEY_ALIAS for $KEYSTORE}"
  : "${PHONE_MIRROR_KEYSTORE_PASSWORD:?Set PHONE_MIRROR_KEYSTORE_PASSWORD for $KEYSTORE}"
  if [[ ! -f "$KEYSTORE" ]]; then
    printf 'Missing signing keystore: %s\n' "$KEYSTORE" >&2
    exit 1
  fi
else
  KEYSTORE="$MIRROR_DIR/debug.keystore"
  KEY_ALIAS=androiddebugkey
  PHONE_MIRROR_KEYSTORE_PASSWORD=android
  if [[ ! -f "$KEYSTORE" ]]; then
    keytool -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android \
      -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
      -dname 'CN=Android Debug,O=Android,C=US' >/dev/null 2>&1 \
      || { printf 'Could not create the debug signing key: %s\n' "$KEYSTORE" >&2; exit 1; }
  fi
fi
export PHONE_MIRROR_KEYSTORE_PASSWORD

# Pinned, checksum-verified: Bouncy Castle (pairing needs a TLS feature the platform
# does not expose) and the scrcpy server that runs on the mirrored phone.
source "$MIRROR_DIR/deps.sh"

# Preserve host test classes and other generated reports.
rm -rf "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/assets" "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen" "$OUT/assets"
cp "$SCRCPY_SERVER" "$OUT/assets/scrcpy-server.jar"

"$BUILD_TOOLS/aapt2" compile --dir "$MIRROR_DIR/res" -o "$OUT/compiled_res.zip"
"$BUILD_TOOLS/aapt2" link -o "$OUT/app-unsigned.apk" -I "$ANDROID_JAR" \
  --manifest "$MIRROR_DIR/AndroidManifest.xml" -R "$OUT/compiled_res.zip" \
  -A "$OUT/assets" --auto-add-overlay --java "$OUT/gen"

javac --release 8 -Xlint:-options -classpath "$ANDROID_JAR:$BOUNCY_CASTLE" -d "$OUT/classes" \
  "$MIRROR_DIR"/src/io/github/salazarprime/phonemirror/*.java \
  "$OUT/gen/io/github/salazarprime/phonemirror/"*.java

# Everything fits in one dex file today; the glob below keeps the build right if it ever spills over.
"$BUILD_TOOLS/d8" --lib "$ANDROID_JAR" --output "$OUT/dex" --min-api "$MIN_API" --release \
  $(find "$OUT/classes" -name '*.class') "$BCPROV_JAR" "$BCTLS_JAR" "$BCUTIL_JAR"
(cd "$OUT/dex" && zip -q -u ../app-unsigned.apk classes*.dex)
"$BUILD_TOOLS/zipalign" -f 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"
"$BUILD_TOOLS/apksigner" sign --ks "$KEYSTORE" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:PHONE_MIRROR_KEYSTORE_PASSWORD --key-pass env:PHONE_MIRROR_KEYSTORE_PASSWORD \
  --out "$APK" "$OUT/app-aligned.apk"
"$BUILD_TOOLS/apksigner" verify "$APK"

printf 'Built: %s\n' "$APK"
