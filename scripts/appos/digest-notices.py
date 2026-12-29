# SPDX-License-Identifier: AGPL-3.0-only
"""Collect the MIT notices for the pinned additional unpacker dependencies."""
import json
import sys
from pathlib import Path

required = {
    "sha2": "0.11.3", "cpufeatures": "0.3.2", "digest": "0.11.3",
    "block-buffer": "0.12.3", "crypto-common": "0.2.2", "hybrid-array": "0.4.16",
}
for package in json.load(sys.stdin)["packages"]:
    name, version = package["name"], package["version"]
    if required.get(name) != version:
        continue
    if package["license"] not in ("MIT OR Apache-2.0", "Apache-2.0 OR MIT"):
        raise SystemExit(f"Review license for {name} {version}")
    notice = Path(package["manifest_path"]).with_name("LICENSE-MIT").read_bytes()
    if not notice.strip():
        raise SystemExit(f"Missing MIT notice for {name} {version}")
    sys.stdout.buffer.write(f"\n\n{name} {version} (MIT)\n\n".encode() + notice)
    del required[name]
if required:
    raise SystemExit(f"Missing dependency notices: {required}")
