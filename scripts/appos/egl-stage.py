#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Stage the verified Cuttlefish 17174557 graphics HALs in a fresh AppOS Debug build."""

import gzip
import hashlib
import os
import re
import runpy
import stat
import subprocess
import sys
from pathlib import Path


ASSETS = Path(__file__).resolve().parents[2] / "host-app/app/src/debug/assets"
MANIFEST = "8f2e262fe4a049be1a958f8d417092f0638c0a0c138c97f94b894ef8e6350db5"
LICENSE = "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30"
DRIVER = "vulkan.pastel.so"
LIBS = (DRIVER, "libbase.so", "libc++.so", "libcutils.so", "libhardware.so")
GRALLOC = "5ea8703632f15e85ed77cc23f58e9f596a2055a0ce7a878b3aace9aef6c485c7"
COMPOSER = ASSETS.parents[1] / "main/java/org/openavm/userspace/GuestComposer.kt"


def composer_pins(source: str) -> str:
    """Share the exact local-cache allowlist with GuestComposer, without bundling its binaries."""
    constants = dict(re.findall(r'^private const val (SERVICE|FRAGMENT|NOTICE) = "([\w.-]+)"$',
                                source, re.MULTILINE))
    entries = source.partition("internal val composerPins = mapOf(\n")[2].partition("\n)")[0]
    pattern = r'\s*(SERVICE|FRAGMENT|NOTICE|"[a-zA-Z0-9_@.-]+\.so") to \(([0-9_]+) to\s+"([0-9a-f]{64})"\),'
    rows = re.findall(pattern, entries)
    if len(constants) != 3 or len(rows) != 15 or re.sub(pattern, "", entries).strip():
        raise ValueError("unexpected Cuttlefish Composer manifest")
    names = set()
    out = [f'const {key}: &str = "{value}";' for key, value in constants.items()]
    out.append('const COMPOSER: &[(&str, u64, &str)] = &[')
    for token, length, digest in rows:
        name = constants.get(token, token.strip('"'))
        if name in names or name.startswith(".") or not 0 < int(length) <= 524288:
            raise ValueError("invalid Composer entry")
        names.add(name)
        out.append(f'    ("{name}", {int(length)}, "{digest}"),')
    if not set(constants.values()).issubset(names):
        raise ValueError("incomplete Composer manifest")
    return "\n".join(out + ["];",""])


def companion_pins(raw: bytes, audio: bool = False) -> str:
    """Only generate digests. Companion APK/APEX payloads stay outside the build."""
    raw = raw.replace(b"\r\n", b"\n").rstrip(b"\n")
    expected = ("e0b473132e80883cfa48e4c8525aa77b87cfa2d6e911e8a0e324cee8e76e38bd" if audio else
                "31be08332d05e5e2f0b1074ed00f5e9489c436a9bde0321681f685598c69d860")
    if hashlib.sha256(raw).hexdigest() != expected:
        raise ValueError("unexpected graphics or companion manifest")
    rows = [line.split("  ") for line in raw.decode("ascii").splitlines()]
    out = []
    kinds = ("audio",) if audio else ("health", "power")
    for kind in kinds:
        out.append(f"const {kind.upper()}_PINS: Pins = &[")
        for sha, size, relative in rows:
            if relative.startswith(kind + "/"):
                out.append(f'    ("{Path(relative).name}", {int(size)}, "{sha}"),')
        out.append("];")
    return "\n".join(out + [""])


def checked(path: Path, digest: str) -> bytes:
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_size > 28_672_328:
        raise ValueError(f"expected bounded regular file: {path}")
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"unexpected SHA-256: {path}")
    return data


def gralloc(vendor: Path, assets: Path) -> None:
    # This separate manifest covers exactly 17 HAL files and nine license
    # texts already in the Debug assets. Normalize the repository file only.
    src = Path(__file__).resolve().parent
    raw = (src / "egl-gralloc.sha256").read_bytes().replace(b"\r\n", b"\n")
    if hashlib.sha256(raw).hexdigest() != GRALLOC:
        raise ValueError("unexpected Cuttlefish gralloc manifest")
    out = vendor / "gralloc"
    out.mkdir()
    for row in raw.decode("ascii").splitlines():
        digest, relative = row.split("  ")
        path = assets / relative
        for folder in Path(relative).parents:
            if not stat.S_ISDIR((assets / folder).lstat().st_mode):
                raise ValueError(f"unsafe gralloc asset directory: {folder}")
        data = checked(path, digest)
        if relative.startswith("probes/"):
            with (out / path.name).open("xb") as library:
                library.write(data)
    with (vendor / "openavm_egl.rs").open("xb") as module:
        module.write((src / "openavm_egl.rs").read_bytes())
    # Only the measured memory configuration, never the host's config.gz.
    with (vendor / "v2417a.config.gz").open("xb") as fragment:
        fragment.write(gzip.compress(b"CONFIG_ARM64_4K_PAGES=y\nCONFIG_VMAP_STACK=y\n", mtime=0))
    with (vendor / "composer_pins.rs").open("x", encoding="ascii", newline="\n") as output:
        output.write(composer_pins(COMPOSER.read_text(encoding="utf-8")))
        output.write(companion_pins((src / "companion-17174557.txt").read_bytes()))
        output.write(companion_pins((src / "audio-17174557.txt").read_bytes(), audio=True))


