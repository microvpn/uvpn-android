#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# ci.sh — uvpn-android CI entry point: the unit tests and the APK, then
# the emulator end-to-end tests (which need /dev/kvm and the android-35
# x86_64 system image; skipped with SKIP_EMULATOR=1, as the GitHub
# workflow does).
#
# Prereqs: ANDROID_HOME (SDK with platform 36, NDK 28, CMake 3.22),
# a system-wide Gradle 9.1+ (no wrapper is shipped), JAVA_HOME (JDK 17+,
# incl. 25), OpenSSL prebuilts (scripts/build-openssl-android.sh),
# the uvpn/libdco submodules (fetched here when missing), a stock
# OpenVPN-compatible server (>= 2.7) for the e2e, and for the mesh e2e
# meson, ninja, libnl and OpenSSL headers to build both for Linux
# (scripts/build-linux.sh) plus python3.
#
# Usage:  bash scripts/ci.sh

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$SCRIPT_DIR/.."
cd "$ROOT"

export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
[ -f external/uvpn/src/main.c ] && [ -f external/libdco/src/udco.c ] ||
    git submodule update --init
[ -f local.properties ] || echo "sdk.dir=${ANDROID_HOME:-$HOME/Android/Sdk}" > local.properties

if [ ! -d prebuilt/arm64-v8a ] || [ ! -d prebuilt/x86_64 ]; then
    echo "[ci] Building OpenSSL prebuilts..."
    ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/ndk/* | sort -V | tail -1)}" \
        bash scripts/build-openssl-android.sh
fi

echo "[ci] Checking the flavour rules (buildSrc)..."
gradle --no-daemon -p buildSrc test

echo "[ci] Running unit tests..."
gradle --no-daemon testDebugUnitTest

echo "[ci] Building APK..."
gradle --no-daemon assembleDebug

if [ "${SKIP_EMULATOR:-0}" = 1 ]; then
    echo "[ci] Building the example managed flavour..."
    gradle --no-daemon assembleDebug -Pflavour=test/flavour
    echo "[ci] SKIP_EMULATOR=1 — done (unit tests and builds only)."
    exit 0
fi

echo "[ci] Running emulator end-to-end test..."
bash scripts/emulator-e2e-test.sh

# one emulator at a time: the tests share the AVD
echo "[ci] Running emulator multi-server end-to-end test..."
bash scripts/emulator-multiserver-e2e-test.sh

echo "[ci] Building uvpn and libdco for Linux (mesh test peer)..."
bash scripts/build-linux.sh

echo "[ci] Running emulator mesh + servers end-to-end test..."
bash scripts/emulator-mesh-e2e-test.sh

# managed mode: the example flavour and its stub provider (this build
# replaces the vanilla APK the tests above used)
echo "[ci] Building the example managed flavour..."
gradle --no-daemon assembleDebug -Pflavour=test/flavour
echo "[ci] Running emulator managed-mode end-to-end test..."
bash scripts/emulator-managed-e2e-test.sh
