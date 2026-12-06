#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# build-openssl-android.sh — cross-build OpenSSL (libcrypto+libssl, static)
# for Android, into prebuilt/<abi>/.
#
# Usage: ANDROID_NDK_HOME=~/Android/Sdk/ndk/<ver> bash scripts/build-openssl-android.sh [ABI...]
# Default ABIs: arm64-v8a x86_64
set -euo pipefail

OPENSSL_VER="${OPENSSL_VER:-3.5.9}"
API="${ANDROID_API:-24}"
NDK="${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to your NDK path}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$SCRIPT_DIR/.."
WORK="${WORK:-/tmp/openssl-android-build}"
ABIS=("${@:-arm64-v8a}")
[ $# -eq 0 ] && ABIS=(arm64-v8a x86_64)

mkdir -p "$WORK" && cd "$WORK"
if [ ! -d "openssl-$OPENSSL_VER" ]; then
    curl -fsSLO "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL_VER/openssl-$OPENSSL_VER.tar.gz"
    tar xf "openssl-$OPENSSL_VER.tar.gz"
fi

export ANDROID_NDK_ROOT="$NDK"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
export PATH="$TOOLCHAIN/bin:$PATH"

for ABI in "${ABIS[@]}"; do
    case "$ABI" in
        arm64-v8a)   TARGET=android-arm64 ;;
        x86_64)      TARGET=android-x86_64 ;;
        armeabi-v7a) TARGET=android-arm ;;
        x86)         TARGET=android-x86 ;;
        *) echo "unknown ABI $ABI"; exit 1 ;;
    esac
    PREFIX="$ROOT/prebuilt/$ABI"
    echo "=== OpenSSL $OPENSSL_VER for $ABI (API $API) -> $PREFIX ==="
    rm -rf "$WORK/build-$ABI" && cp -r "openssl-$OPENSSL_VER" "$WORK/build-$ABI"
    cd "$WORK/build-$ABI"
    ./Configure "$TARGET" -D__ANDROID_API__="$API" \
        no-shared no-tests no-apps no-docs \
        --prefix="$PREFIX" --libdir=lib >/dev/null
    make -s -j"$(nproc)" build_libs
    make -s install_dev >/dev/null
    cd "$WORK"
    echo "=== $ABI done ==="
done
echo "All ABIs built."
