#!/usr/bin/env bash
set -euo pipefail
exec 2>&1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
if [[ ! -f secrets/aosp-testkey.p12 ]]; then
    bash scripts/setup-aosp-testkey.sh
fi
# Keep the JVM/JNI namespace com.leaplink.app; only the installed package changes.
bash gradlew --no-daemon --max-workers=4 -PaospTestkey=true \
    -PappId=com.tencent.qqmusiccar -Pabis=arm64-v8a \
    -PoalVersionName=0.3.8-c10-usb -PoalVersionCode=2003080000 \
    :app:assembleDebug "$@"
mkdir -p dist
cp app/build/outputs/apk/debug/app-debug.apk dist/LeapLink-C10-0.3.8-usb-aosp-testkey-arm64.apk
BUILD_TOOLS="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
APK="dist/LeapLink-C10-0.3.8-usb-aosp-testkey-arm64.apk"
"$BUILD_TOOLS/apksigner" verify --verbose --print-certs "$APK" | tee dist/signature.txt
grep -Fq "Signer #1 certificate SHA-256 digest: a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc" dist/signature.txt
"$BUILD_TOOLS/aapt" dump badging "$APK" > dist/apk-info.txt
grep -Fq "package: name='com.tencent.qqmusiccar'" dist/apk-info.txt
grep -Fq "native-code: 'arm64-v8a'" dist/apk-info.txt
sha256sum "$APK" | tee dist/SHA256SUMS
