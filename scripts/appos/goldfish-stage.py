#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Build private ARM64 Goldfish caches from an extracted Vendor.

Usage: python goldfish-stage.py VENDOR_ROOT LLVM_READELF [--vulkan|--radios]
Vulkan and the optional CP2A radio services use separate archives.
Input: sdk_phone64_arm64 CE4A.260930.018 / 17096306. No downloads or APK assets.
"""

import gzip
import hashlib
import io
import re
import runpy
import stat
import subprocess
import sys
import tarfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
CHECKED = runpy.run_path(str(HERE / "stage-vendor.py"))["checked"]
PINS = "8660dae507dd0f108c2410927b04a371c974a18db59d9d54bf6a501654f5c18d"
BUNDLE = "openavm-goldfish-17096306"
VK_DRIVER = "vulkan.ranchu.so"
VK_PINS = "3e54a2f4ee750e18d9df088390600026543b0c8e924bcbdf656df00085a58471"
RADIO_PINS = "7c822580f30d95fdb426ca78250f6297af60782e6a42fc42576709f7da8e5fa7"
RADIOS = {"android.hardware.bluetooth-service.default", "android.hardware.wifi-service"}
RADIO_CONFIG = {"bluetooth-service-default.xml", "android.hardware.wifi-service.xml"}
RADIO_FEATURES = {"android.hardware.bluetooth.xml", "android.hardware.wifi.xml"}
RADIO_INIT = {"bluetooth-service-default.rc", "android.hardware.wifi-service.rc"}
NOTICE = "NOTICE.xml.gz"
SERVICES = {"android.hardware.graphics.allocator-service.ranchu",
            "android.hardware.graphics.composer3-service.ranchu"}
EGL = {"libEGL_emulation.so", "libGLESv1_CM_emulation.so", "libGLESv2_emulation.so"}
SYSTEM = {"libbinder_ndk.so", "libc.so", "libdl.so", "liblog.so", "libm.so",
          "libnativewindow.so", "libsync.so", "libvndksupport.so"}


def source(name: str) -> str:
    if not re.fullmatch(r"[a-zA-Z0-9_+@.-]+", name) or name.startswith("."):
        raise ValueError("invalid Goldfish filename")
    if name == NOTICE:
        return f"etc/{name}"
    if name in SERVICES or name in RADIOS:
        return f"bin/hw/{name}"
    if name in RADIO_FEATURES:
        return f"etc/permissions/{name}"
    if name in RADIO_INIT:
        return f"etc/init/{name}"
    if name in EGL:
        return f"lib64/egl/{name}"
    if name in {"mapper.ranchu.so", VK_DRIVER}:
        return f"lib64/hw/{name}"
    if name in {"allocator.xml", "mapper.ranchu.xml", "hwc3.xml"} or name in RADIO_CONFIG:
        return f"etc/vintf/manifest/{name}"
    if name.endswith(".so") and name not in SYSTEM:
        return f"lib64/{name}"
    raise ValueError(f"unexpected Goldfish input: {name}")


def elf_dependencies(path: Path, readelf: str, symbol: str = "") -> set[str]:
    elf = subprocess.check_output([readelf, "-W", "-h", "-d", "-l", "--dyn-syms", str(path)], text=True)
    loads = re.findall(r"^\s*LOAD\s+.*\s(0x[0-9a-fA-F]+)\s*$", elf, re.MULTILINE)
    if not re.search(r"Machine:\s+AArch64", elf) or not loads or any(int(a, 16) < 16384 for a in loads):
        raise ValueError(f"unexpected ARM64 ELF or LOAD alignment: {path.name}")
    if symbol and not re.search(rf"\b{re.escape(symbol)}\b", elf):
        raise ValueError(f"missing {symbol}: {path.name}")
    if symbol == "HMI" and (
        re.findall(r"\(SONAME\).*?\[([^\]]+)\]", elf) != [VK_DRIVER]
        or not re.search(r"\bOBJECT\s+GLOBAL\s+DEFAULT\s+\d+\s+HMI\s*$", elf, re.MULTILINE)
    ):
        raise ValueError("expected a Ranchu Vulkan HAL with a defined module")
    return set(re.findall(r"\(NEEDED\).*?\[([^\]]+)\]", elf))


def gralloc_pair(root: Path, readelf: str) -> tuple[bytes, bytes]:
    """Trusted local builds of both patched HALs. Never mix in a stock half."""
    base = pinned_files()
    pair = []
    for name, symbol in (("android.hardware.graphics.allocator-service.ranchu", "AServiceManager_addService"),
                         ("mapper.ranchu.so", "AIMapper_loadIMapper")):
        path = root / source(name)
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= 2**20:
            raise ValueError(f"expected bounded regular file: {name}")
        deps = elf_dependencies(path, readelf, symbol)
        if deps - SYSTEM - base.keys() or "libOpenglSystemCommon.so" not in deps:
            raise ValueError(f"unexpected Ranchu dependencies: {name}")
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() == base[name][1]:
            raise ValueError(f"unmodified Goldfish binary: {name}")
        pair.append(data)
    return pair[0], pair[1]


def mesa_vulkan(root: Path, readelf: str) -> bytes:
    """Optional trusted build inputs. Never accept replacement HALs from the device."""
    driver = root / VK_DRIVER
    for path in (driver, root / "NOTICE.txt"):
        info = path.lstat()
        if not stat.S_ISREG(info.st_mode) or not 0 < info.st_size <= 16 * 1024 * 1024:
            raise ValueError(f"expected bounded regular file: {path.name}")
    if not (root / "NOTICE.txt").read_text(encoding="utf-8").strip():
        raise ValueError("missing Mesa notices")
    pins = pinned_files(vulkan=True)
    deps = elf_dependencies(driver, readelf, "HMI")
    libraries = {name for name in pins if name.endswith(".so") and name != VK_DRIVER}
    if (any(not name.endswith(".so") for name in deps)
            or deps - SYSTEM - libraries
            or "libOpenglCodecCommon.so" not in deps):
        raise ValueError("unexpected Mesa Vulkan dependencies")
    data = driver.read_bytes()
    if hashlib.sha256(data).hexdigest() == pins[VK_DRIVER][1]:
        raise ValueError("unmodified Goldfish Vulkan driver")
    return data


def closure(root: Path, readelf: str, *, vulkan: bool = False, radios: bool = False) -> set[str]:
    # EGL loads both interfaces via dlopen. The mapper is selected by suffix.
    pending = set(RADIOS) if radios else SERVICES | EGL | {"mapper.ranchu.so"}
    if vulkan:
        pending.add(VK_DRIVER)
    seen = set()
    while pending:
        name = pending.pop()
        path = root / source(name)
        seen.add(name)
        pending.update(elf_dependencies(path, readelf) - SYSTEM - seen)
    return seen


def manifest(name: str, digest: str) -> bytes:
    raw = (HERE / name).read_bytes().replace(b"\r\n", b"\n").rstrip(b"\n")
    if hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("unexpected Goldfish manifest")
    return raw


def pinned_files(*, vulkan: bool = False, radios: bool = False) -> dict[str, tuple[int, str]]:
    """One allowlist for the local archive and the Guest's compiled verifier."""
    if radios and vulkan:
        raise ValueError("radio services and graphics are separate profiles")
    raw = manifest("goldfish-radio-17096306.txt", RADIO_PINS) if radios else manifest("goldfish-17096306.txt", PINS)
    if vulkan:
        raw += b"\n" + manifest("goldfish-vulkan-17096306.txt", VK_PINS)
    pins = {}
    for row in raw.decode("ascii").splitlines():
        digest, length, name = row.split("  ")
        if name in pins:
            raise ValueError(f"duplicate Goldfish library: {name}")
        pins[name] = (int(length), digest)
    return pins


