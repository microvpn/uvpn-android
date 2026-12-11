# SPDX-License-Identifier: MPL-2.0
#
# Writes version.h with the uvpn checkout's git id, as meson's vcs_tag()
# does.  Run on every build (cmake -P), so the id follows the checkout;
# the file is rewritten only when the id changes, so nothing recompiles
# otherwise.
#
# -DUVPN_ROOT=<uvpn checkout> -DOUT=<path of version.h>

execute_process(
    COMMAND git -C "${UVPN_ROOT}" describe --always --dirty
    OUTPUT_VARIABLE UVPN_GIT_ID OUTPUT_STRIP_TRAILING_WHITESPACE
    ERROR_QUIET)
if(NOT UVPN_GIT_ID)
    set(UVPN_GIT_ID "unknown")
endif()

set(content "#define UVPN_GIT \"${UVPN_GIT_ID}\"\n")
if(EXISTS "${OUT}")
    file(READ "${OUT}" old)
endif()
if(NOT old STREQUAL content)
    file(WRITE "${OUT}" "${content}")
endif()
