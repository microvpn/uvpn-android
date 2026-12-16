#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# emulator-multiserver-e2e-test.sh — uvpn-android "add a server live" e2e
#
# Boots the Android emulator and TWO stock OpenVPN-compatible --server instances in one
# root-mapped user namespace (slirp maps 10.0.2.2 to the namespace loopback,
# where both servers listen on 1194 and 1195).  The app connects profile A
# (server 1), then ADDS profile B (server 2) to the SAME live session via the
# ControlReceiver (no disconnect).  Verifies: the reload keeps A's session,
# B connects, the tun is re-established with BOTH addresses, and the data
# plane works to BOTH servers.  Fully unprivileged.
#
# Usage:  bash scripts/emulator-multiserver-e2e-test.sh

set -euo pipefail

DEVICE_PORTS="1194 1195"
source "$(dirname "$0")/lib-device.sh"

if [ -z "${UVPN_TEST_UNSHARED:-}" ]; then
    unshare -r -m -n true 2>/dev/null \
        || { echo "[ms-e2e] ERROR: cannot create user namespaces"; exit 1; }
    on_emulator || device_run_unshared "$0" "$@"
    export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
    export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
    SDK_PRE="${ANDROID_HOME:-$HOME/Android/Sdk}"
    mkdir -p "$ANDROID_AVD_HOME"
    if [ ! -d "$ANDROID_AVD_HOME/uvpntest.avd" ]; then
        echo "[ms-e2e] Creating AVD..."
        echo no | "$SDK_PRE/cmdline-tools/latest/bin/avdmanager" create avd \
            -n uvpntest -k "system-images;android-35;google_apis;x86_64" \
            --force >/dev/null
    fi
    export UVPN_TEST_UNSHARED=1
    exec unshare -r -m -n bash "$0" "$@"
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$SCRIPT_DIR/.."
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
ADB="$SDK/platform-tools/adb"
EMULATOR="$SDK/emulator/emulator"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
CERTS_DIR="${CERTS_DIR:-$ROOT/external/uvpn/test/certs}"

source "$ROOT/external/uvpn/test/lib-openvpn.sh"
OPENVPN_BIN="$(openvpn_pick "${OPENVPN_BIN:-}" || true)"

BOOT_TIMEOUT=300
CONNECT_TIMEOUT=60

export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
S1_LOG="/tmp/uvpn-ms-s1-$$.log"; S2_LOG="/tmp/uvpn-ms-s2-$$.log"
EMU_LOG="/tmp/uvpn-ms-emu-$$.log"
CONF_A="/tmp/uvpn-ms-a-$$.ovpn"; CONF_B="/tmp/uvpn-ms-b-$$.ovpn"
S1_PID=""; S2_PID=""; EMU_PID=""

cleanup() {
    local rc=$?
    if [ $rc -ne 0 ]; then
        echo "[ms-e2e] ✗ FAILED (exit code $rc)"
        echo; echo "=== app logcat (uvpn) ==="
        timeout 10 "$ADB" logcat -d 2>/dev/null | grep -iE "uvpn|AndroidRuntime|FATAL" | tail -50 || true
        echo; echo "=== server1 log ==="; tail -20 "$S1_LOG" 2>/dev/null || true
        echo; echo "=== server2 log ==="; tail -20 "$S2_LOG" 2>/dev/null || true
    fi
    on_emulator && "$ADB" emu kill >/dev/null 2>&1 || true
    sleep 2
    [ -n "$EMU_PID" ] && kill "$EMU_PID" 2>/dev/null || true
    [ -n "$S1_PID" ] && kill "$S1_PID" 2>/dev/null || true
    [ -n "$S2_PID" ] && kill "$S2_PID" 2>/dev/null || true
    on_emulator && "$ADB" kill-server >/dev/null 2>&1 || true
    [ $rc -eq 0 ] && echo "[ms-e2e] ✓ PASSED"
    rm -f "$S1_LOG" "$S2_LOG" "$EMU_LOG" "$CONF_A" "$CONF_B"
    device_cleanup
    exit $rc
}
trap cleanup EXIT

