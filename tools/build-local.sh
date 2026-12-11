#!/usr/bin/env bash
# Build a prototype APK with a local Android SDK, Android Studio, and ONNX Runtime AAR.
set -euo pipefail
: "${ANDROID_SDK_ROOT:?Set ANDROID_SDK_ROOT to the installed Android SDK}"
: "${STUDIO_ROOT:?Set STUDIO_ROOT to the installed Android Studio}"
: "${ONNXRUNTIME_AAR:?Set ONNXRUNTIME_AAR to the ONNX Runtime Android 1.27.0 AAR}"
: "${1:?Pass a writable directory for build files and the debug APK}"
project="$(cd "$(dirname "$0")/.." && pwd)"
mkdir -p "$1"
build="$(cd "$1" && pwd)"
stage="$(mktemp -d "$build/package.XXXXXX")"
trap 'find "$stage" -depth -delete' EXIT
tools="$ANDROID_SDK_ROOT/build-tools/${ANDROID_BUILD_TOOLS:-35.0.0}"
android="$ANDROID_SDK_ROOT/platforms/${ANDROID_PLATFORM:-android-36}/android.jar"
target="${ANDROID_LOCAL_TARGET:-36}"
export JAVA_HOME="$STUDIO_ROOT/jbr"
export PATH="$JAVA_HOME/bin:$PATH"
kotlin="$STUDIO_ROOT/plugins/Kotlin/kotlinc"
main="$project/app/src/main"

mkdir -p "$stage/dex" "$stage/native" "$stage/apk/lib"
unzip -q "$ONNXRUNTIME_AAR" classes.jar 'jni/*/*.so' -d "$stage/native"
cp -R "$stage/native/jni/." "$stage/apk/lib/"
sed -e '1s/<manifest /<manifest package="org.guitarcompanion" /' \
    -e 's/<application /<application android:extractNativeLibs="true" /' \
    "$main/AndroidManifest.xml" > "$stage/AndroidManifest.xml"
"$tools/aapt2" compile --dir "$main/res" -o "$stage/resources.zip"
"$tools/aapt2" link -I "$android" --manifest "$stage/AndroidManifest.xml" -A "$main/assets" \
    --min-sdk-version 29 --target-sdk-version "$target" --version-code 14 --version-name 0.7.1 \
    -o "$stage/unsigned.apk" "$stage/resources.zip"
"$kotlin/bin/kotlinc" "$main/java" -classpath "$android:$stage/native/classes.jar" -jvm-target 1.8 -include-runtime \
    -d "$stage/classes.jar"
"$tools/d8" --lib "$android" --min-api 29 --output "$stage/dex" "$stage/classes.jar" "$stage/native/classes.jar"
(cd "$stage/dex" && zip -q "$stage/unsigned.apk" ./*.dex)
(cd "$stage/apk" && zip -q -r "$stage/unsigned.apk" lib)
"$tools/zipalign" -f 4 "$stage/unsigned.apk" "$stage/aligned.apk"
if [[ ! -f "$build/debug.jks" ]]; then
    keytool -genkeypair -keystore "$build/debug.jks" -storepass android -keypass android \
        -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
        -dname 'CN=Android Debug,O=Android,C=US'
fi
"$tools/apksigner" sign --ks "$build/debug.jks" --ks-pass pass:android --v4-signing-enabled false \
    --out "$build/LeadGuitarCompanion-debug.apk" "$stage/aligned.apk"
"$tools/apksigner" verify --verbose "$build/LeadGuitarCompanion-debug.apk"
