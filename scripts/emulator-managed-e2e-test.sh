#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# emulator-managed-e2e-test.sh — managed mode end to end, fully unprivileged
#
# The example flavour (test/flavour: "Example VPN", com.example.vpn) with
# its stub provider, against a stock OpenVPN-compatible --server, set up as
# emulator-e2e-test.sh does (one root-mapped user namespace, no root).
#
# Flow: install the example build -> pre-grant the VPN consent -> import
# the profile the stub's pretend controller hands out -> start the app:
# signed out -> Sign in: signed in, tunnel-up, the tunnel up and pinged
# through -> Disconnect: down, and held (the stub does not connect again by
# itself) -> Connect: up again -> Sign out: down, signed out.  The presses
# are the USER broadcast's, as the screen makes them.
#
# Requires what emulator-e2e-test.sh does, and the example build:
#   gradle assembleDebug -Pflavour=test/flavour
#
# Usage:  bash scripts/emulator-managed-e2e-test.sh

set -euo pipefail

DEVICE_PORTS=1194
source "$(dirname "$0")/lib-device.sh"

if [ -z "${UVPN_TEST_UNSHARED:-}" ]; then
    unshare -r -m -n true 2>/dev/null \
        || { echo "[managed-e2e] ERROR: cannot create user namespaces"; exit 1; }
    on_emulator || device_run_unshared "$0" "$@"
    # the AVD before losing network: avdmanager fetches repository metadata
    export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
    export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
    SDK_PRE="${ANDROID_HOME:-$HOME/Android/Sdk}"
    mkdir -p "$ANDROID_AVD_HOME"
    if [ ! -d "$ANDROID_AVD_HOME/uvpntest.avd" ]; then
        echo "[managed-e2e] Creating AVD..."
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
AAPT2="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)/aapt2"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
CERTS_DIR="${CERTS_DIR:-$ROOT/external/uvpn/test/certs}"
PKG=com.example.vpn
RECEIVER="$PKG/io.uvpn.android.ControlReceiver"

source "$ROOT/external/uvpn/test/lib-openvpn.sh"
OPENVPN_BIN="$(openvpn_pick "${OPENVPN_BIN:-}" || true)"

VPN_NET=10.99.0.0
VPN_MASK=255.255.255.0
SRV_VPN=10.99.0.1
CLI_VPN=10.99.0.2
BOOT_TIMEOUT=300
CONNECT_TIMEOUT=60

export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
SRV_LOG="/tmp/uvpn-managed-srv-$$.log"
EMU_LOG="/tmp/uvpn-managed-emu-$$.log"
CONF="/tmp/uvpn-managed-profile-$$.ovpn"
SRV_PID=""; EMU_PID=""; VERIFY=""

cleanup() {
    local rc=$?
    if [ $rc -ne 0 ]; then
        echo "[managed-e2e] ✗ FAILED (exit code $rc)"
        echo; echo "=== app logcat ==="
        timeout 10 "$ADB" logcat -d 2>/dev/null \
            | grep -iE "uvpn|StubProvider|AndroidRuntime|FATAL" | tail -50 || true
        echo; echo "=== server log (tail) ==="; tail -30 "$SRV_LOG" 2>/dev/null || true
        echo; echo "=== emulator log (tail) ==="; tail -10 "$EMU_LOG" 2>/dev/null || true
    fi
    on_emulator || "$ADB" uninstall "$PKG" >/dev/null 2>&1 || true
    on_emulator && "$ADB" emu kill >/dev/null 2>&1 || true
    sleep 2
    [ -n "$EMU_PID" ] && kill "$EMU_PID" 2>/dev/null || true
    [ -n "$SRV_PID" ] && kill "$SRV_PID" 2>/dev/null || true
    on_emulator && "$ADB" kill-server >/dev/null 2>&1 || true
    [ $rc -eq 0 ] && echo "[managed-e2e] ✓ PASSED"
    rm -f "$SRV_LOG" "$EMU_LOG" "$CONF" "$VERIFY"
    device_cleanup
    exit $rc
}
trap cleanup EXIT

fail() { echo "[managed-e2e] ERROR: $*"; exit 1; }

# wait up to $2 seconds for a logcat line matching $1 (extended regex)
wait_log() {
    local deadline=$(( $(date +%s) + $2 ))
    until "$ADB" logcat -d 2>/dev/null | grep -E "$1" >/dev/null; do
        [ "$(date +%s)" -lt "$deadline" ] || return 1
        sleep 1
    done
}

# how many logcat lines match $1
count_log() { "$ADB" logcat -d 2>/dev/null | grep -cE "$1" || true; }

press() {
    "$ADB" shell am broadcast -n "$RECEIVER" -a io.uvpn.android.USER --es action "$1" >/dev/null
}

# --- prereqs --------------------------------------------------------- #
[ -f "$APK" ] || fail "$APK missing (gradle assembleDebug -Pflavour=test/flavour)"
"$AAPT2" dump badging "$APK" | grep "^package: name='$PKG'" >/dev/null \
    || fail "$APK is not the example build (gradle assembleDebug -Pflavour=test/flavour)"
! on_emulator || [ -x "$EMULATOR" ] || fail "emulator not installed"
[ -n "$OPENVPN_BIN" ] || fail "no stock OpenVPN-compatible server >= 2.7.0"
! on_emulator || { [ -r /dev/kvm ] && [ -w /dev/kvm ]; } || fail "/dev/kvm not usable"
[ -f "$CERTS_DIR/nodeA.crt" ] || bash "$ROOT/external/uvpn/test/gen-certs.sh"

mount -t tmpfs tmpfs /run 2>/dev/null || true
ip link set lo up
device_setup

