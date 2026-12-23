#!/bin/sh
# Builds pavlok-bridge.apk with SDK command-line tools only (no Gradle).
# Run on pascal: ./build.sh   (expects ~/android-sdk)
#
# The keystore password is never written in this script. Export it first:
#   PAVLOK_KEYSTORE_PASSWORD=<password> ./build.sh
# The script aborts before doing anything if the variable is unset/empty.
set -eu
cd "$(dirname "$0")"

: "${PAVLOK_KEYSTORE_PASSWORD:?set PAVLOK_KEYSTORE_PASSWORD to the bridge.keystore password}"

SDK="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
BT="$SDK/build-tools/36.0.0"
AJAR="$SDK/platforms/android-34/android.jar"
[ -x "$BT/aapt2" ] || { echo "aapt2 not found under $BT" >&2; exit 1; }
[ -f "$AJAR" ] || { echo "android.jar not found: $AJAR" >&2; exit 1; }

rm -rf build
mkdir -p build/classes build/dex

# Signing key lives in the project root, NOT in build/: it must stay identical
# across builds or Android refuses in-place updates (signature mismatch).
# The keystore itself is never committed to the repository.
if [ ! -f bridge.keystore ]; then
  keytool -genkeypair -keystore bridge.keystore -storepass "$PAVLOK_KEYSTORE_PASSWORD" \
    -keypass "$PAVLOK_KEYSTORE_PASSWORD" -alias bridge -keyalg RSA -keysize 2048 \
    -validity 10000 -dname "CN=Pavlok Bridge, O=duxca" >/dev/null 2>&1
fi

javac -source 17 -target 17 -cp "$AJAR" -d build/classes \
  $(find src -name '*.java')

"$BT/d8" --lib "$AJAR" --output build/dex \
  $(find build/classes -name '*.class')

"$BT/aapt2" link -o build/app-unsigned.apk -I "$AJAR" \
  --manifest AndroidManifest.xml --min-sdk-version 31 --target-sdk-version 34

( cd build/dex && zip -q ../app-unsigned.apk classes.dex )

"$BT/zipalign" -f -p 4 build/app-unsigned.apk build/app-aligned.apk

"$BT/apksigner" sign --ks bridge.keystore --ks-pass "pass:$PAVLOK_KEYSTORE_PASSWORD" \
  --key-pass "pass:$PAVLOK_KEYSTORE_PASSWORD" --out pavlok-bridge.apk build/app-aligned.apk

"$BT/apksigner" verify pavlok-bridge.apk
ls -l pavlok-bridge.apk
