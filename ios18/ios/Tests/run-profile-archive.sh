#!/bin/bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
xcrun --sdk macosx swiftc -module-cache-path "$scratch/module-cache" "$@" \
    "$here"/../Submarine/{WireEncoding,Invitation,CloudCrypto,GroupWire,PublicGroupJoin,CloudWire,DiskAPI,ChatStore,CloudSync,AttachmentVault,ProfileArchive}.swift \
    "$here/ProfileArchiveTests.swift" -o "$scratch/profile-archive-tests"
"$scratch/profile-archive-tests"
