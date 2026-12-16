#!/usr/bin/env bash
# Build BTAutoSwitch.app (arm64 + x86_64) next to this script; run the self-test.
set -euo pipefail
cd "$(dirname "$0")"
rm -rf build && mkdir -p build/BTAutoSwitch.app/Contents/MacOS
for arch in arm64 x86_64; do
  swiftc -O -target "$arch-apple-macos12" BTAutoSwitch.swift -o "build/BTAutoSwitch-$arch"
done
lipo -create build/BTAutoSwitch-arm64 build/BTAutoSwitch-x86_64 -output build/BTAutoSwitch.app/Contents/MacOS/BTAutoSwitch
cp Info.plist build/BTAutoSwitch.app/Contents/
codesign --force --sign - build/BTAutoSwitch.app  # ad hoc: enough for a locally installed app
build/BTAutoSwitch.app/Contents/MacOS/BTAutoSwitch --self-test
(cd build && ditto -c -k --keepParent BTAutoSwitch.app BTAutoSwitch.zip)
