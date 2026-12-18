#!/usr/bin/env python3
"""Build and verify bit-exact RCDELTA1 binary patches between two signed Android APKs.

Matches identical raw ZIP entry payloads (such as the large ubuntu-rootfs.tgz asset and
unchanged native libraries/resources) across arbitrary offset shifts, emits OP_COPY
references to the installed base APK, and gzip-compresses changed ranges via OP_ZDATA.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import os
import struct
import sys
import tempfile
import zipfile
from pathlib import Path

MAGIC = b"RCDELTA1"
OP_END = 0x00
OP_COPY = 0x01
OP_ZDATA = 0x02
MIN_ZIP_ENTRY_COPY_BYTES = 512
ZDATA_CHUNK_BYTES = 8 * 1024 * 1024


def _sha256_file(path: Path) -> bytes:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(1024 * 1024):
            h.update(chunk)
    return h.digest()


def _zip_payload_spans(apk_bytes: memoryview) -> list[tuple[int, int]]:
    """Return (payload_start, payload_end) byte offsets inside apk_bytes for ZIP entries."""
    spans: list[tuple[int, int]] = []
    # zipfile handles reading directly from a memory-backed buffer via BytesIO/file
    raise NotImplementedError


def _collect_zip_entries(apk_path: Path, data: memoryview) -> list[tuple[int, int, int]]:
    """Return list of (payload_start, payload_end, header_start) for ZIP entries."""
    entries: list[tuple[int, int, int]] = []
    with zipfile.ZipFile(apk_path, "r") as zf:
        for info in zf.infolist():
            hoff = info.header_offset
            if hoff < 0 or hoff + 30 > len(data):
                continue
            if bytes(data[hoff : hoff + 4]) != b"PK\x03\x04":
                continue
            fname_len, extra_len = struct.unpack_from("<HH", data, hoff + 26)
            pstart = hoff + 30 + fname_len + extra_len
            pend = pstart + info.compress_size
            if pstart < 0 or pend > len(data) or pend < pstart:
                continue
            entries.append((pstart, pend, hoff))
    return entries


def build_delta_patch(old_apk: Path, new_apk: Path, out_patch: Path) -> dict[str, int | str]:
    old_raw = old_apk.read_bytes()
    new_raw = new_apk.read_bytes()
    old_mv = memoryview(old_raw)
    new_mv = memoryview(new_raw)

    base_digest = hashlib.sha256(old_mv).digest()
    target_digest = hashlib.sha256(new_mv).digest()

    # Index unchanged entry payloads from old APK by (length, sha256)
    old_index: dict[tuple[int, bytes], list[int]] = {}
    for pstart, pend, _ in _collect_zip_entries(old_apk, old_mv):
        length = pend - pstart
        if length < MIN_ZIP_ENTRY_COPY_BYTES:
            continue
        digest = hashlib.sha256(old_mv[pstart:pend]).digest()
        old_index.setdefault((length, digest), []).append(pstart)

    # Match entries in new APK, extending matches backwards/forwards into identical surrounding bytes
    raw_matches: list[tuple[int, int, int]] = []
    for pstart, pend, _ in sorted(_collect_zip_entries(new_apk, new_mv)):
        length = pend - pstart
        if length < MIN_ZIP_ENTRY_COPY_BYTES:
            continue
        candidates = old_index.get((length, hashlib.sha256(new_mv[pstart:pend]).digest()))
        if not candidates:
            continue
        # Pick the candidate whose old offset stays closest to pstart for cache locality
        old_start = min(candidates, key=lambda o: abs(o - pstart))
        new_start = pstart
        new_end = pend
        old_end = old_start + length

        # Extend backwards while identical (captures local ZIP headers when unchanged)
        max_back = min(new_start, old_start, 256)
        back = 0
        while back < max_back and new_mv[new_start - 1 - back] == old_mv[old_start - 1 - back]:
            back += 1
        new_start -= back
        old_start -= back

        # Extend forwards while identical (captures trailing data descriptors)
        max_fwd = min(len(new_mv) - new_end, len(old_mv) - old_end, 256)
        fwd = 0
        while fwd < max_fwd and new_mv[new_end + fwd] == old_mv[old_end + fwd]:
            fwd += 1
        new_end += fwd

        raw_matches.append((new_start, new_end, old_start))

    # Deduplicate overlapping matches cleanly in ascending new_start order
    merged: list[tuple[int, int, int]] = []
    cursor = 0
    for ns, ne, os_ in sorted(raw_matches, key=lambda m: (m[0], -(m[1] - m[0]))):
        if ns < cursor:
            shift = cursor - ns
            ns += shift
            os_ += shift
        if ne <= ns or ne - ns < MIN_ZIP_ENTRY_COPY_BYTES:
            continue
        # Coalesce adjacent contiguous COPY ranges
        if merged and merged[-1][1] == ns and merged[-1][2] + (merged[-1][1] - merged[-1][0]) == os_:
            prev_ns, _, prev_os = merged[-1]
            merged[-1] = (prev_ns, ne, prev_os)
        else:
            merged.append((ns, ne, os_))
        cursor = ne

    copied_bytes = 0
    zdata_raw_bytes = 0
    zdata_comp_bytes = 0

    out_patch.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = out_patch.with_suffix(out_patch.suffix + ".tmp")
    with tmp_out.open("wb") as out:
        out.write(MAGIC)
        out.write(base_digest)
        out.write(target_digest)
        out.write(struct.pack(">Q", len(new_raw)))

        pos = 0

        def write_zdata_span(start: int, end: int) -> None:
            nonlocal zdata_raw_bytes, zdata_comp_bytes
            cur = start
            while cur < end:
                nxt = min(cur + ZDATA_CHUNK_BYTES, end)
                comp = gzip.compress(bytes(new_mv[cur:nxt]), compresslevel=9, mtime=0)
                out.write(bytes([OP_ZDATA]))
                out.write(struct.pack(">I", len(comp)))
                out.write(comp)
                zdata_raw_bytes += nxt - cur
                zdata_comp_bytes += len(comp)
                cur = nxt

        for ns, ne, os_ in merged:
            if ns > pos:
                write_zdata_span(pos, ns)
            length = ne - ns
            out.write(bytes([OP_COPY]))
            out.write(struct.pack(">QQ", os_, length))
            copied_bytes += length
            pos = ne

        if pos < len(new_raw):
            write_zdata_span(pos, len(new_raw))

        out.write(bytes([OP_END]))

    tmp_out.replace(out_patch)
    patch_sha = _sha256_file(out_patch).hex()
    return {
        "baseSha256": base_digest.hex(),
        "targetSha256": target_digest.hex(),
        "targetSizeBytes": len(new_raw),
        "patchSha256": patch_sha,
        "patchSizeBytes": out_patch.stat().st_size,
        "copiedBytes": copied_bytes,
        "zdataRawBytes": zdata_raw_bytes,
        "zdataCompressedBytes": zdata_comp_bytes,
    }


def apply_and_verify(old_apk: Path, patch_path: Path, expected_target_sha256: str) -> None:
    with patch_path.open("rb") as pf, old_apk.open("rb") as bf:
        magic = pf.read(8)
        if magic != MAGIC:
            raise RuntimeError(f"Invalid patch magic: {magic!r}")
        base_sha = pf.read(32).hex()
        target_sha = pf.read(32).hex()
        target_size = struct.unpack(">Q", pf.read(8))[0]
        actual_base = _sha256_file(old_apk).hex()
        if actual_base != base_sha:
            raise RuntimeError(f"Base SHA mismatch: {actual_base} != {base_sha}")

        hasher = hashlib.sha256()
        written = 0
        while True:
            op_byte = pf.read(1)
            if not op_byte:
                raise RuntimeError("Unexpected EOF without OP_END")
            op = op_byte[0]
            if op == OP_END:
                break
            elif op == OP_COPY:
                src_off, length = struct.unpack(">QQ", pf.read(16))
                bf.seek(src_off)
                remaining = length
                while remaining > 0:
                    chunk = bf.read(min(remaining, 1024 * 1024))
                    if not chunk:
                        raise RuntimeError("Unexpected base EOF during OP_COPY")
                    hasher.update(chunk)
                    written += len(chunk)
                    remaining -= len(chunk)
            elif op == OP_ZDATA:
                (comp_len,) = struct.unpack(">I", pf.read(4))
                raw = gzip.decompress(pf.read(comp_len))
                hasher.update(raw)
                written += len(raw)
            else:
                raise RuntimeError(f"Unknown opcode {op}")

        if written != target_size:
            raise RuntimeError(f"Size mismatch: {written} != {target_size}")
        reconstructed_sha = hasher.hexdigest()
        if reconstructed_sha != target_sha or reconstructed_sha != expected_target_sha256.lower():
            raise RuntimeError(f"Target SHA mismatch: {reconstructed_sha} != {expected_target_sha256}")


def _self_test() -> None:
    with tempfile.TemporaryDirectory(prefix="rcdelta-test-") as td:
        d = Path(td)
        old_apk = d / "old.apk"
        new_apk = d / "new.apk"
        patch = d / "update.rcpatch"
        large_blob = os.urandom(256 * 1024)
        with zipfile.ZipFile(old_apk, "w", compression=zipfile.ZIP_STORED) as zf:
            zf.writestr("classes.dex", b"OLD_DEX_" * 200)
            zf.writestr("assets/runtime/ubuntu-rootfs.tgz", large_blob)
        with zipfile.ZipFile(new_apk, "w", compression=zipfile.ZIP_STORED) as zf:
            zf.writestr("classes.dex", b"NEW_DEX_VERSION_2_" * 220)
            zf.writestr("assets/runtime/ubuntu-rootfs.tgz", large_blob)

        stats = build_delta_patch(old_apk, new_apk, patch)
        apply_and_verify(old_apk, patch, str(stats["targetSha256"]))
        assert int(stats["copiedBytes"]) >= len(large_blob), stats
        assert int(stats["patchSizeBytes"]) < 20_000, stats
        print(f"self-test OK: copied={stats['copiedBytes']} patch={stats['patchSizeBytes']} bytes")


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate and verify RCDELTA1 APK delta patches.")
    parser.add_argument("--self-test", action="store_true", help="Run built-in patch verification test")
    parser.add_argument("--json-out", type=Path, help="Write stats JSON to path")
    parser.add_argument("old_apk", nargs="?", type=Path)
    parser.add_argument("new_apk", nargs="?", type=Path)
    parser.add_argument("out_patch", nargs="?", type=Path)
    args = parser.parse_args()

    if args.self_test:
        _self_test()
        return 0

    if not (args.old_apk and args.new_apk and args.out_patch):
        parser.error("Provide old_apk new_apk out_patch, or --self-test")

    stats = build_delta_patch(args.old_apk, args.new_apk, args.out_patch)
    apply_and_verify(args.old_apk, args.out_patch, str(stats["targetSha256"]))

    if args.json_out:
        import json
        args.json_out.write_text(json.dumps(stats, indent=2), encoding="utf-8")

    print(
        f"Delta patch built & verified: {stats['patchSizeBytes']} bytes "
        f"(copied {stats['copiedBytes']} bytes of {stats['targetSizeBytes']} bytes)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
