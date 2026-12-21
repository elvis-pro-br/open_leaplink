#!/usr/bin/env bash
set -euo pipefail
# Keep native tool warnings as plain log output in Windows PowerShell.
exec 2>&1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
# Windows checkouts may have CRLF in the inherited Gradle wrapper.
sed -i 's/\r$//' "$ROOT/gradlew"
TOOLS_DIR="${LEAPLINK_TOOLS_DIR:-/var/tmp/leaplink-tools}"
export ANDROID_HOME="${ANDROID_HOME:-$TOOLS_DIR/android-sdk}"
export ANDROID_NDK_HOME="$ANDROID_HOME/ndk/28.2.13676358"
export PATH="$ANDROID_HOME/cmake/3.22.1/bin:$PATH"
mkdir -p "$TOOLS_DIR" "$ANDROID_HOME/cmdline-tools" "$ROOT/external"

# sdkmanager e o Gradle precisam de um JDK 17. Ambientes WSL recém-criados (ou
# após limpeza de /var/tmp) podem não ter Java — instala sob demanda.
if ! command -v java >/dev/null 2>&1; then
    echo "JDK ausente — instalando openjdk-17-jdk-headless..."
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y openjdk-17-jdk-headless
fi
export JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
echo "JAVA_HOME=$JAVA_HOME ($(java -version 2>&1 | head -1))"
if [[ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]]; then
    curl -fSL --retry 3 https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip \
        -o "$TOOLS_DIR/commandlinetools.zip"
    unzip -q -o "$TOOLS_DIR/commandlinetools.zip" -d "$ANDROID_HOME/cmdline-tools"
    mv "$ANDROID_HOME/cmdline-tools/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
fi
SDKMANAGER="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
# yes exits with SIGPIPE after sdkmanager has read the licences.
set +o pipefail
yes | "$SDKMANAGER" --sdk_root="$ANDROID_HOME" --licenses > "$TOOLS_DIR/licenses.log"
set -o pipefail
"$SDKMANAGER" --sdk_root="$ANDROID_HOME" "platforms;android-36" "build-tools;35.0.0" \
    "ndk;28.2.13676358" "cmake;3.22.1" "platform-tools"
AASDK="$ROOT/external/opencardev-aasdk"
if [[ ! -d "$AASDK/.git" ]]; then
    git clone --no-checkout https://github.com/mossyhub/aasdk.git "$AASDK"
fi
git -C "$AASDK" checkout --detach 7211802c7a2d390d2d178cfa873344e7b90c9357
bash "$ROOT/scripts/setup-aosp-testkey.sh"
DEPS="$ROOT/app/src/main/cpp/third_party"
DEPS_ID="aasdk-7211802c7a2d390d2d178cfa873344e7b90c9357-ndk28.2.13676358-boost1.83.0-openssl3.3.2-api30-arm64"
if [[ -f "$DEPS/.leaplink-deps-id" && "$(cat "$DEPS/.leaplink-deps-id")" == "$DEPS_ID" \
    && -f "$DEPS/boost/include/boost/asio.hpp" \
    && -f "$DEPS/openssl/arm64-v8a/lib/libssl.a" \
    && -f "$DEPS/openssl/arm64-v8a/lib/libcrypto.a" \
    && -f "$DEPS/aasdk/arm64-v8a/lib/libaasdk.a" \
    && -f "$DEPS/aasdk/arm64-v8a/lib/libaap_protobuf.a" \
    && -f "$DEPS/aasdk/arm64-v8a/lib/libprotobuf.a" ]]; then
    echo "Using previously built native dependencies: $DEPS_ID"
else
    bash "$ROOT/scripts/setup-ndk-deps.sh"
    bash "$ROOT/scripts/build-openssl-android.sh" arm64-v8a
    bash "$ROOT/scripts/build-aasdk-android.sh" arm64-v8a
    printf '%s\n' "$DEPS_ID" > "$DEPS/.leaplink-deps-id"
fi
g++ -std=c++20 -Wall -Wextra -I"$ROOT/app/src/main/cpp" \
    "$ROOT/app/src/test/native/ev_model_diagnostics_test.cpp" -o "$TOOLS_DIR/ev_model_diagnostics_test"
"$TOOLS_DIR/ev_model_diagnostics_test"
g++ -std=c++20 -Wall -Wextra -I"$ROOT/app/src/main/cpp" \
    "$ROOT/app/src/test/native/c10_video_tiers_test.cpp" -o "$TOOLS_DIR/c10_video_tiers_test"
"$TOOLS_DIR/c10_video_tiers_test"
echo "Native dependencies ready. ANDROID_HOME=$ANDROID_HOME"
