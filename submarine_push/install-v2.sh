#!/bin/sh
set -eu
umask 077
root=/root/submarine_push
service=/etc/init.d/submarine_push
source_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
[ "$(id -u)" = 0 ] || { echo 'Run on OpenWrt as root.' >&2; exit 1; }
test -r "$root/service-account.json" || { echo "Missing $root/service-account.json" >&2; exit 1; }
python3 -B -c 'import requests, sqlite3; from cryptography.hazmat.primitives.asymmetric import x25519, ed25519'
mkdir -p "$root/state"
chmod 700 "$root" "$root/state"
chmod 600 "$root/service-account.json"
for file in relay_v2.py web_push.py relay_transport.py relay_protocol.py relay_state.py push_relay.py pairing_lab.py relay-admin-ssh.py diagnose-v2.py database-v2.rules.json config.example.json; do
    if [ "$source_dir" != "$root" ]; then cp "$source_dir/$file" "$root/$file"; fi
done
if [ ! -e "$root/config.json" ]; then
    python3 - "$root" <<'PY'
import json, pathlib, secrets, sys
root = pathlib.Path(sys.argv[1])
config = json.loads((root / 'config.example.json').read_text())
config['relay_id'] = secrets.token_hex(16)
with (root / 'config.json').open('x') as out:
    json.dump(config, out, indent=2)
PY
fi
python3 -B "$root/relay_v2.py" init > "$root/state/relay-descriptor.next"
mv "$root/state/relay-descriptor.next" "$root/state/relay-descriptor.json"
if [ -e "$service" ] && ! grep -Fq 'Submarine RTDB Relay v2' "$service"; then
    if [ ! -e "$service.pre-v2" ]; then cp "$service" "$service.pre-v2"; fi
    "$service" stop
fi
cp "$source_dir/init.d/submarine_push-v2" "$service"
chmod 755 "$service"
echo 'Installed. Publish the RTDB v2 rules, then enable and start /etc/init.d/submarine_push.'
