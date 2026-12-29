#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Generate Rust constants from the Android NDK's AArch64 DRM and DMA-BUF headers."""

import re
import subprocess
import sys
from pathlib import Path


def generate(clang: Path, output: Path) -> None:
    if not clang.is_absolute():
        raise ValueError("expected an absolute path to NDK clang")
    source = Path(__file__).with_suffix(".c")
    names = re.findall(r"^EXPORT\((\w+)\);$", source.read_text("ascii"), re.MULTILINE)
    ir = subprocess.check_output([
        str(clang), "--target=aarch64-linux-android34", "-std=c11", "-Werror",
        "-S", "-emit-llvm", str(source), "-o", "-",
    ], encoding="utf-8")
    pairs = re.findall(r"^@openavm_(\w+) = .*?constant i32 (-?\d+),", ir, re.MULTILINE)
    values = dict(pairs)
    if not names or len(pairs) != len(values) or sorted(names) != sorted(values):
        raise ValueError("incomplete or duplicate DRM constants in clang output")
    # LLVM prints i32 literals with the high bit set as negative numbers.
    with output.open("x", encoding="ascii", newline="\n") as rust:
        for name in names:
            rust.write(f"pub const {name}: u32 = 0x{int(values[name]) & 0xffffffff:08x};\n")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: drm-abi.py ABSOLUTE_NDK_CLANG OUTPUT.rs")
    try:
        generate(Path(sys.argv[1]), Path(sys.argv[2]))
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"drm-abi: {error}")