[ -f "$APK" ] || { echo "[ms-e2e] ERROR: $APK missing (gradle assembleDebug)"; exit 1; }
! on_emulator || [ -x "$EMULATOR" ] || { echo "[ms-e2e] ERROR: emulator not installed"; exit 1; }
[ -n "$OPENVPN_BIN" ] || { echo "[ms-e2e] ERROR: no stock OpenVPN-compatible server >= 2.7.0"; exit 1; }
! on_emulator || { [ -r /dev/kvm ] && [ -w /dev/kvm ]; } || { echo "[ms-e2e] ERROR: /dev/kvm not usable"; exit 1; }
[ -f "$CERTS_DIR/nodeA.crt" ] || bash "$ROOT/external/uvpn/test/gen-certs.sh"

mount -t tmpfs tmpfs /run 2>/dev/null || true
ip link set lo up
device_setup
# A host living behind each server (on the shared loopback), so we can verify
# the client reaches a network the server pushed a route for — the strongest
# source-NAT check, since such a destination is off every tun subnet and its
# packets must carry the server's own assigned address.
ip addr add 172.16.88.1/32 dev lo 2>/dev/null || true
ip addr add 172.16.99.1/32 dev lo 2>/dev/null || true

# one stock --server; $1=tun $2=lport $3=vpn-net $4=server-cert $5=pushed-route $6=log,
# then any further server options
start_server() {
    "$OPENVPN_BIN" \
        --dev "$1" --dev-type tun \
        --proto udp --lport "$2" \
        --server "$3" 255.255.255.0 --topology subnet --dh none \
        --cert "$CERTS_DIR/$4.crt" --key "$CERTS_DIR/$4.key" \
        --peer-fingerprint "$(sed 's/^SHA256://' "$CERTS_DIR/nodeA.fp")" \
        --tls-crypt "$CERTS_DIR/tc.key" \
        --data-ciphers AES-256-GCM \
        --push "route $5 255.255.255.0" \
        --keepalive 2 20 --disable-dco --verb 3 \
        "${@:7}" \
        >>"$6" 2>&1 &
}

echo "[ms-e2e] Starting two --server instances (1194 nodeB / 1195 nodeC)..."
start_server tun0 1194 10.99.0.0 nodeB 172.16.88.0 "$S1_LOG"; S1_PID=$!
# server 2 has a DNS server for one domain only, which Android cannot use,
# and no post-quantum key exchange (as with OpenSSL < 3.5): profile B allows
# a classical one
start_server tun1 1195 10.98.0.0 nodeC 172.16.99.0 "$S2_LOG" \
    --tls-groups X25519 \
    --push "dns server 1 address 10.98.0.53" \
    --push "dns server 1 resolve-domains corp.example"; S2_PID=$!

