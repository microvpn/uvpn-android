#!/bin/bash
# SPDX-License-Identifier: MPL-2.0
# build-openssl-android.sh — cross-build OpenSSL (libcrypto+libssl, static)
# for Android, into prebuilt/<abi>/.
#
# Usage: ANDROID_NDK_HOME=~/Android/Sdk/ndk/<ver> bash scripts/build-openssl-android.sh [ABI...]
# Default ABIs: arm64-v8a x86_64
#
# The source tarball is verified against a pinned SHA-256 before it is
# extracted.  Building another OPENSSL_VER requires its official SHA-256 in
# OPENSSL_SHA256 (from the release's .sha256 asset); without it the script
# refuses to build.  The work directory defaults to a fresh private
# mktemp -d (removed afterwards); WORK=<dir> overrides it, and the sources
# are always re-extracted from the verified tarball.
set -euo pipefail

PINNED_VER=3.5.9
PINNED_SHA256=603f5602e2eef00d77fbd429d34dcd5822bb301757a1bc9cdb24c670f1eb859a

OPENSSL_VER="${OPENSSL_VER:-$PINNED_VER}"
if [ -z "${OPENSSL_SHA256:-}" ]; then
    if [ "$OPENSSL_VER" = "$PINNED_VER" ]; then
        OPENSSL_SHA256="$PINNED_SHA256"
    else
        echo "OPENSSL_SHA256 must be set to the official SHA-256 of openssl-$OPENSSL_VER.tar.gz" >&2
        exit 1
    fi
fi
API="${ANDROID_API:-24}"
NDK="${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to your NDK path}"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$SCRIPT_DIR/.."
if [ -z "${WORK:-}" ]; then
    WORK="$(mktemp -d "${TMPDIR:-/tmp}/openssl-android-build.XXXXXXXX")"
    trap 'rm -rf "$WORK"' EXIT
fi
ABIS=("${@:-arm64-v8a}")
[ $# -eq 0 ] && ABIS=(arm64-v8a x86_64)

sha256_of() {
    if command -v sha256sum >/dev/null; then
        sha256sum "$1" | cut -d' ' -f1
    else
        shasum -a 256 "$1" | cut -d' ' -f1
    fi
}

TARBALL="openssl-$OPENSSL_VER.tar.gz"
mkdir -p "$WORK" && cd "$WORK"
[ -f "$TARBALL" ] ||
    curl -fsSLO "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL_VER/$TARBALL"
GOT="$(sha256_of "$TARBALL")"
if [ "$GOT" != "$OPENSSL_SHA256" ]; then
    echo "SHA-256 mismatch for $WORK/$TARBALL:" >&2
    echo "  expected $OPENSSL_SHA256" >&2
    echo "  got      $GOT" >&2
    exit 1
fi
echo "=== $TARBALL: SHA-256 verified ==="
# never trust a pre-existing source tree: extract fresh from the verified tarball
rm -rf "openssl-$OPENSSL_VER"
tar xf "$TARBALL"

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
