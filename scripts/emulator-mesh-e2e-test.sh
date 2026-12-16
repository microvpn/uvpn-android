#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# emulator-mesh-e2e-test.sh — uvpn-android "1 mesh + N servers" e2e
#
# Boots the Android emulator, a stock OpenVPN-compatible --server S and a
# Linux uvpn raw-key mesh node L in one root-mapped user namespace (slirp
# maps 10.0.2.2 to the namespace loopback: S listens on 1194, L on 1196).
#
#   S: openvpn --server 10.8.0.0/24, cert auth (tun0)
#   L: uvpn, raw Ed25519 key, static 10.89.0.1, <peer> phone (accept only)
#   phone MESH profile: privkey, static 10.89.0.2, <peer> L (dials it)
#   phone SRV  profile: ordinary cert profile for S
#
# Phase A (mesh first):
#   1. CONNECT MESH while L is NOT running yet: the static address makes the
#      app establish the tun (10.89.0.2) and go CONNECTED with no peer up.
#   2. start L: the phone's mesh peer comes up; ping both ways over the mesh;
#      L sees the phone's traffic from 10.89.0.2 (no NAT on the mesh).
#   3. ADD SRV: a live reload (no engine restart, L's session not bounced);
#      S connects; ping S (source-NAT'd to the pushed 10.8.0.2: S sees that
#      source); the mesh keeps working.
#   4. REMOVE SRV: live again; the mesh keeps working.
#   5. DISCONNECT: clean engine stop.
# Phase B (server first):
#   6. CONNECT SRV, then ADD MESH: the session restarts with the mesh as its
#      base and SRV as a <pull> server; both work; DISCONNECT, S gets EXIT.
#
# Fully unprivileged.  Needs, besides what emulator-e2e-test.sh needs, the
# Linux builds of the uvpn and libdco submodules (scripts/build-linux.sh:
# external/uvpn/build/uvpn, or UVPN_BIN, with external/libdco/build, or
# LIBDCO_BUILD, for its userspace data plane), and python3 for the
# source-address probes.
#
# Usage:  bash scripts/emulator-mesh-e2e-test.sh

set -euo pipefail

DEVICE_PORTS="1194 1196"
source "$(dirname "$0")/lib-device.sh"

if [ -z "${UVPN_TEST_UNSHARED:-}" ]; then
    unshare -r -m -n true 2>/dev/null \
        || { echo "[mesh-e2e] ERROR: cannot create user namespaces"; exit 1; }
    on_emulator || device_run_unshared "$0" "$@"
    export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
    export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
    SDK_PRE="${ANDROID_HOME:-$HOME/Android/Sdk}"
    mkdir -p "$ANDROID_AVD_HOME"
    if [ ! -d "$ANDROID_AVD_HOME/uvpntest.avd" ]; then
        echo "[mesh-e2e] Creating AVD..."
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
UVPN="${UVPN_BIN:-$ROOT/external/uvpn/build/uvpn}"
LIBDCO_BUILD="${LIBDCO_BUILD:-$ROOT/external/libdco/build}"

source "$ROOT/external/uvpn/test/lib-openvpn.sh"
OPENVPN_BIN="$(openvpn_pick "${OPENVPN_BIN:-}" || true)"

SRV_NET=10.8.0.0
SRV_VPN=10.8.0.1          # S's own VPN address
SRV_PUSHED=10.8.0.2       # first pool address: what S pushes to the phone
SRV_NET=10.8.0.0/24       # S's subnet, routed into the tun
L_VPN=10.89.0.1           # L's static mesh address
PHONE_VPN=10.89.0.2       # the phone's static mesh address
L_PORT=1196
PLACEHOLDER=192.0.0.8     # the engine's tun address without a static one
BOOT_TIMEOUT=300
CONNECT_TIMEOUT=60

export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
export ANDROID_AVD_HOME=/tmp/uvpn-avd-home
TMP="$(mktemp -d /tmp/uvpn-mesh-e2e.XXXXXX)"
SRV_LOG="$TMP/srv.log"; L_LOG="$TMP/l.log"; EMU_LOG="$TMP/emu.log"
SRV_PID=""; L_PID=""; EMU_PID=""
T0=$SECONDS

say() { echo "[mesh-e2e] [$((SECONDS - T0))s] $*"; }
fail() { echo "[mesh-e2e] ERROR: $*"; exit 1; }

