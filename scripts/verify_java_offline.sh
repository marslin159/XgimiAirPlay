#!/usr/bin/env bash
# Offline verification script: compiles all Android XML resources (aapt2), Java sources (javac),
# DEX bytecode (d8), builds & signs a Java-layer preview APK, and executes JVM unit tests.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SDK="${ANDROID_HOME:-/opt/android-sdk}"
BUILD_TOOLS="${SDK}/build-tools/35.0.0"
ANDROID_JAR="${SDK}/platforms/android-35/android.jar"

OUT_DIR="${ROOT_DIR}/build_offline"
rm -rf "${OUT_DIR}"
mkdir -p "${OUT_DIR}/res_compiled" "${OUT_DIR}/gen" "${OUT_DIR}/classes" "${OUT_DIR}/dex" "${OUT_DIR}/test_classes"

echo "==> [1/5] Compiling Android resources with aapt2..."
"${BUILD_TOOLS}/aapt2" compile --dir "${ROOT_DIR}/app/src/main/res" -o "${OUT_DIR}/res_compiled/res.zip"

echo "==> [2/5] Linking resources & generating R.java..."
"${BUILD_TOOLS}/aapt2" link \
    -o "${OUT_DIR}/unsigned.apk" \
    -I "${ANDROID_JAR}" \
    --manifest "${ROOT_DIR}/app/src/main/AndroidManifest.xml" \
    --java "${OUT_DIR}/gen" \
    --min-sdk-version 24 \
    --target-sdk-version 34 \
    --version-code 1 \
    --version-name "1.0.0" \
    "${OUT_DIR}/res_compiled/res.zip"

echo "==> [3/5] Compiling Java sources against android-35..."
find "${ROOT_DIR}/app/src/main/java" "${OUT_DIR}/gen" -name "*.java" > "${OUT_DIR}/sources.txt"
javac --release 11 \
    -classpath "${ANDROID_JAR}" \
    -d "${OUT_DIR}/classes" \
    @"${OUT_DIR}/sources.txt"

echo "==> [4/5] Converting classes to single-DEX with d8 & packaging APK..."
find "${OUT_DIR}/classes" -name "*.class" > "${OUT_DIR}/classes.txt"
"${BUILD_TOOLS}/d8" \
    --min-api 24 \
    --lib "${ANDROID_JAR}" \
    --output "${OUT_DIR}/dex" \
    @"${OUT_DIR}/classes.txt"

(cd "${OUT_DIR}/dex" && zip -q "${OUT_DIR}/unsigned.apk" classes.dex)

"${BUILD_TOOLS}/zipalign" -f 4 "${OUT_DIR}/unsigned.apk" "${OUT_DIR}/aligned.apk"

KEYSTORE="${OUT_DIR}/debug.keystore"
keytool -genkeypair -v \
    -keystore "${KEYSTORE}" \
    -storepass android -keypass android \
    -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=XgimiAirPlay,O=Debug,C=TW" >/dev/null 2>&1

"${BUILD_TOOLS}/apksigner" sign \
    --ks "${KEYSTORE}" \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "${OUT_DIR}/XgimiAirPlay-ui-preview.apk" \
    "${OUT_DIR}/aligned.apk"

"${BUILD_TOOLS}/apksigner" verify "${OUT_DIR}/XgimiAirPlay-ui-preview.apk"
echo "    Signed APK verified: ${OUT_DIR}/XgimiAirPlay-ui-preview.apk ($(du -h "${OUT_DIR}/XgimiAirPlay-ui-preview.apk" | cut -f1))"

echo "==> [5/5] Running pure-Java unit tests..."
javac --release 11 \
    -classpath "${OUT_DIR}/classes:${ANDROID_JAR}" \
    -d "${OUT_DIR}/test_classes" \
    "${ROOT_DIR}/app/src/test/java/com/xgimi/airplay/CoreLogicTest.java"

java -cp "${OUT_DIR}/test_classes:${OUT_DIR}/classes:${ANDROID_JAR}" com.xgimi.airplay.CoreLogicTest

echo ""
echo "✅ Offline Java/Resource/APK verification & unit tests PASSED!"
