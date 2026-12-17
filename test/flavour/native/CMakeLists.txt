# SPDX-License-Identifier: MPL-2.0
# The example flavour's native code: one JNI function, to show the hook
add_library(flavour_native STATIC stub.c)
target_include_directories(flavour_native PRIVATE ${OPENSSL_DIR}/include)
