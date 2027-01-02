#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Build and run the AddressSpaceStream wait behavior test against pinned Mesa sources.

Requires a checkout or extracted copy of AOSP external/mesa3d at
3881e3b53fbc3c8ffe3cc2e595f89014a8dca17d (MESA_SRC). The patch is applied to a
temporary copy; the source tree is never modified.
"""
import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
PINNED = "3881e3b53fbc3c8ffe3cc2e595f89014a8dca17d"
MESA_FILES = (
    "src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp",
    "src/gfxstream/guest/GoldfishAddressSpace/include/AddressSpaceStream.h",
    "src/gfxstream/guest/GoldfishAddressSpace/include/address_space.h",
    "src/gfxstream/guest/GoldfishAddressSpace/include/address_space_graphics_types.h",
    "src/gfxstream/guest/platform/include/VirtGpu.h",
    "src/gfxstream/guest/iostream/include/gfxstream/guest/IOStream.h",
    "src/gfxstream/aemu/include/ring_buffer.h",
    "src/gfxstream/aemu/ring_buffer.cpp",
    "src/virtio/virtio-gpu/virtgpu_gfxstream_protocol.h",
    "src/virtio/virtio-gpu/virgl_hw.h",
)
PINNED_SHA256 = {
    "src/gfxstream/aemu/include/ring_buffer.h": "5b85d94d2fcf8a48a9327452e96c3d0a190c7a1d231f62d0b7582439c0403e6d",
    "src/gfxstream/aemu/ring_buffer.cpp": "5d6241fbc29ca16a33ca4e54bfb8eaa540b9b9ae303a3618206f0f32ea5a5ec4",
    "src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp": "1c29ccb57d5f498f202a829fc5186b5212a4e76eaedec291de34d38cf49b0335",
    "src/gfxstream/guest/GoldfishAddressSpace/include/AddressSpaceStream.h": "414ff0222264edda43d95a8fa5332694c6225dc60f7584b298f1a3aa599403b9",
    "src/gfxstream/guest/GoldfishAddressSpace/include/address_space.h": "7944bb03b7212f022f2891b77d6b9cf55395d5c9abe7177b4eb5a5b1d7f16a6e",
    "src/gfxstream/guest/GoldfishAddressSpace/include/address_space_graphics_types.h": "1a89180d5a33abced19803e34e5550dde9a74ae616e470659aa01ec4987642dd",
    "src/gfxstream/guest/iostream/include/gfxstream/guest/IOStream.h": "6e215b288e62ce7f9fd8d3ca629e9c7696b894db48dd56cc5cac56561feb41eb",
    "src/gfxstream/guest/platform/include/VirtGpu.h": "51a103d66690438462ea5525eaa0a2b6903c7035f84532e8575b6c5347fc0e13",
    "src/virtio/virtio-gpu/virgl_hw.h": "576a3c6b1343a82f977b4a00edcbc13ae2821b898a39fe37a9a3a59431e4503d",
    "src/virtio/virtio-gpu/virtgpu_gfxstream_protocol.h": "4a01506154ffad7739b01b55f723874a1246f186837e1ef875a59d6f28208506",
}

LOG_STUB = """#ifndef MESA_LOG_H
#define MESA_LOG_H
#define mesa_loge(...) ((void)0)
#define mesa_logw(...) ((void)0)
#define mesa_logi(...) ((void)0)
#define mesa_logd(...) ((void)0)
#endif
"""
TRACE_STUB = """#ifndef CPU_TRACE_H
#define CPU_TRACE_H
#define MESA_TRACE_SCOPE(...) ((void)0)
#endif
"""


def require_sources(root: Path) -> None:
    missing = [name for name in MESA_FILES if not (root / name).is_file()]
    if missing:
        raise SystemExit("missing Mesa inputs under " + str(root) + ":\n  " + "\n  ".join(missing))
    if (root / ".git").exists():
        head = subprocess.run(["git", "-C", str(root), "rev-parse", "HEAD"],
                              capture_output=True, text=True)
        if head.returncode == 0 and head.stdout.strip() != PINNED:
            raise SystemExit(f"Mesa checkout HEAD {head.stdout.strip()} != pinned {PINNED}")
    for name in MESA_FILES:
        data = (root / name).read_bytes().replace(b"\r\n", b"\n")
        digest = hashlib.sha256(data).hexdigest()
        if digest != PINNED_SHA256[name]:
            raise SystemExit(f"unexpected Mesa input {name}: sha256 {digest} != {PINNED_SHA256[name]}")


def run_checked(cmd: list[str], **kwargs) -> subprocess.CompletedProcess:
    result = subprocess.run(cmd, text=True, capture_output=True, **kwargs)
    if result.returncode != 0:
        raise SystemExit("command failed: " + " ".join(map(str, cmd)) + "\n" + result.stdout + result.stderr)
    return result


def run_mode(binary: Path, mode: str, timeout: float) -> tuple[int | None, str, bool]:
    try:
        result = subprocess.run([str(binary), mode], capture_output=True, text=True, timeout=timeout)
        return result.returncode, (result.stdout + result.stderr).strip(), False
    except subprocess.TimeoutExpired as error:
        output = error.stdout or ""
        if isinstance(output, bytes):
            output = output.decode("utf-8", "replace")
        return None, output.strip(), True


def check(condition: bool, message: str) -> None:
    if not condition:
        raise SystemExit("FAIL: " + message)


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mesa-src", default=os.environ.get("MESA_SRC"), help="AOSP external/mesa3d checkout at " + PINNED)
    parser.add_argument("--cxx", default=os.environ.get("CXX", "clang++"), help="host C++ compiler")
    parser.add_argument("--timeout", type=float, default=4.0, help="timeout per wait-version mode")
    parser.add_argument("--keep", action="store_true", help="keep the temporary build directory")
    args = parser.parse_args()
    if not args.mesa_src:
        raise SystemExit("set MESA_SRC or pass --mesa-src to a pinned external/mesa3d checkout")
    mesa = Path(args.mesa_src).resolve()
    require_sources(mesa)

    work = Path(tempfile.mkdtemp(prefix="mesa-ranchu-wait-"))
    try:
        stub = work / "stub"
        (stub / "util/perf").mkdir(parents=True)
        (stub / "util/log.h").write_text(LOG_STUB, encoding="ascii")
        (stub / "util/perf/cpu_trace.h").write_text(TRACE_STUB, encoding="ascii")

        patched_root = work / "patched"
        patched = patched_root / "src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp"
        patched.parent.mkdir(parents=True)
        shutil.copyfile(mesa / "src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp", patched)
        patch_file = HERE / "mesa-ranchu-wait.patch"
        result = subprocess.run(
            ["patch", "--batch", "--forward", "--fuzz=0", "-p1"],
            cwd=patched_root,
            input=patch_file.read_text(encoding="utf-8"),
            text=True,
            capture_output=True,
        )
        check(result.returncode == 0, "patch did not apply cleanly:\n" + result.stdout + result.stderr)

        include_dirs = [
            stub,
            mesa / "src/gfxstream/guest/GoldfishAddressSpace/include",
            mesa / "src/gfxstream/guest/platform/include",
            mesa / "src/gfxstream/guest/iostream/include",
            mesa / "src/gfxstream/aemu/include",
            mesa / "src",
        ]
        common = [args.cxx, "-std=c++17", "-O2", "-pthread"]
        for directory in include_dirs:
            common += ["-I", str(directory)]

        objects = {}
        for name, source in (
            ("test", HERE / "mesa-ranchu-wait-test.cpp"),
            ("ring", mesa / "src/gfxstream/aemu/ring_buffer.cpp"),
            ("orig", mesa / "src/gfxstream/guest/GoldfishAddressSpace/AddressSpaceStream.cpp"),
            ("wait", patched),
        ):
            obj = work / (name + ".o")
            run_checked(common + ["-c", str(source), "-o", str(obj)])
            objects[name] = obj

        orig_bin = work / "test-original"
        wait_bin = work / "test-wait"
        run_checked([args.cxx, "-pthread", str(objects["test"]), str(objects["orig"]), str(objects["ring"]), "-o", str(orig_bin)])
        run_checked([args.cxx, "-pthread", str(objects["test"]), str(objects["wait"]), str(objects["ring"]), "-o", str(wait_bin)])

        print("== wait version ==")
        wait_outputs = {}
        for mode in ("partial", "data-then-error", "idle-cpu", "wake-latency", "unnotified",
                     "error-block", "exit-block", "error-state", "readfully-error", "readfully-exit",
                     "to-host-exit", "to-host-error", "to-host-large-exit", "to-host-large-error"):
            code, output, timed_out = run_mode(wait_bin, mode, args.timeout)
            print(f"-- {mode}: rc={code} timed_out={timed_out}")
            print(output)
            check(not timed_out and code == 0, f"wait {mode} failed")
            wait_outputs[mode] = output

        partial = wait_outputs["partial"]
        for expected in ("read1 ptr=1 len=4 data=abcd", "read2 ptr=1 len=4 data=efgh",
                         "readFully ptr=1 data=12345678", "zero-len ptr=1 len=0"):
            check(expected in partial, f"wait partial missing {expected!r}")
        check("data-then-error ptr=0" in wait_outputs["data-then-error"], "wait data-then-error changed upstream error semantics")
        match = re.search(r"idle-cpu cpu_ms=([0-9.]+).*ptr=1 len=1", wait_outputs["idle-cpu"])
        check(match is not None, "wait idle-cpu result mismatch")
        wait_cpu = float(match.group(1))
        check("ptr=1 len=1" in wait_outputs["wake-latency"], "wait wake-latency result mismatch")
        check("ptr=1 len=1" in wait_outputs["unnotified"], "reply from older host was lost")
        check("error-block ptr=0 len=8" in wait_outputs["error-block"], "wait error-block result mismatch")
        check("exit-block ptr=1 len=0" in wait_outputs["exit-block"], "wait exit-block result mismatch")
        check("error-state ptr=0 len=8" in wait_outputs["error-state"], "wait error-state result mismatch")
        check("readfully-error returned_null=1" in wait_outputs["readfully-error"], "wait readfully-error result mismatch")
        check("readfully-exit returned_null=1" in wait_outputs["readfully-exit"], "wait readfully-exit result mismatch")
        for mode, expected in (("to-host-exit", "ptr=1 len=0"), ("to-host-error", "ptr=0 len=8"),
                               ("to-host-large-exit", "ptr=1 len=0"), ("to-host-large-error", "ptr=0 len=8")):
            check(expected in wait_outputs[mode], f"wait {mode} result mismatch")

        print("== original version ==")
        original_outputs = {}
        for mode in ("data-then-error", "idle-cpu", "wake-latency"):
            code, output, timed_out = run_mode(orig_bin, mode, args.timeout)
            print(f"-- {mode}: rc={code} timed_out={timed_out}")
            print(output)
            check(not timed_out and code == 0, f"original {mode} failed")
            original_outputs[mode] = output
        check("data-then-error ptr=0" in original_outputs["data-then-error"], "original data-then-error mismatch")
        match = re.search(r"idle-cpu cpu_ms=([0-9.]+).*ptr=1 len=1", original_outputs["idle-cpu"])
        check(match is not None, "original idle-cpu result mismatch")
        orig_cpu = float(match.group(1))
        check("ptr=1 len=1" in original_outputs["wake-latency"], "original wake-latency result mismatch")
        check(wait_cpu < orig_cpu * 0.5, f"wait idle CPU {wait_cpu:.2f}ms is not below half of original {orig_cpu:.2f}ms")

        for mode in ("error-block", "exit-block", "error-state", "readfully-error",
                     "to-host-exit", "to-host-error", "to-host-large-exit", "to-host-large-error"):
            code, output, timed_out = run_mode(orig_bin, mode, args.timeout)
            print(f"-- original {mode}: rc={code} timed_out={timed_out}")
            print(output)
            check(not timed_out and code == 2 and "TIMEOUT" in output, f"original {mode} should block")

        code, output, timed_out = run_mode(orig_bin, "partial", 1.5)
        print(f"-- original partial: rc={code} timed_out={timed_out}")
        if output:
            print(output)
        check(timed_out, "original partial should hang on zero-length read")

        print(f"PASS: idle-cpu original={orig_cpu:.2f}ms wait={wait_cpu:.2f}ms ({wait_cpu / orig_cpu * 100:.1f}%)")
        return 0
    finally:
        if args.keep:
            print("kept build directory:", work)
        else:
            shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