def stage_goldfish(vendor: Path, original: bytes, ranchu: Path | None = None,
                   mesa: Path | None = None) -> None:
    src = Path(__file__).resolve().parent
    goldfish = runpy.run_path(str(src / "goldfish-stage.py"))
    asg_driver = "None"
    mesa_data = None
    if mesa is not None:
        mesa_data = goldfish["mesa_vulkan"](mesa, os.environ.get("APPOS_READELF", "llvm-readelf"))
        asg_driver = 'Some(include_bytes!("mesa.ranchu"))'
    pair = "None"
    ranchu_pair = None
    if ranchu is not None:
        ranchu_pair = goldfish["gralloc_pair"](ranchu, os.environ.get("APPOS_READELF", "llvm-readelf"))
        pair = 'Some((include_bytes!("allocator.ranchu"), include_bytes!("mapper.ranchu.so")))'
    if mesa_data is not None:
        with (vendor / "mesa.ranchu").open("xb") as out:
            out.write(mesa_data)
        print(f"Mesa Vulkan (ASG) sha256={hashlib.sha256(mesa_data).hexdigest()}")
    if ranchu_pair is not None:
        for name, data in (("allocator.ranchu", ranchu_pair[0]), ("mapper.ranchu.so", ranchu_pair[1])):
            with (vendor / name).open("xb") as out:
                out.write(data)
            print(f"Ranchu {name} sha256={hashlib.sha256(data).hexdigest()}")
    with (vendor / "goldfish_pins.rs").open("x", encoding="ascii", newline="\n") as output:
        output.write(f"const FRAMEWORK_GRALLOC: Option<(&[u8], &[u8])> = {pair};\n")
        output.write(f"const ASG_VULKAN: Option<&[u8]> = {asg_driver};\n")
        for profile, flags in (("GOLDFISH", {}), ("GOLDFISH_VULKAN", {"vulkan": True}),
                               ("GOLDFISH_RADIO", {"radios": True})):
            output.write(f"const {profile}_PINS: Pins = &[\n")
            for name, (size, digest) in goldfish["pinned_files"](**flags).items():
                output.write(f'    ("{name}", {size}, "{digest}"),\n')
            output.write("];\n")
    with (vendor / "goldfish.rc").open("xb") as output:
        output.write((src / "goldfish.rc").read_bytes().replace(b"\r\n", b"\n"))
    with (vendor / "display_port_0.xml").open("xb") as output:
        output.write((src / "display_port_0.xml").read_bytes().replace(b"\r\n", b"\n"))
    with (vendor / "goldfish.prop").open("xb") as output:
        output.write(original.replace(b"ro.hardware.egl=angle\n", b"ro.hardware.egl=emulation\n"))
        output.write(b"ro.hardware.gralloc=ranchu\n")


def stage(vendor: Path, assets: Path = ASSETS, *, ranchu: Path | None = None,
          mesa: Path | None = None) -> None:
    prop = vendor / "build.prop"
    if not stat.S_ISDIR(vendor.lstat().st_mode) or not stat.S_ISREG(prop.lstat().st_mode):
        raise ValueError("expected a fresh AppOS Vendor build directory")
    original = prop.read_bytes()
    keys = [line.partition(b"=")[0].strip() for line in original.splitlines()]
    if (not original.endswith(b"\n") or b"ro.hardware.egl=angle" not in original.splitlines()
            or b"ro.hardware.vulkan" in keys or b"ro.vulkan.apex" in keys):
        raise ValueError("expected ANGLE and no existing Vulkan selection")

    # The same assets and license are already packaged in the Debug variant.
    # Never take a path from a manifest, from the Guest or from its writable state.
    probes = assets / "probes"
    for directory in (assets, probes, probes / "swiftshader", probes / "swiftshader/lib64",
                      assets / "licenses", assets / "licenses/swiftshader"):
        if not stat.S_ISDIR(directory.lstat().st_mode):
            raise ValueError(f"unsafe asset directory: {directory}")
    checked(assets / "licenses/swiftshader/LICENSE.txt", LICENSE)
    rows = checked(probes / "swiftshader.sha256", MANIFEST).decode("ascii").splitlines()
    destination = vendor / "egl"
    destination.mkdir()
    for name, row in zip(LIBS, rows, strict=True):
        digest, listed = row.split("  ")
        if listed != name:
            raise ValueError("unexpected SwiftShader file list")
        source = probes if name == DRIVER else probes / "swiftshader/lib64"
        data = checked(source / name, digest)
        with (destination / name).open("xb") as output:
            output.write(data)
    gralloc(vendor, assets)
    stage_goldfish(vendor, original, ranchu, mesa)
    # Publish the property only after every dependency has been checked.
    updated = vendor / "egl.prop"
    with updated.open("xb") as output:
        output.write(original + b"ro.hardware.vulkan=pastel\n")
    os.replace(updated, prop)
    print("Cuttlefish 17174557: verified Guest SwiftShader, minigbm allocator, Mapper 5 and notices")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit("usage: egl-stage.py APPOS_VENDOR_BUILD_DIR")
    try:
        root = os.environ.get("OPENAVM_RANCHU_GRALLOC")
        mesa = os.environ.get("OPENAVM_RANCHU_VULKAN")
        stage(Path(sys.argv[1]), ranchu=Path(root) if root else None, mesa=Path(mesa) if mesa else None)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        sys.exit(f"egl-stage: {error}")
