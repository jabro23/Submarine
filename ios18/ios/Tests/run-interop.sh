#!/bin/bash
set -euo pipefail

# Set TINK_CLASSPATH to the Tink 1.24.0 JVM jar and its runtime dependencies.
# Set SERIALIZATION_CLASSPATH to kotlinx-serialization core and JSON 1.8.0 JVM jars.
# KOTLIN_HOME must point to a Kotlin 2.1.20 distribution.
: "${TINK_CLASSPATH:?}"
: "${SERIALIZATION_CLASSPATH:?}"
: "${KOTLIN_HOME:?}"
here=$(cd -- "$(dirname -- "$0")" && pwd)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

android="$here/../../app/src/main/java/app/submarine/core"
python3 - "$android/Models.kt" "$scratch/WireModels.kt" <<'PY'
from pathlib import Path
import re
import sys

source = Path(sys.argv[1]).read_text()

def block(pattern):
    return re.search(pattern, source, re.MULTILINE | re.DOTALL).group()

parts = [
    block(r"^const val DEFAULT_PORT[^\n]*"),
    block(r"^fun newId[^\n]*"),
    block(r"^val codec = Json[^\n]*"),
    block(r"^@Serializable data class Attachment\([^\n]*"),
    block(r"^@Serializable data class ReplyReference\([^\n]*"),
    block(r"^@Serializable enum class Kind[^\n]*"),
    block(r"^@Serializable data class Event\(.*?^\)"),
    block(r"^@Serializable data class Invitation\([^\n]*"),
    block(r"^@Serializable data class Packet\(.*?val macros:MacroPublication\?=null\)"),
]
Path(sys.argv[2]).write_text("""package app.submarine.core
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
@Serializable class CallSignal
@Serializable class MacroPublication
""" + "\n".join(parts))
PY

classpath="$TINK_CLASSPATH:$SERIALIZATION_CLASSPATH"
"$KOTLIN_HOME/bin/kotlinc" -nowarn -classpath "$classpath" -include-runtime \
    -Xplugin="$KOTLIN_HOME/lib/kotlinx-serialization-compiler-plugin.jar" \
    "$android/InvitationLinks.kt" "$scratch/WireModels.kt" "$here/AndroidInterop.kt" -d "$scratch/interop.jar"
xcrun --sdk macosx swiftc -module-cache-path "$scratch/module-cache" "$@" \
    "$here"/../Submarine/{WireEncoding,Invitation,CloudCrypto,GroupWire,PublicGroupJoin,CloudWire}.swift \
    "$here/SwiftInterop.swift" -o "$scratch/swift-interop"
kotlin_test() { "${JAVA_HOME:+$JAVA_HOME/bin/}java" -cp "$scratch/interop.jar:$classpath" app.submarine.core.AndroidInteropKt "$1" "$scratch"; }
kotlin_test invitations
"$scratch/swift-interop" invitations "$scratch"
kotlin_test packet
"$scratch/swift-interop" packet "$scratch"
kotlin_test verify


openssl ecparam -name prime256v1 -genkey -noout -out "$scratch/root.pem"
openssl ecparam -name prime256v1 -genkey -noout -out "$scratch/leaf.pem"
openssl ecparam -name prime256v1 -genkey -noout -out "$scratch/unrelated.pem"
openssl pkey -in "$scratch/root.pem" -pubout -outform DER -out "$scratch/root.der"
openssl pkey -in "$scratch/unrelated.pem" -pubout -outform DER -out "$scratch/unrelated.der"
openssl req -new -x509 -sha256 -key "$scratch/root.pem" -subj /CN=Submarine -days 2 -out "$scratch/root.crt"
openssl req -new -key "$scratch/leaf.pem" -subj '/CN=Submarine Profile Transfer v1' -out "$scratch/leaf.csr"
openssl x509 -req -sha256 -in "$scratch/leaf.csr" -CA "$scratch/root.crt" -CAkey "$scratch/root.pem"     -set_serial 1 -days 1 -outform DER -out "$scratch/leaf.der"
"$scratch/swift-interop" delegate "$scratch"
