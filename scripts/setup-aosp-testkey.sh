#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
KEY_DIR="$ROOT/secrets"
AOSP_SECURITY="https://android.googlesource.com/platform/build/+/android-14.0.0_r1/target/product/security"
EXPECTED_SHA256="a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc"
mkdir -p "$KEY_DIR"
for name in testkey.pk8 testkey.x509.pem; do
    curl --fail --silent --show-error --location --retry 3 \
        "$AOSP_SECURITY/$name?format=TEXT" | base64 --decode > "$KEY_DIR/$name"
done
actual="$(openssl x509 -in "$KEY_DIR/testkey.x509.pem" -outform DER | sha256sum | cut -d' ' -f1)"
if [[ "$actual" != "$EXPECTED_SHA256" ]]; then
    echo "Unexpected AOSP testkey certificate: $actual" >&2
    exit 1
fi
openssl pkcs8 -inform DER -in "$KEY_DIR/testkey.pk8" -nocrypt -out "$KEY_DIR/testkey.pem"
openssl pkcs12 -export -in "$KEY_DIR/testkey.x509.pem" -inkey "$KEY_DIR/testkey.pem" \
    -name aosp-testkey -out "$KEY_DIR/aosp-testkey.p12" -passout pass:android
echo "AOSP testkey ready; certificate SHA-256: $actual"
