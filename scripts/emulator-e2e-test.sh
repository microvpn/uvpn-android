#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# emulator-e2e-test.sh — uvpn-android end-to-end test, fully unprivileged
#
# Runs the Android emulator AND a stock OpenVPN-compatible --server inside one
# root-mapped user namespace: the emulator's usermode (slirp) networking
# maps 10.0.2.2 to this namespace's loopback, where the server listens —
# so the server gets a real tun (namespace-local CAP_NET_ADMIN), the app
# in the guest does a real VpnService flow, and no actual root is needed
# anywhere.
#
# Flow: boot emulator -> install APK -> pre-grant the VPN consent
# (ACTIVATE_VPN appop) -> launch the app with an inline profile (base64
# extra) -> wait for the handshake in the server log -> ping the client's
# pushed VPN address from the server THROUGH the tunnel -> check the app
# log (logcat) for the managed-tun milestones.
#
# Requires: SDK + NDK + emulator + android-35/google_apis/x86_64 image,
# /dev/kvm access, a stock OpenVPN-compatible server >= 2.7.0 (test/lib-openvpn.sh rules),
# uvpn's test certs, and the built app-debug.apk.
#
# Usage:  bash scripts/emulator-e2e-test.sh

set -euo pipefail

DEVICE_PORTS=1194
source "$(dirname "$0")/lib-device.sh"

if [ -z "${UVPN_TEST_UNSHARED:-}" ]; then
    unshare -r -m -n true 2>/dev/null \
        || { echo "[emu-e2e] ERROR: cannot create user namespaces"; exit 1; }
    on_emulator || device_run_unshared "$0" "$@"
    # Create the AVD here, BEFORE losing network: avdmanager insists on
    # fetching repository metadata, which fails inside the namespace.
    export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
    export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
    SDK_PRE="${ANDROID_HOME:-$HOME/Android/Sdk}"
    mkdir -p "$ANDROID_AVD_HOME"
    if [ ! -d "$ANDROID_AVD_HOME/uvpntest.avd" ]; then
        echo "[emu-e2e] Creating AVD..."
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

VPN_NET=10.99.0.0
VPN_MASK=255.255.255.0
SRV_VPN=10.99.0.1
CLI_VPN=10.99.0.2          # first pool client
BOOT_TIMEOUT=300
CONNECT_TIMEOUT=60

export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
SRV_LOG="/tmp/uvpn-emu-srv-$$.log"
EMU_LOG="/tmp/uvpn-emu-$$.log"
CONF="/tmp/uvpn-emu-profile-$$.ovpn"
SRV_PID=""; EMU_PID=""; VERIFY=""

cleanup() {
    local rc=$?

    # diagnostics FIRST — the emulator must still be alive for logcat
    if [ $rc -ne 0 ]; then
        echo "[emu-e2e] ✗ FAILED (exit code $rc)"
        echo; echo "=== app logcat (uvpn) ==="
        timeout 10 "$ADB" logcat -d 2>/dev/null | grep -iE "uvpn|AndroidRuntime|FATAL" | tail -40 || true
        echo; echo "=== server log (tail) ==="; tail -30 "$SRV_LOG" 2>/dev/null || true
        echo; echo "=== emulator log (tail) ==="; tail -10 "$EMU_LOG" 2>/dev/null || true
    fi
    on_emulator && "$ADB" emu kill >/dev/null 2>&1 || true
    sleep 2
    [ -n "$EMU_PID" ] && kill "$EMU_PID" 2>/dev/null || true
    [ -n "$SRV_PID" ] && kill "$SRV_PID" 2>/dev/null || true
    on_emulator && "$ADB" kill-server >/dev/null 2>&1 || true
    [ $rc -eq 0 ] && echo "[emu-e2e] ✓ PASSED"
    rm -f "$SRV_LOG" "$EMU_LOG" "$CONF" "$VERIFY"
    device_cleanup
    exit $rc
}
trap cleanup EXIT

# --- prereqs --------------------------------------------------------- #
[ -f "$APK" ] || { echo "[emu-e2e] ERROR: $APK missing (gradle assembleDebug)"; exit 1; }
! on_emulator || [ -x "$EMULATOR" ] || { echo "[emu-e2e] ERROR: emulator not installed"; exit 1; }
[ -n "$OPENVPN_BIN" ] || { echo "[emu-e2e] ERROR: no stock OpenVPN-compatible server >= 2.7.0"; exit 1; }
! on_emulator || { [ -r /dev/kvm ] && [ -w /dev/kvm ]; } || { echo "[emu-e2e] ERROR: /dev/kvm not usable"; exit 1; }
[ -f "$CERTS_DIR/nodeA.crt" ] || bash "$ROOT/external/uvpn/test/gen-certs.sh"

mount -t tmpfs tmpfs /run 2>/dev/null || true
ip link set lo up
device_setup
# a host living BEHIND the server (local on the server, inside the pushed
# 172.16.88.0/24 route) — the guest must reach it THROUGH the tunnel, not
# just the server's own VPN address (guards the udco routed-forwarding fix)
ip addr add 172.16.88.1/32 dev lo