VERIFY="/tmp/uvpn-managed-verify-$$.sh"
cat > "$VERIFY" <<'VEOF'
#!/bin/sh
[ "$(sed -n 1p "$1")" = "phone" ] && [ "$(sed -n 2p "$1")" = "secret" ]
VEOF
chmod +x "$VERIFY"

# --- stock OpenVPN-compatible server on the namespace loopback -------- #
echo "[managed-e2e] Starting the server on :1194 (userns)..."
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
    --script-security 3 \
    --keepalive 2 20 \
    --disable-dco \
    --verb 3 \
    >>"$SRV_LOG" 2>&1 &
SRV_PID=$!

# --- emulator --------------------------------------------------------- #
if on_emulator; then
    echo "[managed-e2e] Booting emulator (headless, KVM)..."
    "$EMULATOR" -avd uvpntest -no-window -no-audio -no-boot-anim \
        -gpu swiftshader_indirect -no-snapshot -wipe-data \
        >"$EMU_LOG" 2>&1 &
    EMU_PID=$!
    "$ADB" start-server >/dev/null 2>&1
    deadline=$(( $(date +%s) + BOOT_TIMEOUT ))
    until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
        [ "$(date +%s)" -lt "$deadline" ] || fail "boot timeout"
        kill -0 "$EMU_PID" 2>/dev/null || fail "emulator died"
        sleep 5
    done
    echo "[managed-e2e] Emulator booted."
fi

# --- install + consent ------------------------------------------------ #
echo "[managed-e2e] Installing the example build ($PKG)..."
"$ADB" install -r "$APK" >/dev/null
"$ADB" shell appops set "$PKG" ACTIVATE_VPN allow
"$ADB" shell input keyevent KEYCODE_WAKEUP || true
"$ADB" shell wm dismiss-keyguard || true
"$ADB" logcat -c || true

# --- the pretend controller's profile --------------------------------- #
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
"$ADB" shell am broadcast -n "$RECEIVER" -a io.uvpn.android.IMPORT \
    --es profile controller --es config_b64 "$(base64 -w0 "$CONF")" >/dev/null

# --- start: signed out ------------------------------------------------- #
"$ADB" shell am start -n "$PKG/io.uvpn.android.MainActivity" >/dev/null
wait_log "provider: op=log .*text=native code: OpenSSL" 20 || fail "no word from the flavour's native code"
wait_log "provider: op=account-set .*state=signed-out" 20 || fail "the provider never said signed out"
echo "[managed-e2e] Started: signed out."

# --- sign in: signed in is connected ----------------------------------- #
press sign-in
wait_log "provider: op=account-set .*state=signed-in .*user=demo@example.com" 20 \
    || fail "sign-in did not sign in"
wait_log "provider: op=tunnel-up .*\(body: [0-9]+ bytes\)" 10 || fail "no tunnel-up after sign-in"
"$ADB" logcat -d | grep "provider: op=tunnel-up" | grep "BEGIN" >/dev/null \
    && fail "the profile's text reached the log"
deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
while ! grep -q "Peer Connection Initiated" "$SRV_LOG" 2>/dev/null; do
    [ "$(date +%s)" -lt "$deadline" ] || fail "no handshake"
    sleep 2
done
wait_log "tun established and attached" "$CONNECT_TIMEOUT" || fail "the tun was never established"
wait_log "provider: to it: ev=tunnel state=up owner=self" 10 || fail "the provider was not told the tunnel is up"
echo "[managed-e2e] Signed in and connected."

ok=0
for _ in $(seq 1 10); do
    ping -c2 -W2 -i0.3 "$CLI_VPN" >/dev/null 2>&1 && { ok=1; break; }
    sleep 1
done
[ "$ok" = 1 ] || fail "ping server -> app failed"
"$ADB" shell "ping -c3 -W2 $SRV_VPN" >/dev/null 2>&1 || fail "ping app -> server failed"
echo "[managed-e2e] Data plane OK both ways."

# --- disconnect: down, and held ---------------------------------------- #
press disconnect
wait_log "engine stopped" 20 || fail "the engine did not stop on Disconnect"
wait_log "provider: to it: ev=user action=disconnect" 5 || fail "the provider was not told of Disconnect"
wait_log "provider: to it: ev=tunnel state=down owner=none$" 10 || fail "the provider was not told the tunnel is down"
"$ADB" logcat -d | grep "ev=tunnel state=down owner=none error=" >/dev/null \
    && fail "the user's Disconnect was reported as a failure"
sleep 3
[ "$(count_log 'tun established and attached')" = 1 ] || fail "the tunnel came back by itself"
echo "[managed-e2e] Disconnected, and stays down."

# --- connect: up again ------------------------------------------------- #
press connect
deadline=$(( $(date +%s) + CONNECT_TIMEOUT ))
until [ "$(count_log 'tun established and attached')" -ge 2 ]; do
    [ "$(date +%s)" -lt "$deadline" ] || fail "Connect did not bring the tunnel back"
    sleep 2
done
echo "[managed-e2e] Connected again."

# --- sign out: down, signed out ---------------------------------------- #
stops=$(count_log "engine stopped")
press sign-out
deadline=$(( $(date +%s) + 20 ))
until [ "$(count_log 'engine stopped')" -gt "$stops" ]; do
    [ "$(date +%s)" -lt "$deadline" ] || fail "the engine did not stop on Sign out"
    sleep 1
done
[ "$(count_log 'provider: op=account-set .*state=signed-out')" -ge 2 ] \
    || fail "the provider did not sign out"
echo "[managed-e2e] Signed out, tunnel down."
