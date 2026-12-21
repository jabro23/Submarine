#!/bin/bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
root=$(cd "$here/../.." && pwd)
: "${CARGO_TARGET_DIR:=$here/target}"
export CARGO_TARGET_DIR IPHONEOS_DEPLOYMENT_TARGET=18.0
if [[ "${1:-}" != --package-only ]]; then
  for target in aarch64-apple-ios x86_64-apple-ios aarch64-apple-ios-sim; do
    cargo build --manifest-path "$here/Cargo.toml" --locked --release --target "$target"
  done
fi
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT
make_framework() {
  local directory="$1" platform="$2"
  mkdir -p "$directory/Headers" "$directory/Modules"
  cp "$here/include/SubmarineYgg.h" "$directory/Headers/"
  cat > "$directory/Modules/module.modulemap" <<'MODULE'
framework module SubmarineYgg {
    umbrella header "SubmarineYgg.h"
    export *
    module * { export * }
}
MODULE
  cat > "$directory/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleExecutable</key><string>SubmarineYgg</string>
<key>CFBundleIdentifier</key><string>app.submarine.ygg</string>
<key>CFBundleName</key><string>SubmarineYgg</string>
<key>CFBundlePackageType</key><string>FMWK</string>
<key>CFBundleVersion</key><string>1</string>
<key>CFBundleShortVersionString</key><string>1.0</string>
<key>MinimumOSVersion</key><string>18.0</string>
<key>CFBundleSupportedPlatforms</key><array><string>$platform</string></array>
</dict></plist>
PLIST
}
mkdir -p "$stage/device" "$stage/simulator"
device="$stage/device/SubmarineYgg.framework"
simulator="$stage/simulator/SubmarineYgg.framework"
make_framework "$device" iPhoneOS
make_framework "$simulator" iPhoneSimulator
cp "$CARGO_TARGET_DIR/aarch64-apple-ios/release/libsubmarine_ygg.a" "$device/SubmarineYgg"
xcrun lipo -create "$CARGO_TARGET_DIR/x86_64-apple-ios/release/libsubmarine_ygg.a" \
    "$CARGO_TARGET_DIR/aarch64-apple-ios-sim/release/libsubmarine_ygg.a" -output "$simulator/SubmarineYgg"
xcodebuild -create-xcframework -framework "$device" -framework "$simulator" -output "$stage/SubmarineYgg.xcframework"
mkdir -p "$root/ios/YggBridge"
# Replace only the generated XCFramework after all architectures have built successfully.
rm -rf "$root/ios/YggBridge/SubmarineYgg.xcframework"
cp -R "$stage/SubmarineYgg.xcframework" "$root/ios/YggBridge/"
