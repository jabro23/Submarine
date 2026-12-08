#!/bin/sh
set -eu
service=/etc/init.d/submarine_push
if [ -f "$service" ] && grep -Fq 'Submarine RTDB Relay v2' "$service"; then
    "$service" stop
    "$service" disable
    rm "$service"
fi
echo 'Service removed. Configuration, private credentials and SQLite state were retained.'