# username/password check for --auth-user-pass-verify
VERIFY="/tmp/uvpn-emu-verify-$$.sh"
cat > "$VERIFY" <<'VEOF'
#!/bin/sh
[ "$(sed -n 1p "$1")" = "phone" ] && [ "$(sed -n 2p "$1")" = "secret" ]
VEOF
chmod +x "$VERIFY"

# --- stock OpenVPN-compatible server on the namespace loopback ------------------ #
echo "[emu-e2e] Starting $("$OPENVPN_BIN" --version | head -1 | awk '{print $1, $2}') --server on :1194 (userns)..."
"$OPENVPN_BIN" \
    --dev tun0 --dev-type tun \
    --proto udp --lport 1194 \
    --server "$VPN_NET" "$VPN_MASK" \
    --topology subnet \
    --dh none \
    --cert "$CERTS_DIR/nodeB.crt" \
    --key  "$CERTS_DIR/nodeB.key" \
    --peer-fingerprint "$(sed 's/^SHA256://' "$CERTS_DIR/nodeA.fp")" \
    --tls-crypt "$CERTS_DIR/tc.key" \
    --data-ciphers AES-256-GCM \
    --auth-user-pass-verify "$VERIFY" via-file \
    --auth-gen-token 3600 120 \
    --script-security 3 \
    --push "route 172.16.88.0 255.255.255.0" \
    --push "dhcp-option DNS 10.99.0.1" \
    --keepalive 2 20 \
    --disable-dco \
    --verb 3 \
    >>"$SRV_LOG" 2>&1 &
SRV_PID=$!

# --- AVD + emulator --------------------------------------------------- #
if on_emulator; then
    echo "[emu-e2e] Booting emulator (headless, KVM)..."
    "$EMULATOR" -avd uvpntest -no-window -no-audio -no-boot-anim \
        -gpu swiftshader_indirect -no-snapshot -wipe-data \
        >"$EMU_LOG" 2>&1 &
    EMU_PID=$!

    "$ADB" start-server >/dev/null 2>&1
    deadline=$(( $(date +%s) + BOOT_TIMEOUT ))
    until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
        [ "$(date +%s)" -lt "$deadline" ] || { echo "[emu-e2e] ERROR: boot timeout"; exit 1; }
        kill -0 "$EMU_PID" 2>/dev/null || { echo "[emu-e2e] ERROR: emulator died"; exit 1; }
        sleep 5
    done
    echo "[emu-e2e] Emulator booted."
fi

# --- install + consent ------------------------------------------------ #
echo "[emu-e2e] Installing APK..."
"$ADB" install -r "$APK" >/dev/null
"$ADB" shell appops set io.uvpn.android ACTIVATE_VPN allow
# the headless display sleeps; activity lifecycles behave only when awake
"$ADB" shell input keyevent KEYCODE_WAKEUP || true
"$ADB" shell wm dismiss-keyguard || true
"$ADB" logcat -c || true

# --- profile (stock .ovpn shape, inline credentials) ------------------ #
cat > "$CONF" <<EOF
client
dev tun0
remote $SERVER_ADDR 1194
peer-fingerprint $(cat "$CERTS_DIR/nodeB.fp")
keepalive 2 20
auth-user-pass
<auth-user-pass>
phone
secret
</auth-user-pass>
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

echo "[emu-e2e] Importing the profile and connecting..."
# import via the DUMP-guarded ControlReceiver (the exported MainActivity
# takes no profile/connect extras), bring the app to the foreground, then
# connect with a CONNECT broadcast
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.IMPORT --es profile imported \
    --es config_b64 "$(base64 -w0 "$CONF")" >/dev/null
"$ADB" shell am start -n io.uvpn.android/.MainActivity >/dev/null
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.CONNECT --es profile imported >/dev/null

# --- wait for the tunnel ---------------------------------------------- #
echo "[emu-e2e] Waiting for handshake + establish (up to ${CONNECT_TIMEOUT}s)..."
deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
while ! grep -q "Peer Connection Initiated" "$SRV_LOG" 2>/dev/null; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[emu-e2e] ERROR: no handshake"; exit 1; }
    sleep 2
done
echo "[emu-e2e] Server: control channel up."

deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
until "$ADB" logcat -d 2>/dev/null | grep -q "tun established and attached"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[emu-e2e] ERROR: app never established the tun"; exit 1; }
    sleep 2
done
echo "[emu-e2e] App: VpnService established, fd attached to udco."
"$ADB" logcat -d | grep "tun established" | grep -q "172.16.88.0/24" \
    || { echo "[emu-e2e] ERROR: pushed route missing from the established device"; exit 1; }
"$ADB" logcat -d | grep "tun established" | grep -q "dns 10.99.0.1" \
    || { echo "[emu-e2e] ERROR: pushed DNS missing from the established device"; exit 1; }
