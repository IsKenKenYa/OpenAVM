#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Native tests of Guest capabilities, the private uevent queue and startup diagnostics.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
out="$here/../../target/guest-caps-tests"
mkdir -p "$out"
cc=("${CC:-cc}")
case "$(uname -s)" in
  MINGW*|MSYS*)
    # Run Git Bash from the x64 Native Tools command prompt for Visual Studio.
    : "${INCLUDE:?Run from a Visual Studio x64 Native Tools environment}"
    : "${LIB:?Run from a Visual Studio x64 Native Tools environment}"
    msvc="$(command -v cl.exe)"
    source "$here/../android-arm64-env.sh"
    # Use the NDK UAPI constants and layouts, but the native Windows C runtime.
    inc="$TOOLCHAIN/../sysroot/usr/include"
    mkdir -p "$out/include/sys"
    printf '%s\n' '#include <linux/prctl.h>' > "$out/include/sys/prctl.h"
    printf '%s\n' '#include <process.h>' '#define getpid _getpid' > "$out/include/unistd.h"
    cc=("$LINKER" --target=x86_64-pc-windows-msvc -fuse-ld=link
        -B "$(dirname "$msvc")"
        -I "$out/include" -idirafter "$inc/x86_64-linux-android" -idirafter "$inc")
    ;;
esac
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-caps.c" -o "$out/guest-caps.exe"
"$out/guest-caps.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-uevent.c" -o "$out/guest-uevent.exe"
"$out/guest-uevent.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-buffer-broker.c" -o "$out/guest-buffer-broker.exe"
"$out/guest-buffer-broker.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-display-channel.c" -o "$out/guest-display-channel.exe"
"$out/guest-display-channel.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-keystore.c" -o "$out/guest-keystore.exe"
"$out/guest-keystore.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-zygote-fd.c" -o "$out/guest-zygote-fd.exe"
"$out/guest-zygote-fd.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-zygote-view.c" -o "$out/guest-zygote-view.exe"
"$out/guest-zygote-view.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-server.c" -o "$out/guest-server.exe"
"$out/guest-server.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-peer.c" -o "$out/guest-peer.exe"
"$out/guest-peer.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-cgroup.c" -o "$out/guest-cgroup.exe"
"$out/guest-cgroup.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-zygote-java.c" -o "$out/guest-zygote-java.exe"
"$out/guest-zygote-java.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-dir-labels.c" -I "$here/policy" -o "$out/guest-dir-labels.exe"
"$out/guest-dir-labels.exe"
"${cc[@]}" -std=gnu11 -Wall -Wextra -Werror "$here/test-guest-socket-label.c" -o "$out/guest-socket-label.exe"
"$out/guest-socket-label.exe"
