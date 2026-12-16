#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# build-linux.sh — build the pinned uvpn and libdco submodules for Linux:
# the peer node of emulator-mesh-e2e-test.sh (external/uvpn/build/uvpn,
# running on external/libdco/build).  Reconfigures nothing that is set up
# already; ninja rebuilds what the pins changed.
#
# Needs meson, ninja, libnl-3/libnl-genl-3 and OpenSSL development files.
#
# Usage:  bash scripts/build-linux.sh
#
# Copyright (C) 2026 Clavenza Srl
# Author: Antonio Quartulli <antonio@clavenza.it>

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LIBDCO="$ROOT/external/libdco"
UVPN="$ROOT/external/uvpn"

[ -f "$UVPN/src/main.c" ] && [ -f "$LIBDCO/src/udco.c" ] ||
    git -C "$ROOT" submodule update --init

[ -f "$LIBDCO/build/build.ninja" ] || meson setup "$LIBDCO/build" "$LIBDCO"
ninja -C "$LIBDCO/build"

# uvpn finds libdco through the uninstalled build's pkg-config file
[ -f "$UVPN/build/build.ninja" ] ||
    PKG_CONFIG_PATH="$LIBDCO/build/meson-uninstalled" \
        meson setup "$UVPN/build" "$UVPN"
ninja -C "$UVPN/build" uvpn

echo "[build-linux] $UVPN/build/uvpn on $LIBDCO/build"