cleanup() {
    local rc=$?
    if [ $rc -ne 0 ]; then
        echo "[mesh-e2e] ✗ FAILED (exit code $rc)"
        echo; echo "=== app logcat (uvpn) ==="
        timeout 10 "$ADB" logcat -d 2>/dev/null \
            | grep -E "UvpnService|UvpnControl|AndroidRuntime|FATAL" | tail -60 || true
        echo; echo "=== server S log ==="; tail -25 "$SRV_LOG" 2>/dev/null || true
        echo; echo "=== mesh node L log ==="; tail -25 "$L_LOG" 2>/dev/null || true
    fi
    on_emulator && "$ADB" emu kill >/dev/null 2>&1 || true
    sleep 2
    [ -n "$EMU_PID" ] && kill "$EMU_PID" 2>/dev/null || true
    [ -n "$SRV_PID" ] && kill "$SRV_PID" 2>/dev/null || true
    [ -n "$L_PID" ] && kill "$L_PID" 2>/dev/null || true
    on_emulator && "$ADB" kill-server >/dev/null 2>&1 || true
    [ $rc -eq 0 ] && echo "[mesh-e2e] ✓ PASSED ($((SECONDS - T0))s)"
    rm -rf "$TMP"
    device_cleanup
    exit $rc
}
trap cleanup EXIT

# --- prereqs --------------------------------------------------------- #
[ -f "$APK" ] || fail "$APK missing (gradle assembleDebug)"
! on_emulator || [ -x "$EMULATOR" ] || fail "emulator not installed"
[ -n "$OPENVPN_BIN" ] || fail "no stock OpenVPN-compatible openvpn >= 2.7.0"
! on_emulator || { [ -r /dev/kvm ] && [ -w /dev/kvm ]; } || fail "/dev/kvm not usable"
[ -x "$UVPN" ] || fail "$UVPN missing (run scripts/build-linux.sh, or set UVPN_BIN)"
[ -d "$LIBDCO_BUILD" ] || fail "$LIBDCO_BUILD missing (run scripts/build-linux.sh, or set LIBDCO_BUILD)"
command -v python3 >/dev/null || fail "no python3"
[ -f "$CERTS_DIR/nodeA.crt" ] || bash "$ROOT/external/uvpn/test/gen-certs.sh"
export LD_LIBRARY_PATH="$LIBDCO_BUILD${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

mount -t tmpfs tmpfs /run 2>/dev/null || true
ip link set lo up
device_setup

# --- keys: raw Ed25519 per mesh node, a mesh-only tls-crypt key ------- #
keypair() { # $1=prefix: sets ${1}_PRIV / ${1}_PUB
    local out
    out=$("$UVPN" --genkey 2>/dev/null)
    printf -v "${1}_PRIV" '%s' "$(awk '/^privkey /{print $2}' <<<"$out")"
    printf -v "${1}_PUB" '%s' "$(awk '/^pubkey /{print $2}' <<<"$out")"
}
keypair PHONE; keypair L
[ -n "$PHONE_PRIV" ] && [ -n "$L_PUB" ] || fail "uvpn --genkey printed no keypair"
# a key of its own, so the server's tls-crypt (in the <pull> block) and the
# mesh's (session-global) must both be honoured
MESH_TC=$("$UVPN" --genkey-tls-crypt 2>/dev/null | grep '^tls-crypt ')
[ -n "$MESH_TC" ] || fail "uvpn --genkey-tls-crypt printed no key"

# --- S: stock --server ------------------------------------------------ #
say "Starting $("$OPENVPN_BIN" --version | head -1 | awk '{print $1, $2}') --server S on :1194..."
"$OPENVPN_BIN" \
    --dev tun0 --dev-type tun \
    --proto udp --lport 1194 \
    --server "$SRV_NET" 255.255.255.0 --topology subnet --dh none \
    --cert "$CERTS_DIR/nodeB.crt" --key "$CERTS_DIR/nodeB.key" \
    --peer-fingerprint "$(sed 's/^SHA256://' "$CERTS_DIR/nodeA.fp")" \
    --tls-crypt "$CERTS_DIR/tc.key" \
    --data-ciphers AES-256-GCM \
    --keepalive 2 20 --disable-dco --verb 3 \
    >>"$SRV_LOG" 2>&1 &
SRV_PID=$!

# --- L: Linux raw-key mesh node (started later, see phase A) ---------- #
cat > "$TMP/L.conf" <<EOF
port $L_PORT
dev tun5
ifconfig $L_VPN
keepalive 2 20
privkey $L_PRIV
pubkey $L_PUB
<peer>
name phone
pubkey $PHONE_PUB
</peer>
$MESH_TC
EOF
chmod 600 "$TMP/L.conf"
start_l() {
    LIBDCO_BACKEND=userspace "$UVPN" --config "$TMP/L.conf" >>"$L_LOG" 2>&1 &
    L_PID=$!
}
l_ups() { grep -Ec "phone: peer [0-9]+ .*is up" "$L_LOG" 2>/dev/null || true; }

