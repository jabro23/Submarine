#!/bin/bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
xcrun --sdk macosx swiftc -module-cache-path "$scratch/module-cache" "$@" \
    "$here"/../Submarine/{WireEncoding,Invitation,CloudCrypto,GroupWire,PublicGroupJoin,CloudWire,DiskAPI,ChatStore,CloudSync,AttachmentVault,ProfileArchive}.swift \
    "$here/AttachmentVaultTests.swift" -o "$scratch/vault-tests"
"$scratch/vault-tests" "$scratch"
if [[ -n "${TINK_CLASSPATH:-}" ]]; then
    "${JAVA_HOME:+$JAVA_HOME/bin/}javac" -cp "$TINK_CLASSPATH" -d "$scratch" "$here/AttachmentVaultInterop.java"
    "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$scratch:$TINK_CLASSPATH" AttachmentVaultInterop "$scratch"
    "$scratch/vault-tests" "$scratch"
fi
