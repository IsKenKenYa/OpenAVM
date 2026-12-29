#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Stage Cuttlefish 17174557 Guest policy and its notice from the local CI cache."""

import gzip
import hashlib
import json
import stat
import sys
from pathlib import Path


# Android CI aosp_cf_arm64_only_phone-userdebug / installed-files-vendor.json.
# Pinning the complete manifest fixes the hashes AND the set of policy inputs.
CACHE = Path(__file__).resolve().parents[2] / "target/softgpu/cf"
MANIFEST = "03f0ffefe3af583845683cd7c2b154b7985c78320473efa73765046f488dd27d"
NOTICE_GZ = "6b3091b90dac4d005ce25bdc96330bbcc172a48ff2fefaf71067ec91db1ad656"
CONTENT_ID = b"6553f4761e321f456cf3df6e01369579"
LICENSE = "b47111d28fd993d66e60fcfd547c07b66ace8d7039c75844fd800325128b7fa9"
PREFIX = "/vendor/etc/selinux/"


def checked(path: Path, size: int, digest: str) -> bytes:
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_size != size:
        raise ValueError(f"unexpected file type or size: {path}")
    data = path.read_bytes()
    if len(data) != size or hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"SHA-256 mismatch: {path}")
    return data


def inputs(cache: Path) -> tuple[dict[str, bytes], bytes]:
    rows = json.loads(checked(cache / "installed-files-vendor.json", 80336, MANIFEST))
    etc = cache / "VENDOR/etc"
    notices = gzip.decompress(checked(etc / "NOTICE.xml.gz", 98043, NOTICE_GZ))
    files = {}
    for row in rows:
        path = row["Name"]
        if not path.startswith(PREFIX):
            continue
        name = path[len(PREFIX):]
        if not name or Path(name).name != name or name in files:
            raise ValueError(f"invalid or duplicate policy path: {path}")
        tag = (b'<file-name contentId="' + CONTENT_ID + b'" lib="system/sepolicy">'
               + path.encode("ascii") + b"</file-name>")
        if notices.count(tag) != 1:
            raise ValueError(f"missing or ambiguous license: {path}")
        files[name] = checked(etc / "selinux" / name, row["Size"], row["SHA256"])
    if len(files) != 14 or any(files[k] != b"202604\n" for k in
                               ("plat_sepolicy_vers.txt", "genfs_labels_version.txt")):
        raise ValueError("expected Cuttlefish 202604 policy inputs")

    # An unrelated entry makes the aggregate XML malformed. Extract only the
    # pinned CDATA section, retaining all disclaimer and warranty language.
    marker = b'<file-content contentId="' + CONTENT_ID + b'"><![CDATA['
    if notices.count(marker) != 1:
        raise ValueError("missing or duplicate sepolicy notice")
    text, end, _ = notices.partition(marker)[2].partition(b"]]></file-content>")
    text = text.replace(b"&#xA;", b"\n")
    if not end or hashlib.sha256(text).hexdigest() != LICENSE:
        raise ValueError("unexpected sepolicy notice")
    return files, text


def production_policy(cil: bytes) -> bytes:
    """Only remove explicit userdebug grants. Never relax a platform assertion."""
    if hashlib.sha256(cil).hexdigest() != "e41146bcc6ad13318d1ca5f20c4f03279afb387f934477eb8f7c0067af849b63":
        raise ValueError("unrecognized Cuttlefish vendor policy")
    # This revision has 8 grants targeting su, two for atrace debugfs and
    # one for GPU JIT in processes including system_server. Keep all denials.
    lines = cil.splitlines(keepends=True)
    def debug_grant(line: bytes) -> bool:
        if not line.startswith(b"(allow "):
            return False
        target = line.split(maxsplit=3)[2]
        return target in (b"su_202604", b"debugfs_tracing_debug_202604") or (
            line == b"(allow gpu_sphal_domain self (process (execmem)))\n"
        )

    kept = [line for line in lines if not debug_grant(line)]
    result = b"".join(kept)
    if len(lines) - len(kept) != 11 or hashlib.sha256(result).hexdigest() != (
        "a0c6ee1c9df66d2c73e51fd94f9b948f0b8cdfff7fd65f9fedcf7fc9eac57e4a"
    ):
        raise ValueError("unexpected restricted Vendor policy")
    return result


def stage(vendor: Path, notices: Path) -> None:
    if vendor.is_symlink() or notices.is_symlink() or notices.resolve().is_relative_to(vendor.resolve()):
        raise ValueError("expected separate Vendor and notice directories")
    if vendor.exists() and any(vendor.iterdir()):
        raise ValueError(f"Vendor root must be empty: {vendor}")
    files, text = inputs(CACHE)
    files["vendor_sepolicy.cil"] = production_policy(files["vendor_sepolicy.cil"])
    notices.mkdir(parents=True, exist_ok=True)
    with (notices / "cuttlefish-sepolicy-17174557.txt").open("xb") as out:
        out.write(text)
    dest = vendor / "etc/selinux"
    dest.mkdir(parents=True)
    for name, data in files.items():
        with (dest / name).open("xb") as out:
            out.write(data)
    print(f"Cuttlefish 17174557: staged {len(files)} verified SELinux files for 202604")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: stage-vendor.py EMPTY_VENDOR_ROOT NOTICE_DIR")
    try:
        stage(Path(sys.argv[1]), Path(sys.argv[2]))
    except (OSError, ValueError) as exc:
        sys.exit(f"stage-vendor: {exc}")
