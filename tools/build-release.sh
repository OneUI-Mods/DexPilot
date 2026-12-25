#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tools="${ANDROID_HOME:-$HOME/Library/Android/sdk}/build-tools/37.0.0"
umask 077
mkdir -p .signing dist
test ! -f .signing/release.keystore || test -s .signing/password
test ! -f .signing/password || test -s .signing/release.keystore
if [ ! -f .signing/release.keystore ]; then
  export JAVA_HOME="$(/usr/libexec/java_home -v 27)"
  pending="$(mktemp -d .signing/new.XXXXXXXX)"
  trap 'rm -f "$pending/password" "$pending/release.keystore"; rmdir "$pending"' EXIT
  openssl rand -hex 32 >"$pending/password"
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$pending/release.keystore" \
    -storetype PKCS12 -alias install-optimization-release -keyalg RSA -keysize 3072 \
    -validity 10000 -dname 'CN=DexPilot' \
    -storepass:file "$pending/password"
  mv "$pending/release.keystore" .signing/release.keystore
  mv "$pending/password" .signing/password
  rmdir "$pending"
  trap - EXIT
fi
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease "$@"
config=app/build/outputs/apk/release
version="$(jq -er '.elements[0].versionName' "$config/output-metadata.json")"
name="DexPilot-$version-release.apk"
stage="$(mktemp -d)"
trap 'rm -f "$stage/aligned.apk"; rmdir "$stage"' EXIT
"$tools/zipalign" -P 16 -f 4 "$config/app-release-unsigned.apk" "$stage/aligned.apk"
"$tools/apksigner" sign --ks .signing/release.keystore --ks-key-alias install-optimization-release \
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
    --ks-pass file:.signing/password --debuggable-apk-permitted false \
    --out "dist/$name" "$stage/aligned.apk"
"$tools/zipalign" -c -P 16 4 "dist/$name"
"$tools/apksigner" verify --verbose --print-certs "dist/$name" > "dist/DexPilot-$version-signature.txt"
(cd dist && shasum -a 256 "$name" > "SHA256SUMS-$version.txt")
printf '%s\n' "dist/$name"