def stage(root: Path, readelf: str, *, vulkan: bool = False, radios: bool = False) -> Path:
    bundle = BUNDLE + ("-radios" if radios else "-vulkan" if vulkan else "")
    files = {name: CHECKED(root / source(name), length, digest)
             for name, (length, digest) in pinned_files(vulkan=vulkan, radios=radios).items()}
    configs = RADIO_CONFIG | RADIO_FEATURES | RADIO_INIT if radios else {"allocator.xml", "mapper.ranchu.xml", "hwc3.xml"}
    expected = files.keys() - {NOTICE} - configs
    deps = closure(root, readelf, vulkan=vulkan, radios=radios)
    if radios:
        # Shared support libraries are already supplied by the graphics cache.
        base = pinned_files()
        for name in deps & base.keys():
            CHECKED(root / source(name), *base[name])
        deps -= base.keys()
    if deps != expected or not configs <= files.keys():
        raise ValueError("incomplete or unused Goldfish libraries")
    # Keep the pinned aggregate intact. It contains unrelated malformed XML.
    notices = gzip.decompress(files[NOTICE])
    for name in files.keys() - {NOTICE}:
        if f">/vendor/{source(name)}</file-name>".encode("ascii") not in notices:
            raise ValueError(f"missing Goldfish notice: {name}")
    out = HERE.parents[1] / "target/goldfish-37.2" / f"{bundle}.tar"
    out.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(out, "w", format=tarfile.USTAR_FORMAT) as archive:
        folder = tarfile.TarInfo(bundle)
        folder.type = tarfile.DIRTYPE
        folder.mode = 0o700
        archive.addfile(folder)
        for name, data in files.items():
            info = tarfile.TarInfo(f"{bundle}/{name}")
            info.mode = 0o600
            info.size = len(data)
            archive.addfile(info, io.BytesIO(data))
    return out


if __name__ == "__main__":
    if len(sys.argv) != 3 and not (len(sys.argv) == 4 and sys.argv[3] in ("--vulkan", "--radios")):
        sys.exit(__doc__)
    try:
        print(stage(Path(sys.argv[1]), sys.argv[2], vulkan=sys.argv[3:] == ["--vulkan"],
                    radios=sys.argv[3:] == ["--radios"]))
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        sys.exit(f"goldfish-stage: {exc}")