if on_emulator; then
    echo "[ms-e2e] Booting emulator (headless, KVM)..."
    "$EMULATOR" -avd uvpntest -no-window -no-audio -no-boot-anim \
        -gpu swiftshader_indirect -no-snapshot -wipe-data >"$EMU_LOG" 2>&1 &
    EMU_PID=$!
    "$ADB" start-server >/dev/null 2>&1
    deadline=$(( $(date +%s) + BOOT_TIMEOUT ))
    until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
        [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: boot timeout"; exit 1; }
        kill -0 "$EMU_PID" 2>/dev/null || { echo "[ms-e2e] ERROR: emulator died"; exit 1; }
        sleep 5
    done
    echo "[ms-e2e] Emulator booted."

    # A cold boot (-wipe-data) can leave the radio/data network down for a while
    # after sys.boot_completed, so the first connect would hit "Network is
    # unreachable".  Wait for a default network (Android keeps the default route
    # in a per-network policy table, not /proc/net/route, so ask Connectivity
    # Manager).
    echo "[ms-e2e] Waiting for emulator data network..."
    deadline=$(( $(date +%s) + 240 ))
    until "$ADB" shell dumpsys connectivity 2>/dev/null \
            | grep -qE "Active default network: [0-9]+"; do
        [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: no data network"; exit 1; }
        sleep 3
    done
fi

"$ADB" install -r "$APK" >/dev/null
"$ADB" shell appops set io.uvpn.android ACTIVATE_VPN allow
"$ADB" shell input keyevent KEYCODE_WAKEUP || true
"$ADB" shell wm dismiss-keyguard || true
"$ADB" logcat -c || true

# cert-only profiles (no auth-user-pass -> mergeable); differ by port + server fp
mkprofile() { # $1=port $2=server-fp-node $3=outfile
    cat > "$3" <<EOF
client
dev tun0
remote $SERVER_ADDR $1
peer-fingerprint $(cat "$CERTS_DIR/$2.fp")
keepalive 2 20
<cert>
$(cat "$CERTS_DIR/nodeA.crt")
</cert>
<key>
$(cat "$CERTS_DIR/nodeA.key")
</key>
<tls-crypt>
$(cat "$CERTS_DIR/tc.key")
</tls-crypt>
EOF
}
mkprofile 1194 nodeB "$CONF_A"
mkprofile 1195 nodeC "$CONF_B"

# --- connect profile A --------------------------------------------------- #
echo "[ms-e2e] Connecting profile A (server 1)..."
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.IMPORT --es profile A \
    --es config_b64 "$(base64 -w0 "$CONF_A")" >/dev/null
"$ADB" shell am start -n io.uvpn.android/.MainActivity >/dev/null
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.CONNECT --es profile A >/dev/null

deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
while ! grep -q "Peer Connection Initiated" "$S1_LOG" 2>/dev/null; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: server 1 no handshake"; exit 1; }
    sleep 2
done
deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
until "$ADB" logcat -d 2>/dev/null | grep -q "tun established and attached"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: A never established the tun"; exit 1; }
    sleep 2
done
echo "[ms-e2e] Profile A up (10.99.0.2)."

# --- store profile B, then ADD it to the live session -------------------- #
echo "[ms-e2e] Importing profile B and adding it to the session..."
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.IMPORT --es profile B --ez allow_non_pqc true \
    --es config_b64 "$(base64 -w0 "$CONF_B")" >/dev/null
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.ADD --es profile B >/dev/null

# reload must reconcile without dropping A, and server 2 must connect
deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
while ! grep -q "Peer Connection Initiated" "$S2_LOG" 2>/dev/null; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: server 2 never connected after add"; exit 1; }
    sleep 2
done
echo "[ms-e2e] Server 2 connected."

# B's server, and only it, runs on the classical X25519, with a warning
deadline=$(( $(date +%s) + 10 ))
until "$ADB" logcat -d 2>/dev/null | grep -qi ":1195: WARNING: key exchange x25519, no post-quantum"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: no classical-key-exchange warning for server 2"; exit 1; }
    sleep 1
done
"$ADB" logcat -d | grep -qi ":1194: WARNING: key exchange" \
    && { echo "[ms-e2e] ERROR: server 1 lost its post-quantum key exchange"; exit 1; } || true
echo "[ms-e2e] Server 2 (no ML-KEM) reached with \"Allow non-PQC handshake\"; server 1 stays post-quantum."

"$ADB" logcat -d | grep -q "reload: reconciling topology" \
    || { echo "[ms-e2e] ERROR: reload did not run"; exit 1; }
"$ADB" logcat -d | grep -q "reload: removing" \
    && { echo "[ms-e2e] ERROR: a server was removed during add"; exit 1; } || true
# server 1 must NOT have re-handshaked (its session was kept)
[ "$(grep -c "Peer Connection Initiated" "$S1_LOG")" = 1 ] \
    || { echo "[ms-e2e] ERROR: server 1 session bounced during add"; exit 1; }

# the tun must be re-established routing BOTH servers' subnets
deadline=$(( $(date +%s) + 20 ))
until "$ADB" logcat -d 2>/dev/null | grep "tun re-established" | grep -q "10.98.0.0/24"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: tun not re-established with server 2 subnet"; exit 1; }
    sleep 2
done
"$ADB" logcat -d | grep "tun re-established" | tail -1 | grep -q "10.99.0.0/24" \
    || { echo "[ms-e2e] ERROR: re-established tun dropped server 1 subnet"; exit 1; }
deadline=$(( $(date +%s) + 10 ))
until "$ADB" logcat -d 2>/dev/null | grep -q "server .* at 10.98.0.2/24"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: server 2's pushed address not reported"; exit 1; }
    sleep 1
done
"$ADB" logcat -d | grep -q "server .* at 10.99.0.2/24" \
    || { echo "[ms-e2e] ERROR: server 1's pushed address not reported"; exit 1; }
echo "[ms-e2e] Tun re-established with BOTH subnets; servers at 10.99.0.2 + 10.98.0.2."

# server 2's domain-scoped DNS server is logged and left out of the device
"$ADB" logcat -d | grep -q "ignoring DNS server 10.98.0.53 for corp.example" \
    || { echo "[ms-e2e] ERROR: the domain-scoped DNS server was not reported as ignored"; exit 1; }
"$ADB" logcat -d | grep "tun re-established" | grep -q "10.98.0.53" \
    && { echo "[ms-e2e] ERROR: the domain-scoped DNS server reached the device"; exit 1; } || true
echo "[ms-e2e] Domain-scoped DNS server (10.98.0.53, corp.example) ignored and logged."

# --- data plane to BOTH servers ----------------------------------------- #
# The tun carries the engine's placeholder address (a servers-only session
# has no static one); every server's traffic is source-NAT'd from it to that
# server's own assigned address (dco_peer_set_snat), so both servers (and
# their behind-networks) are reachable and all servers are symmetric.
dp_ping() { "$ADB" shell "ping -c3 -W2 $1" >/dev/null 2>&1; }

dp_ping 10.99.0.1 \
    || { echo "[ms-e2e] ERROR: server 1 gateway (10.99.0.1) unreachable"; exit 1; }
echo "[ms-e2e] Server 1 gateway reachable."
dp_ping 10.98.0.1 \
    || { echo "[ms-e2e] ERROR: server 2 gateway (10.98.0.1) unreachable — source-NAT broken"; exit 1; }
echo "[ms-e2e] Server 2 gateway reachable (added server, source-NAT)."
dp_ping 172.16.88.1 \
    || { echo "[ms-e2e] ERROR: network behind server 1 (172.16.88.1) unreachable"; exit 1; }
echo "[ms-e2e] Network behind server 1 reachable."
dp_ping 172.16.99.1 \
    || { echo "[ms-e2e] ERROR: network behind server 2 (172.16.99.1) unreachable — source-NAT broken"; exit 1; }
echo "[ms-e2e] Network behind server 2 reachable (added server, source-NAT off-subnet)."

# --- remove the PRIMARY server (A) live; B must survive ----------------- #
# Every server is a <pull> block under a bare header, so even the
# first-joined can be dropped live without disturbing the rest.
echo "[ms-e2e] Removing the primary server (profile A) from the session..."
"$ADB" logcat -c || true
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.REMOVE --es profile A >/dev/null

deadline=$(( $(date +%s) + 20 ))
until "$ADB" logcat -d 2>/dev/null | grep -q "reload: removing"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: server 1 was not removed"; exit 1; }
    sleep 2
done
[ "$(grep -c "Peer Connection Initiated" "$S2_LOG")" = 1 ] \
    || { echo "[ms-e2e] ERROR: server 2 bounced while removing server 1"; exit 1; }

deadline=$(( $(date +%s) + 20 ))
until "$ADB" logcat -d 2>/dev/null | grep "tun re-established" | tail -1 | grep -q "10.98.0.0/24"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[ms-e2e] ERROR: tun not re-established after removal"; exit 1; }
    sleep 2
done
"$ADB" logcat -d | grep "tun re-established" | tail -1 | grep -q "10\.99\.0\." \
    && { echo "[ms-e2e] ERROR: removed server 1 still routed into the tun"; exit 1; } || true
echo "[ms-e2e] Tun re-established without server 1, keeping server 2."

dp_ping 10.98.0.1 \
    || { echo "[ms-e2e] ERROR: server 2 gateway unreachable after removing the primary"; exit 1; }
dp_ping 172.16.99.1 \
    || { echo "[ms-e2e] ERROR: behind server 2 unreachable after removing the primary"; exit 1; }
echo "[ms-e2e] Server 2 still fully reachable after removing the primary."
# (Server 1's routes are gone from the tun per the re-establish log above; a
# ping probe is not conclusive here since slirp reaches the namespace's
# 10.99.0.1 without the VPN — the on-device test verifies unreachability.)

# --- disconnect (whole session) ----------------------------------------- #
echo "[ms-e2e] Disconnecting the whole session..."
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.DISCONNECT >/dev/null
ok=0; for _ in $(seq 1 20); do
    "$ADB" logcat -d 2>/dev/null | grep -q "engine stopped" && { ok=1; break; }; sleep 1
done
[ "$ok" = 1 ] || { echo "[ms-e2e] ERROR: engine did not stop"; exit 1; }
echo "[ms-e2e] Both servers disconnected cleanly."
