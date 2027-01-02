#!/bin/bash
set -euo pipefail

scale=0
if [[ "${1:-}" == "--scale" ]]; then
    scale=1
    shift
fi

here=$(cd -- "$(dirname -- "$0")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

xcrun --sdk macosx swiftc -D DISK_CLEANUP_TESTS -module-cache-path "$scratch/module-cache" "$@" \
    "$here"/../Submarine/{WireEncoding,Invitation,CloudCrypto,GroupWire,PublicGroupJoin,CloudWire,DiskAPI,ChatStore,CloudSync,AttachmentVault,ProfileArchive,MusicTempo,ConversationPetState}.swift \
    "$here/ChatRecovery.swift" "$here/PacketCleanup.swift" -o "$scratch/chat-recovery"
if (( scale )); then
    for count in 10000 100000 200000; do
        "$scratch/chat-recovery" "$scratch" seed "$count"
        "$scratch/chat-recovery" "$scratch" measure "$count"
    done
else
    "$scratch/chat-recovery" "$scratch"
fi
