# SPDX-License-Identifier: MPL-2.0
#
# libuvpn.so for Android: the uvpn core + libdco's userspace data plane
# (udco) + the JNI bridge, linked against static OpenSSL.
#
# Sources come from the uvpn and libdco submodules under external/ (override
# with -DUVPN_ROOT=... / -DLIBDCO_ROOT=...); OpenSSL comes from
# uvpn-android/prebuilt/<abi>/ (scripts/build-openssl-android.sh).

cmake_minimum_required(VERSION 3.22)
project(uvpn-android C)

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
# a build tree set up before the submodules still caches the sibling
# checkouts that were the default then: back to the submodules
if(UVPN_ROOT STREQUAL "${REPO_ROOT}/../uvpn")
    unset(UVPN_ROOT CACHE)
endif()
if(LIBDCO_ROOT STREQUAL "${REPO_ROOT}/../libdco")
    unset(LIBDCO_ROOT CACHE)
endif()
set(UVPN_ROOT   "${REPO_ROOT}/external/uvpn"   CACHE PATH "uvpn checkout")
set(LIBDCO_ROOT "${REPO_ROOT}/external/libdco" CACHE PATH "libdco checkout")
set(OPENSSL_DIR "${REPO_ROOT}/prebuilt/${ANDROID_ABI}")

if(NOT EXISTS "${UVPN_ROOT}/src/main.c")
    message(FATAL_ERROR "uvpn sources not found at ${UVPN_ROOT} (git submodule update --init)")
endif()
# libdco keeps its Linux event loop, sockets and tun in their own files
# (*_linux.c) since it was split for Windows, and the packet interface
# they share in udco_pktio.c; an older libdco checkout cannot build this
# tree
if(NOT EXISTS "${LIBDCO_ROOT}/src/udco_pktio.c")
    message(FATAL_ERROR "libdco sources not found at ${LIBDCO_ROOT} (git submodule update --init), or too old (no src/udco_pktio.c)")
endif()
if(NOT EXISTS "${OPENSSL_DIR}/lib/libcrypto.a")
    message(FATAL_ERROR "OpenSSL for ${ANDROID_ABI} not found — run scripts/build-openssl-android.sh")
endif()

# version.h: the uvpn checkout's git id, refreshed on every build
set(UVPN_VERSION_H "${CMAKE_CURRENT_BINARY_DIR}/gen/version.h")
add_custom_target(uvpn_version
    COMMAND ${CMAKE_COMMAND} -DUVPN_ROOT=${UVPN_ROOT} -DOUT=${UVPN_VERSION_H}
            -P ${CMAKE_CURRENT_SOURCE_DIR}/version.cmake
    BYPRODUCTS ${UVPN_VERSION_H}
    VERBATIM)

add_library(uvpn SHARED
    jni_bridge.c
    phost_jni.c
    ${LIBDCO_ROOT}/src/udco.c
    ${LIBDCO_ROOT}/src/udco_linux.c
    ${LIBDCO_ROOT}/src/udco_pktio.c
    ${LIBDCO_ROOT}/src/udco_udp.c
    ${LIBDCO_ROOT}/src/udco_udp_linux.c
    ${LIBDCO_ROOT}/src/socket.c
    ${LIBDCO_ROOT}/src/socket_linux.c
    ${LIBDCO_ROOT}/src/dco_userspace_only.c
    ${UVPN_ROOT}/src/main.c
    ${UVPN_ROOT}/src/config.c
    ${UVPN_ROOT}/src/netconf.c
    ${UVPN_ROOT}/src/netset.c
    ${UVPN_ROOT}/src/platform.c
    ${UVPN_ROOT}/src/resolve.c
    ${UVPN_ROOT}/src/reliable.c
    ${UVPN_ROOT}/src/tls_wrap.c
    ${UVPN_ROOT}/src/crypto.c
    ${UVPN_ROOT}/src/rawkey.c
    ${UVPN_ROOT}/src/session.c
    ${UVPN_ROOT}/src/log.c
    ${UVPN_ROOT}/phost/phost.c)

add_dependencies(uvpn uvpn_version)

target_include_directories(uvpn PRIVATE
    ${UVPN_ROOT}/src
    ${UVPN_ROOT}/include
    ${UVPN_ROOT}/phost
    ${LIBDCO_ROOT}/include
    ${LIBDCO_ROOT}/src
    ${OPENSSL_DIR}/include
    ${CMAKE_CURRENT_BINARY_DIR}/gen)

target_compile_definitions(uvpn PRIVATE
    LIBDCO_USERSPACE_ONLY      # no kernel/netlink backend on Android
    UVPN_VERSION="0.1.0")

target_compile_options(uvpn PRIVATE -Wall -Wextra)

# 16 KB page-size support (Android 15+ / required by Play from Nov 2025):
# align the ELF LOAD segments to 16 KB.  NDK r28 makes this the default;
# r27 (used here) still defaults to 4 KB, so set it explicitly.  The APK's
# uncompressed .so is 16 KB zip-aligned by AGP >= 8.5.1.
target_link_options(uvpn PRIVATE "-Wl,-z,max-page-size=16384")

# The flavour's native code (flavour.json's android.native): its folder
# defines the static library flavour_native, linked whole, so that its JNI
# functions stay, and with uvpn's OpenSSL (${OPENSSL_DIR}/include, lib/)
if(FLAVOUR_NATIVE)
    add_subdirectory(${FLAVOUR_NATIVE} flavour_native)
    if(NOT TARGET flavour_native)
        message(FATAL_ERROR "${FLAVOUR_NATIVE}: defines no flavour_native library")
    endif()
    target_link_libraries(uvpn
        -Wl,--whole-archive flavour_native -Wl,--no-whole-archive)
endif()

target_link_libraries(uvpn
    ${OPENSSL_DIR}/lib/libssl.a
    ${OPENSSL_DIR}/lib/libcrypto.a
    log)
