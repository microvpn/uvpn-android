# SPDX-License-Identifier: MPL-2.0
# Copyright (C) 2026 Clavenza Srl
#
# lib-device.sh — real-device mode for the e2e scripts (sourced).
#
# With UVPN_DEVICE=<adb serial> a script drives that phone instead of
# booting the emulator.  The test servers still run in the script's
# unprivileged namespace; the phone reaches them at the host's address on
# its network (UVPN_HOST_ADDR, else the host's source address towards the
# phone's wlan0), through udp-relay.py, and adb inside the namespace reaches
# the host's adb server through socat.  Both relays cross the namespace
# boundary over Unix sockets in a private directory.
#
# Set DEVICE_PORTS (the servers' UDP ports) before device_run_unshared.

SERVER_ADDR=10.0.2.2        # the emulator's alias for the namespace loopback
if [ -n "${UVPN_DEVICE:-}" ]; then
    export ANDROID_SERIAL="$UVPN_DEVICE"
    SERVER_ADDR="${UVPN_HOST_ADDR:-}"
fi
DEVICE_PIDS=""

on_emulator() { [ -z "${UVPN_DEVICE:-}" ]; }

# Outside the namespace: start the host halves of the relays, run "$@" (the
# script and its arguments) in the namespace, then stop them.  Never returns.
device_run_unshared() {
    local adb="${ANDROID_HOME:-$HOME/Android/Sdk}/platform-tools/adb"
    local relay dir phone rc pids

    relay="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/udp-relay.py"
    command -v socat >/dev/null || { echo "[device] ERROR: socat missing"; exit 1; }
    "$adb" -s "$UVPN_DEVICE" get-state >/dev/null 2>&1 \
        || { echo "[device] ERROR: $UVPN_DEVICE is not attached"; exit 1; }
    if [ -z "${UVPN_HOST_ADDR:-}" ]; then
        phone=$("$adb" -s "$UVPN_DEVICE" shell ip -4 -o addr show wlan0 \
            | awk '{print $4}' | cut -d/ -f1 | head -1)
        [ -n "$phone" ] && UVPN_HOST_ADDR=$(ip -4 route get "$phone" \
            | sed -n 's/.* src \([0-9.]*\).*/\1/p')
    fi
    [ -n "${UVPN_HOST_ADDR:-}" ] \
        || { echo "[device] ERROR: no host address for the phone (set UVPN_HOST_ADDR)"; exit 1; }
    echo "[device] $UVPN_DEVICE reaches the test servers at $UVPN_HOST_ADDR (UDP $DEVICE_PORTS)"

    dir=$(mktemp -d /tmp/uvpn-device-XXXXXX)
    socat UNIX-LISTEN:"$dir/adb",fork TCP:127.0.0.1:5037 & pids=$!
    # shellcheck disable=SC2086
    python3 "$relay" host "$dir" $DEVICE_PORTS & pids="$pids $!"
    # a failing run must not end this shell (set -e) before the relays stop
    rc=0
    UVPN_HOST_ADDR="$UVPN_HOST_ADDR" UVPN_DEVICE_DIR="$dir" UVPN_TEST_UNSHARED=1 \
        unshare -r -m -n bash "$@" || rc=$?
    # shellcheck disable=SC2086
    kill $pids 2>/dev/null
    rm -rf "$dir"
    exit $rc
}

# Inside the namespace, once lo is up: the namespace halves of the relays.
device_setup() {
    on_emulator && return 0
    local relay
    relay="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/udp-relay.py"
    socat TCP-LISTEN:5037,bind=127.0.0.1,reuseaddr,fork \
        UNIX-CONNECT:"$UVPN_DEVICE_DIR/adb" & DEVICE_PIDS=$!
    # shellcheck disable=SC2086
    python3 "$relay" ns "$UVPN_DEVICE_DIR" $DEVICE_PORTS & DEVICE_PIDS="$DEVICE_PIDS $!"
    sleep 0.5
}

device_cleanup() {
    # shellcheck disable=SC2086
    [ -n "$DEVICE_PIDS" ] && kill $DEVICE_PIDS 2>/dev/null
    return 0
}