# --- phone profiles --------------------------------------------------- #
cat > "$TMP/mesh.ovpn" <<EOF
ifconfig $PHONE_VPN
keepalive 2 20
privkey $PHONE_PRIV
pubkey $PHONE_PUB
<peer>
name lnode
pubkey $L_PUB
remote $SERVER_ADDR $L_PORT
</peer>
$MESH_TC
EOF
cat > "$TMP/srv.ovpn" <<EOF
client
dev tun0
remote $SERVER_ADDR 1194
peer-fingerprint $(cat "$CERTS_DIR/nodeB.fp")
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

# --- emulator --------------------------------------------------------- #
if on_emulator; then
    say "Booting emulator (headless, KVM)..."
    "$EMULATOR" -avd uvpntest -no-window -no-audio -no-boot-anim \
        -gpu swiftshader_indirect -no-snapshot -wipe-data >"$EMU_LOG" 2>&1 &
    EMU_PID=$!
    "$ADB" start-server >/dev/null 2>&1
    deadline=$(( SECONDS + BOOT_TIMEOUT ))
    until [ "$("$ADB" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
        [ "$SECONDS" -lt "$deadline" ] || fail "boot timeout"
        kill -0 "$EMU_PID" 2>/dev/null || fail "emulator died"
        sleep 5
    done
    say "Emulator booted."
    deadline=$(( SECONDS + 240 ))
    until "$ADB" shell dumpsys connectivity 2>/dev/null \
            | grep -qE "Active default network: [0-9]+"; do
        [ "$SECONDS" -lt "$deadline" ] || fail "no data network"
        sleep 3
    done
fi

"$ADB" install -r "$APK" >/dev/null
"$ADB" shell appops set io.uvpn.android ACTIVATE_VPN allow
# the service's state is read from its notification ("Connected · ...")
"$ADB" shell pm grant io.uvpn.android android.permission.POST_NOTIFICATIONS
"$ADB" shell input keyevent KEYCODE_WAKEUP || true
"$ADB" shell wm dismiss-keyguard || true
"$ADB" logcat -c || true

ctl() { # $1=action [$2=profile]
    "$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
        -a "io.uvpn.android.$1" ${2:+--es profile "$2"} >/dev/null
}
import() { # $1=profile $2=file
    "$ADB" shell am broadcast -n io.uvpn.android/.ControlReceiver \
        -a io.uvpn.android.IMPORT --es profile "$1" \
        --es config_b64 "$(base64 -w0 "$2")" >/dev/null
}
# The service's own lines only (core lines are mirrored under two tags).
svc_log() { "$ADB" logcat -d -s UvpnService:I 2>/dev/null | tr -d '\r'; }
# wait_log REGEX WHAT [TIMEOUT]
wait_log() {
    local dl=$(( SECONDS + ${3:-$CONNECT_TIMEOUT} ))
    until svc_log | grep -qE "$1"; do
        [ "$SECONDS" -lt "$dl" ] || fail "timeout waiting for $2"
        sleep 2
    done
}
# wait_file REGEX FILE MIN_COUNT WHAT
wait_file() {
    local dl=$(( SECONDS + CONNECT_TIMEOUT ))
    until [ "$(grep -Ec "$1" "$2" 2>/dev/null || true)" -ge "$3" ]; do
        [ "$SECONDS" -lt "$dl" ] || fail "timeout waiting for $4"
        sleep 2
    done
}
# IPv4 addresses on the phone's VPN device(s) (tun*), one per line
tun_addrs() {
    "$ADB" shell ip -4 -o addr show 2>/dev/null | tr -d '\r' \
        | awk '$2 ~ /^tun/ {print $4}'
}
srv_ups() { grep -c "Peer Connection Initiated" "$SRV_LOG" 2>/dev/null || true; }
# the app's notification text (the service's state: "Connected · ...")
notif_text() {
    "$ADB" shell dumpsys notification --noredact 2>/dev/null | tr -d '\r' \
        | grep -A40 "pkg=io.uvpn.android" | grep -m1 "android.text=" || true
}
phone_ping() { "$ADB" shell "ping -c3 -W2 $1" >/dev/null 2>&1; }
# ns_ping DST: from the namespace (S/L side) to a phone address; retried
ns_ping() {
    local i
    for i in $(seq 1 8); do
        ping -c2 -W2 -i0.3 "$1" >/dev/null 2>&1 && return 0
        sleep 1
    done
    return 1
}
# udp_src BIND_IP PORT: the source address a datagram from the phone to
# BIND_IP:PORT arrives with in the namespace ("none" if nothing came).  This
# is decisive where a ping is not: slirp would answer a ping to a namespace
# address outside the tunnel too, but then from a transport address.
udp_src() {
    local out="$TMP/udp-src" i
    rm -f "$out"
    python3 -I -c '
import socket, sys
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
s.bind((sys.argv[1], int(sys.argv[2])))
s.settimeout(12)
try:
    _, a = s.recvfrom(64)
    print(a[0])
except OSError:
    print("none")
' "$1" "$2" >"$out" &
    local py=$!
    sleep 0.5
    for i in 1 2 3; do
        timeout 5 "$ADB" shell "echo probe | toybox nc -u -w1 $1 $2" >/dev/null 2>&1 || true
        kill -0 "$py" 2>/dev/null || break
        sleep 1
    done
    wait "$py" || true
    cat "$out"
}
# mesh_ok: the phone <-> L mesh works both ways, sourced from 10.89.0.2
mesh_ok() {
    phone_ping "$L_VPN" || fail "phone -> L ($L_VPN) ping failed ($1)"
    ns_ping "$PHONE_VPN" || fail "L -> phone ($PHONE_VPN) ping failed ($1)"
    local src
    src=$(udp_src "$L_VPN" 5602)
    [ "$src" = "$PHONE_VPN" ] || fail "L saw the phone's mesh traffic from '$src', expected $PHONE_VPN ($1)"
}
# srv_ok: the phone <-> S works both ways, S sees the pushed address (SNAT)
srv_ok() {
    phone_ping "$SRV_VPN" || fail "phone -> S ($SRV_VPN) ping failed ($1)"
    ns_ping "$SRV_PUSHED" || fail "S -> phone ($SRV_PUSHED) ping failed ($1)"
    local src
    src=$(udp_src "$SRV_VPN" 5601)
    [ "$src" = "$SRV_PUSHED" ] || fail "S saw the phone's traffic from '$src', expected the pushed $SRV_PUSHED — source-NAT broken ($1)"
}

import MESH "$TMP/mesh.ovpn"
import SRV "$TMP/srv.ovpn"
"$ADB" shell am start -n io.uvpn.android/.MainActivity >/dev/null

# ===================================================================== #
# Phase A: mesh first                                                   #
# ===================================================================== #

# --- 1. CONNECT MESH, L still down: CONNECTED on the static address -- #
say "A1. Connecting MESH (L not running yet)..."
t=$SECONDS
ctl CONNECT MESH
wait_log "tun established and attached" "the mesh tun to be established"
EST=$(svc_log | grep -m1 "tun established and attached")
echo "  $EST"
grep -q "$PHONE_VPN/" <<<"$EST" || fail "the established tun lacks the static $PHONE_VPN"
grep -q "$PLACEHOLDER" <<<"$EST" && fail "placeholder $PLACEHOLDER on a mesh session"
tun_addrs | grep -qx "$PHONE_VPN/32" \
    || fail "the VPN device does not carry $PHONE_VPN/32 (has: $(tun_addrs | xargs))"
dl=$(( SECONDS + 15 ))
until notif_text | grep -q "Connected"; do
    [ "$SECONDS" -lt "$dl" ] || fail "state not CONNECTED (notification: $(notif_text))"
    sleep 1
done
svc_log | grep -qE "is up$" && fail "a peer is up although L is not running"
say "Tun established with $PHONE_VPN and CONNECTED in $((SECONDS - t))s, no peer up."

# --- 2. L comes up: the mesh peer connects ---------------------------- #
say "A2. Starting the Linux mesh node L ($L_VPN, :$L_PORT)..."
t=$SECONDS
start_l
wait_log "lnode: peer [0-9]+ .*is up" "the phone's mesh peer lnode to come up"
kill -0 "$L_PID" 2>/dev/null || fail "L died"
svc_log | grep -m1 -E "lnode: peer [0-9]+ .*is up" | sed 's/^/  /'
grep -E "phone: peer [0-9]+ .*is up" "$L_LOG" | head -1 | sed 's/^/  L: /'
mesh_ok "mesh only"
say "Mesh up in $((SECONDS - t))s; ping both ways; L sees the phone as $PHONE_VPN."

# --- 3. ADD SRV: live reload ------------------------------------------ #
say "A3. Adding SRV to the live mesh session..."
"$ADB" logcat -c || true
t=$SECONDS
ctl ADD SRV
wait_file "Peer Connection Initiated" "$SRV_LOG" 1 "S to connect after ADD"
wait_log "tun re-established and attached .*$SRV_NET" "the tun to route S's subnet"
wait_log "server .* at $SRV_PUSHED/24" "S's pushed address to be reported"
svc_log | grep -q "adding server .* to the session" || fail "no 'adding server' log"
svc_log | grep -q "reload: reconciling topology" || fail "ADD did not reload"
svc_log | grep -q "engine stopped" && fail "the engine restarted on ADD SRV (must be live)"
svc_log | grep -q "which restarts" && fail "ADD SRV took the restart path"
[ "$(l_ups)" = 1 ] || fail "L's session bounced during ADD SRV ($(l_ups) ups)"
svc_log | grep "tun re-established" | tail -1 | sed 's/^/  /'
svc_log | grep "tun re-established" | tail -1 | grep -q "$PHONE_VPN/" \
    || fail "the re-established tun dropped the mesh address"
srv_ok "after ADD"
mesh_ok "after ADD"
say "SRV joined live in $((SECONDS - t))s; S reachable via SNAT ($SRV_PUSHED), mesh untouched."

# --- 4. REMOVE SRV: live ---------------------------------------------- #
say "A4. Removing SRV from the session..."
"$ADB" logcat -c || true
t=$SECONDS
ctl REMOVE SRV
wait_log "reload: removing" "the reload to remove S" 20
wait_log "tun re-established" "the tun to shrink" 20
svc_log | grep "tun re-established" | tail -1 | sed 's/^/  /'
svc_log | grep "tun re-established" | tail -1 | grep -q "$SRV_NET" \
    && fail "the removed server's subnet is still routed into the tun"
svc_log | grep -q "engine stopped" && fail "the engine restarted on REMOVE SRV (must be live)"
[ "$(l_ups)" = 1 ] || fail "L's session bounced during REMOVE SRV ($(l_ups) ups)"
mesh_ok "after REMOVE"
say "SRV removed live in $((SECONDS - t))s; mesh still up."

# --- 5. DISCONNECT ---------------------------------------------------- #
say "A5. Disconnecting..."
ctl DISCONNECT
wait_log "engine stopped" "the engine to stop" 20
say "Engine stopped cleanly."

# ===================================================================== #
# Phase B: server first, then the mesh joins (restart)                 #
# ===================================================================== #

say "B6. Connecting SRV, then adding MESH..."
"$ADB" logcat -c || true
t=$SECONDS
n0=$(srv_ups); l0=$(l_ups)
ctl CONNECT SRV
wait_file "Peer Connection Initiated" "$SRV_LOG" $((n0 + 1)) "S to connect (SRV alone)"
wait_log "tun established and attached" "the SRV-only tun"
svc_log | grep -m1 "tun established and attached" | sed 's/^/  /'
tun_addrs | grep -qx "$PLACEHOLDER/32" \
    || fail "SRV-only session not on the placeholder $PLACEHOLDER (has: $(tun_addrs | xargs))"
srv_ok "SRV alone"
say "SRV alone up in $((SECONDS - t))s (placeholder tun address, SNAT)."

"$ADB" logcat -c || true
t=$SECONDS
ctl ADD MESH
wait_log "adding MESH to the session, which restarts" "the mesh-add restart"
wait_log "engine stopped" "the old engine to stop"
wait_log "tun established and attached .*$PHONE_VPN/" "the restarted tun on $PHONE_VPN"
wait_file "Peer Connection Initiated" "$SRV_LOG" $((n0 + 2)) "S to reconnect as a <pull> server"
wait_log "tun re-established and attached .*$SRV_NET" "the tun to route S's subnet again"
wait_file "phone: peer [0-9]+ .*is up" "$L_LOG" $((l0 + 1)) "L to see the phone again"
svc_log | grep "tun re-established" | tail -1 | sed 's/^/  /'
srv_ok "mesh added to SRV"
mesh_ok "mesh added to SRV"
say "MESH joined (restart) in $((SECONDS - t))s; both S and L reachable."

exits() { grep -ciE "CC-EEN|exit message received" "$SRV_LOG" || true; }
e0=$(exits)
ctl DISCONNECT
wait_log "engine stopped" "the engine to stop" 20
dl=$(( SECONDS + 10 ))
until [ "$(exits)" -gt "$e0" ]; do
    [ "$SECONDS" -lt "$dl" ] || fail "S did not receive the EXIT notify"
    sleep 1
done
say "Disconnected cleanly; S received the EXIT notify."
