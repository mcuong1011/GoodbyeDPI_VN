#!/bin/bash
# Builds GoodbyeDPI-VN.apk with the Android SDK command-line tools (no Gradle needed).
# Requires: JDK 17+ (javac on PATH), Android SDK with build-tools and the platform below.
set -euo pipefail
cd "$(dirname "$0")"

platform=${ANDROID_PLATFORM:-android-36}
build_tools=${ANDROID_BUILD_TOOLS:-37.0.0}
min_sdk=29 # VpnService.Builder.setHttpProxy needs Android 10
target_sdk=36
version_code=1
version_name=1.0

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
if [ -z "$sdk" ]; then
    for candidate in "$HOME/Library/Android/sdk" "$HOME/Android/Sdk"; do
        if [ -d "$candidate" ]; then sdk=$candidate; break; fi
    done
fi
bt="$sdk/build-tools/$build_tools"
android_jar="$sdk/platforms/$platform/android.jar"
if [ ! -x "$bt/aapt2" ] || [ ! -f "$android_jar" ]; then
    echo "Android SDK not found. Install with:" >&2
    echo "  sdkmanager \"build-tools;$build_tools\" \"platforms;$platform\"" >&2
    echo "and set ANDROID_HOME if the SDK is not in ~/Library/Android/sdk." >&2
    exit 1
fi
command -v javac >/dev/null || { echo 'javac (JDK 17+) is required.' >&2; exit 1; }

work=$(mktemp -d "${TMPDIR:-/tmp}/goodbyedpi-android.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/tests" "$work/classes" "$work/dex" "$work/assets"

echo "Running core tests…"
javac --release 11 -d "$work/tests" src/vn/goodbyedpi/core/*.java tests/vn/goodbyedpi/core/CoreTests.java
java -cp "$work/tests" vn.goodbyedpi.core.CoreTests

echo "Compiling resources…"
cp ../macos/steam-hosts.txt "$work/assets/steam-hosts.txt"
"$bt/aapt2" compile --dir res -o "$work/res.zip"
"$bt/aapt2" link -I "$android_jar" --manifest AndroidManifest.xml -A "$work/assets" \
    --min-sdk-version "$min_sdk" --target-sdk-version "$target_sdk" \
    --version-code "$version_code" --version-name "$version_name" \
    -o "$work/app.unaligned.apk" "$work/res.zip"

echo "Compiling Java and dexing…"
javac --release 11 -nowarn -classpath "$android_jar" -d "$work/classes" $(find src -name '*.java')
"$bt/d8" --release --min-api "$min_sdk" --lib "$android_jar" --output "$work/dex" \
    $(find "$work/classes" -name '*.class')
(cd "$work/dex" && zip -q -X "$work/app.unaligned.apk" classes.dex)

echo "Aligning and signing…"
"$bt/zipalign" -p -f 4 "$work/app.unaligned.apk" "$work/app.aligned.apk"
keystore=${ANDROID_KEYSTORE:-$HOME/.android/debug.keystore}
export ANDROID_KEYSTORE_PASS=${ANDROID_KEYSTORE_PASS:-android}
key_alias=${ANDROID_KEY_ALIAS:-androiddebugkey}
if [ ! -f "$keystore" ]; then
    echo "Creating the standard Android debug key at $keystore"
    mkdir -p "$(dirname "$keystore")"
    keytool -genkeypair -keystore "$keystore" -storepass "$ANDROID_KEYSTORE_PASS" \
        -keypass "$ANDROID_KEYSTORE_PASS" -alias "$key_alias" -keyalg RSA -keysize 2048 \
        -validity 10000 -dname 'CN=Android Debug,O=Android,C=US' >/dev/null
fi
output="$(cd .. && pwd)/GoodbyeDPI-VN.apk"
"$bt/apksigner" sign --ks "$keystore" --ks-pass env:ANDROID_KEYSTORE_PASS \
    --key-pass env:ANDROID_KEYSTORE_PASS --ks-key-alias "$key_alias" \
    --out "$output" "$work/app.aligned.apk"
"$bt/apksigner" verify "$output"
rm -f "$output.idsig"
echo "Built: $output"
