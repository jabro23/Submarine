#!/bin/bash
set -euo pipefail

cd "$(dirname "$0")"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
destination="${1:-$PWD/SubmarineXWing.xcframework}"
mkdir -p "$work/headers"
cat > "$work/headers/SubmarineXWing.h" <<'HEADER'
#include <stdint.h>

int submarine_xwing_generate(uint8_t *out, int capacity);
int submarine_xwing_public(uint8_t *key, int keySize, uint8_t *out, int capacity);
int submarine_xwing_check(uint8_t *key, int keySize);
int submarine_xwing_crypt(int encrypt, uint8_t *key, int keySize, uint8_t *context, int contextSize,
                         uint8_t *payload, int payloadSize, uint8_t *out, int capacity);
HEADER
cat > "$work/headers/module.modulemap" <<'MODULE'
module SubmarineXWing {
    header "SubmarineXWing.h"
    export *
}
MODULE

build_slice() {
    local sdk="$1" arch="$2" goarch="$3" suffix="$4" library="$5"
    local sdk_path
    sdk_path=$(xcrun --sdk "$sdk" --show-sdk-path)
    CGO_ENABLED=1 GOOS=ios GOARCH="$goarch" \
        CC="$(xcrun --sdk "$sdk" --find clang)" \
        CGO_CFLAGS="-target ${arch}-apple-ios18.0${suffix} -isysroot $sdk_path" \
        CGO_LDFLAGS="-target ${arch}-apple-ios18.0${suffix} -isysroot $sdk_path" \
        go build -mod=readonly -trimpath -ldflags="-s -w" -buildmode=c-archive -o "$library" .
}

build_slice iphoneos arm64 arm64 '' "$work/libSubmarineXWing.a"
build_slice iphonesimulator arm64 arm64 -simulator "$work/simulator-arm64.a"
build_slice iphonesimulator x86_64 amd64 -simulator "$work/simulator-x86_64.a"
mkdir -p "$work/simulator"
xcrun lipo -create "$work/simulator-arm64.a" "$work/simulator-x86_64.a" -output "$work/simulator/libSubmarineXWing.a"
xcodebuild -create-xcframework \
    -library "$work/libSubmarineXWing.a" -headers "$work/headers" \
    -library "$work/simulator/libSubmarineXWing.a" -headers "$work/headers" \
    -output "$work/SubmarineXWing.xcframework"
mkdir -p "$(dirname "$destination")"
ditto "$work/SubmarineXWing.xcframework" "$destination"
