#!/usr/bin/env bash
# Gera um APK LeapLink por application ID para testar a whitelist da central C10.
# Os IDs vêm dos APKs da comunidade que instalam no C10.
#
# Uso: bash scripts/build-c10-variants.sh [debug|release]
set -euo pipefail
exec 2>&1
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

BUILD_TYPE="${1:-release}"
shift 2>/dev/null || true
VERSION_NAME="0.3.8d-c10-usb"
# versionCode alto: os mods da comunidade com a mesma testkey têm versionCode até
# ~858 milhões. Com um valor maior, instalar por cima deles é atualização, não
# downgrade, e a falha não se confunde com recusa da whitelist.
VERSION_CODE=2003080000

APP_IDS=(
    com.tencent.qqmusiccar          # Opera Mini mod (testkey)
    com.qqgame.hlddz                # Allplay mod (testkey)
    com.ximalaya.ting.android.car   # ContraCam mod (testkey)
    com.leapmotor.webbrowser        # Libremotor (certificado próprio)
    cn.xuexi.android                # Mi Browser mod (testkey)
    com.baidu.haokan                # UC Browser mod (testkey)
    com.baidu.BaiduMap              # Waze mod (testkey)
    net.vonforst.evmap              # AutoPlay/Carlink (certificado próprio)
    cn.manstep.phonemirrorBox       # BoxHelper/AutoKit (certificado próprio)
)

# Override opcional: `build-c10-variants.sh <debug|release> <appId...>` compila
# só os IDs passados. Sem IDs, compila a lista inteira (comportamento padrão).
if [[ "$#" -gt 0 ]]; then
    APP_IDS=("$@")
fi

if [[ ! -f secrets/aosp-testkey.p12 ]]; then
    bash scripts/setup-aosp-testkey.sh
fi

# Token do envio de diagnóstico (leapbrasil.club). Sem ele o APK sai com token
# vazio e todo envio dá 401 — proposital para builds de fora, ruim para os testadores.
LOG_TOKEN_ARG=()
if [[ -f secrets/leaplog-token.txt ]]; then
    LOG_TOKEN_ARG=(-PleapLogToken="$(tr -d '[:space:]' < secrets/leaplog-token.txt)")
else
    echo "AVISO: secrets/leaplog-token.txt ausente — o envio de diagnóstico vai dar 401"
fi

BUILD_TOOLS="${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0"
OUT="dist/whitelist"
mkdir -p "$OUT"
TASK=":app:assemble${BUILD_TYPE^}"

for APP_ID in "${APP_IDS[@]}"; do
    echo "=== $APP_ID ($BUILD_TYPE) ==="
    bash gradlew --no-daemon --max-workers=4 -PaospTestkey=true \
        -PappId="$APP_ID" -Pabis=arm64-v8a \
        -PoalVersionName="$VERSION_NAME" -PoalVersionCode="$VERSION_CODE" "${LOG_TOKEN_ARG[@]}" \
        "$TASK" :app:testDebugUnitTest :app:lintRelease
    SRC="app/build/outputs/apk/$BUILD_TYPE/app-$BUILD_TYPE.apk"
    APK="$OUT/LeapLink-$VERSION_NAME-$APP_ID.apk"
    cp "$SRC" "$APK"
    "$BUILD_TOOLS/apksigner" verify --print-certs "$APK" > "$APK.signature.txt"
    grep -Fq "Signer #1 certificate SHA-256 digest: a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc" "$APK.signature.txt"
    "$BUILD_TOOLS/aapt" dump badging "$APK" > "$APK.badging.txt"
    grep -Fq "package: name='$APP_ID'" "$APK.badging.txt"
    grep -Fq "native-code: 'arm64-v8a'" "$APK.badging.txt"
    grep -Fq "sdkVersion:'30'" "$APK.badging.txt"
    "$BUILD_TOOLS/zipalign" -c -P 16 4 "$APK"
done

(cd "$OUT" && sha256sum ./*.apk | tee SHA256SUMS)
ls -la "$OUT"
