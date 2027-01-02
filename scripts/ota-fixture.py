#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Generate synthetic Android OTA v2 containers for SAF and JVM tests.

Never flash these files. The default images are test patterns; both signatures
are placeholders. Optional --dp11 wraps a local, hash-pinned unmodified GSI for
a full-size extraction round trip. Never redistribute generated images.
Field IDs follow AOSP update_engine/update_metadata.proto (Apache-2.0), blob
6d16da40e53720078b2e4f3689dbb296eb325bee. The test Python has no protobuf
package. Only unsigned and byte fields are needed for these fixed messages.
"""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import bz2
import hashlib
import io
import lzma
from pathlib import Path
import struct
import tempfile
import zipfile

OUT = Path(__file__).resolve().parents[1] / "target/v2417a-native/ota-check"
BLOCK = 4096
PARTITIONS = ("system", "boot", "system_ext", "product", "vendor", "odm")
REPLACE, BZ, ZERO, XZ = 0, 1, 6, 8
LAYOUT = {
    XZ: ((160, 96), (0, 64)),  # Disjoint destinations in descending order.
    BZ: ((65, 63),),
    REPLACE: ((64, 1),),
    ZERO: ((128, 32),),
}


def varint(number: int) -> bytes:
    if not 0 <= number < 2**64:
        raise ValueError("invalid unsigned fixture field")
    out = bytearray()
    while number >= 128:
        out.append(128 | (number & 127))
        number >>= 7
    out.append(number)
    return bytes(out)


def field(tag: int, value: int | bytes) -> bytes:
    if isinstance(value, int):
        return varint(tag << 3) + varint(value)
    return varint((tag << 3) | 2) + varint(len(value)) + value


def sha(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()


def pattern(name: str, index: int) -> bytes:
    if 128 <= index < 160:
        return bytes(BLOCK)
    marker = f"OPENAVM TEST ONLY | {name} | block {index:03d}\n".encode("ascii")
    return marker.ljust(BLOCK, bytes([index]))


def operations(image: bytes, data: bytearray) -> bytes:
    encoded = {}
    for kind, spans in LAYOUT.items():
        raw = b"".join(image[start * BLOCK:(start + count) * BLOCK] for start, count in spans)
        if kind == XZ:
            packed = lzma.compress(raw, format=lzma.FORMAT_XZ, preset=3)
            assert lzma.decompress(packed) == raw
        elif kind == BZ:
            packed = bz2.compress(raw)
            assert bz2.decompress(packed) == raw
        elif kind == ZERO:
            assert not any(raw)
            packed = b""
        else:
            packed = raw
        step = field(1, kind)
        if packed:
            step += field(2, len(data)) + field(3, len(packed)) + field(8, sha(packed))
            data.extend(packed)
        for start, count in spans:
            step += field(6, field(1, start) + field(2, count))
        encoded[kind] = field(8, step)
    # The manifest's operation order differs from the payload data order.
    return b"".join(encoded[kind] for kind in (REPLACE, ZERO, XZ, BZ))


def fixture(
    parts: dict[str, tuple[bytes, bytes]], data: bytes, bad: bool, *,
    metadata_extra: bytes = b"", duplicate_system: bool = False, partial: bool = False,
    corrupt: bool = False,
) -> bytes:
    if corrupt:
        # Recompute the outer hashes after flipping one byte in the last raw
        # replacement. The manifest still carries the original per-operation
        # digest, so full inspection passes but extraction rejects the block.
        damaged = bytearray(data)
        damaged[-1] ^= 1
        data = bytes(damaged)
    metadata_sig = field(1, field(2, b"TEST ONLY metadata"))
    payload_sig = field(1, field(2, b"TEST ONLY payload"))
    manifest = field(3, BLOCK) + field(4, len(data)) + field(5, len(payload_sig))
    for name, (digest, steps) in parts.items():
        if bad and name == "system":
            digest = bytes([digest[0] ^ 1]) + digest[1:]
        info = field(1, BLOCK * 256) + field(2, digest)
        manifest += field(13, field(1, name.encode("ascii")) + field(7, info) + steps)
    group = field(1, b"test_dynamic") + field(2, 5 * BLOCK * 256)
    group += b"".join(field(3, p.encode("ascii")) for p in PARTITIONS if p != "boot")
    manifest += field(15, field(1, group) + field(2, 1))
    if duplicate_system:
        digest, steps = parts["system"]
        info = field(1, BLOCK * 256) + field(2, digest)
        manifest += field(13, field(1, b"system") + field(7, info) + steps)
    if partial:
        manifest += field(12, 7) + field(16, 1)
    metadata = struct.pack(">4sQQI", b"CrAU", 2, len(manifest), len(metadata_sig)) + manifest
    payload = metadata + metadata_sig + data + payload_sig
    props = b""
    for key, content in ((b"FILE", payload), (b"METADATA", metadata)):
        props += key + b"_SIZE=" + str(len(content)).encode("ascii") + b"\n"
        props += key + b"_HASH=" + base64.b64encode(sha(content)) + b"\n"
    stream = io.BytesIO()
    with zipfile.ZipFile(stream, "w") as archive:
        for name, value in (
            ("payload.bin", payload),
            ("payload_properties.txt", props),
            ("META-INF/com/android/metadata",
             b"ota-type=AB\npre-device=openavm_lab\npost-build-incremental=TEST_ONLY\n" + metadata_extra),
        ):
            entry = zipfile.ZipInfo(name, date_time=(2000, 1, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = 0o100644 << 16
            archive.writestr(entry, value, compress_type=zipfile.ZIP_STORED)
    with zipfile.ZipFile(stream) as archive:
        assert archive.testzip() is None
        assert archive.read("payload.bin") == payload
    return stream.getvalue()


def save(name: str, data: bytes) -> None:
    path = OUT / name
    if path.exists():
        if path.read_bytes() != data:
            raise FileExistsError(f"refusing to replace {path}")
    else:
        with path.open("xb") as output:
            output.write(data)
    print(f"{sha(data).hex()}  {name}  ({len(data)} bytes)")


def large_fixture(image: Path) -> None:
    expected = "2bc98fa49890e220e7b9b0a3386b07afccdbf6326208320985cc134007857554"
    size = 2133286912
    if image.stat().st_size != size:
        raise ValueError("input must be the pinned DP11 GSI")
    target = OUT / "OpenAVM-DP11-TEST.zip"
    if target.exists():
        raise FileExistsError(target)
    image_hash = hashlib.sha256()
    steps = bytearray()
    offset = 0

    def encode(raw: bytes) -> bytes:
        return lzma.compress(raw, preset=0, format=lzma.FORMAT_XZ)

    with tempfile.TemporaryFile(dir=OUT) as body, image.open("rb") as source:
        with ThreadPoolExecutor(max_workers=4) as pool:
            while offset < size:
                pieces = [source.read(4 * 1024 * 1024) for _ in range(4)]
                if not pieces[0]:
                    raise EOFError("truncated GSI")
                for raw, packed in zip(pieces, pool.map(encode, pieces), strict=True):
                    if not raw:
                        break
                    image_hash.update(raw)
                    extent = field(1, offset // BLOCK) + field(2, len(raw) // BLOCK)
                    step = field(1, XZ) + field(2, body.tell()) + field(3, len(packed))
                    steps.extend(field(8, step + field(6, extent) + field(8, sha(packed))))
                    body.write(packed)
                    offset += len(raw)
        if image_hash.hexdigest() != expected or offset != size:
            raise ValueError("GSI hash mismatch")
        info = field(1, size) + field(2, image_hash.digest())
        manifest = field(3, BLOCK) + field(13, field(1, b"system") + field(7, info) + bytes(steps))
        metadata = struct.pack(">4sQQI", b"CrAU", 2, len(manifest), 0) + manifest
        digest = hashlib.sha256(metadata)
        body.seek(0)
        with zipfile.ZipFile(target, "x", compression=zipfile.ZIP_STORED) as archive:
            with archive.open("payload.bin", "w", force_zip64=True) as out:
                out.write(metadata)
                while piece := body.read(1024 * 1024):
                    out.write(piece)
                    digest.update(piece)
            props = (f"FILE_SIZE={len(metadata) + body.tell()}\n"
                     f"FILE_HASH={base64.b64encode(digest.digest()).decode()}\n"
                     f"METADATA_SIZE={len(metadata)}\n"
                     f"METADATA_HASH={base64.b64encode(sha(metadata)).decode()}\n")
            archive.writestr("payload_properties.txt", props)
            archive.writestr("META-INF/com/android/metadata",
                             "ota-type=AB\npre-device=openavm_dp11\npost-build-incremental=TEST_ONLY\n")
    print(f"{target.name} {target.stat().st_size} bytes, payload SHA-256 {digest.hexdigest()}")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dp11", type=Path)
    args = parser.parse_args()
    OUT.mkdir(parents=True, exist_ok=True)
    if args.dp11:
        large_fixture(args.dp11)
        return

    def build(part_names: tuple[str, ...]) -> tuple[dict[str, tuple[bytes, bytes]], bytes]:
        parts = {}
        data = bytearray()
        for name in part_names:
            image = b"".join(pattern(name, i) for i in range(256))
            parts[name] = sha(image), operations(image, data)
        return parts, bytes(data)

    parts, data = build(PARTITIONS)
    good = fixture(parts, data, False)
    bad = fixture(parts, data, True)
    with zipfile.ZipFile(io.BytesIO(good)) as a, zipfile.ZipFile(io.BytesIO(bad)) as b:
        # Only the system digest changes inside payload.bin. Both outer hashes
        # and the ZIP CRCs are recomputed, so this must fail at partition check.
        assert sum(x != y for x, y in zip(a.read("payload.bin"), b.read("payload.bin"), strict=True)) == 1
    save("OpenAVM-OTA-LAB.zip", good)
    save("OpenAVM-OTA-BAD.zip", bad)
    save("OpenAVM-OTA-INCREMENTAL.zip", fixture(
        parts, data, False, metadata_extra=b"pre-build-incremental=OLD_TEST\n"))
    missing_parts, missing_data = build(tuple(p for p in PARTITIONS if p != "system"))
    save("OpenAVM-OTA-NOSYSTEM.zip", fixture(missing_parts, missing_data, False))
    save("OpenAVM-OTA-DUPLICATE.zip", fixture(parts, data, False, duplicate_system=True))
    save("OpenAVM-OTA-PARTIAL.zip", fixture(parts, data, False, partial=True))
    save("OpenAVM-OTA-OPDATA-BAD.zip", fixture(parts, data, False, corrupt=True))
    expected = "".join(f"{digest.hex()}  {name}.img\n" for name, (digest, _) in parts.items() if name != "boot")
    save("partitions.sha256", expected.encode("ascii"))


if __name__ == "__main__":
    main()