# the pushed DNS must be ROUTED into the tunnel (Android ignores an
# unrouted VPN DNS): the server's subnet, routed into it, covers it
"$ADB" logcat -d | grep "tun established" | grep -q "10.99.0.0/24" \
    || { echo "[emu-e2e] ERROR: pushed DNS not routed through the tunnel"; exit 1; }
# the address the server pushed, reported with the peer
deadline=$(( $(date +%s) + 10 ))
until "$ADB" logcat -d 2>/dev/null | grep -q "server .* at 10.99.0.2/24"; do
    [ "$(date +%s)" -lt "$deadline" ] || { echo "[emu-e2e] ERROR: the server's pushed address was not reported"; exit 1; }
    sleep 1
done
echo "[emu-e2e] Authenticated (user/pass) with pushed route + DNS applied."

# the pushed DNS must be registered as the VPN network's resolver
echo "[emu-e2e] Verifying the VPN DNS server is set in Android..."
dns_ok=0
ddl=$(( $(date +%s) + 15 ))
until [ "$(date +%s)" -ge "$ddl" ]; do
    if "$ADB" shell dumpsys connectivity 2>/dev/null \
        | grep -i "DnsAddresses" | grep -q "10.99.0.1"; then dns_ok=1; break; fi
    sleep 2
done
[ "$dns_ok" = 1 ] \
    || { echo "[emu-e2e] ERROR: pushed DNS 10.99.0.1 not set as the VPN resolver"; exit 1; }
echo "[emu-e2e] VPN DNS server 10.99.0.1 is active (dumpsys connectivity)."

# every pushed directive is logged (incl. ones uvpn does not implement),
# so the user can see what the server tried to inject
"$ADB" logcat -d | grep -q "server pushed 'route 172.16.88.0" \
    || { echo "[emu-e2e] ERROR: pushed directives not logged"; exit 1; }
"$ADB" logcat -d | grep -q "unsupported — ignored" \
    || { echo "[emu-e2e] ERROR: unsupported pushed directives not tagged"; exit 1; }
echo "[emu-e2e] All pushed directives logged (supported + tagged unsupported)."

# the service surfaces traffic counters once data flows
echo "[emu-e2e] Waiting for traffic counters..."
sdl=$(( $(date +%s) + 20 ))
until "$ADB" logcat -d 2>/dev/null | grep -q "traffic flowing"; do
    [ "$(date +%s)" -lt "$sdl" ] || { echo "[emu-e2e] ERROR: no traffic counters reported"; exit 1; }
    # generate some traffic for the counters
    "$ADB" shell "ping -c2 -W2 $SRV_VPN" >/dev/null 2>&1 || true
    sleep 2
done
echo "[emu-e2e] Traffic counters reported by the app."

# --- data plane through the tunnel ------------------------------------ #
echo "[emu-e2e] Pinging the client's VPN address ($CLI_VPN) through the tunnel..."
ok=0
for _ in $(seq 1 10); do
    ping -c2 -W2 -i0.3 "$CLI_VPN" >/dev/null 2>&1 && { ok=1; break; }
    sleep 1
done
[ "$ok" = 1 ] || { echo "[emu-e2e] ERROR: ping server -> app failed"; exit 1; }
echo "[emu-e2e] Data plane OK (server -> Android guest through the tunnel)."

# guest -> server direction
"$ADB" shell "ping -c3 -W2 $SRV_VPN" >/dev/null 2>&1 \
    || { echo "[emu-e2e] ERROR: ping app -> server failed"; exit 1; }
echo "[emu-e2e] Data plane OK (Android guest -> server)."

# guest -> a host BEHIND the server (routed forwarding, not the peer addr)
"$ADB" shell "ping -c3 -W2 172.16.88.1" >/dev/null 2>&1 \
    || { echo "[emu-e2e] ERROR: ping app -> host behind server (172.16.88.1) failed — routed forwarding broken"; exit 1; }
echo "[emu-e2e] Routed forwarding OK (Android guest -> 172.16.88.1 through the server)."

# --- clean disconnect -------------------------------------------------- #
echo
echo "[emu-e2e] --- Clean disconnect (via ControlReceiver) ---"
"$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
    -a io.uvpn.android.DISCONNECT >/dev/null
ok=0
for _ in $(seq 1 20); do
    "$ADB" logcat -d 2>/dev/null | grep -q "engine stopped" && { ok=1; break; }
    sleep 1
done
[ "$ok" = 1 ] || { echo "[emu-e2e] ERROR: engine did not stop on disconnect"; exit 1; }
echo "[emu-e2e] Engine stopped cleanly."
# the EXIT notify must reach the server (control-channel cc-exit)
grep -qiE "CC-EEN|exit message received" "$SRV_LOG" \
    || { echo "[emu-e2e] ERROR: server did not receive the EXIT notify"; exit 1; }
echo "[emu-e2e] Server received the EXIT notify."
