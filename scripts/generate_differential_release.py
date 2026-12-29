#!/usr/bin/env python3
"""
Real Smart Differential Release Generator for AlDanaf Android.

Functions:
1. Converts standard `BSDIFF40` patches (produced by `bsdiff`) into `BSDZST10`
   (Zstandard-compressed control/diff/extra streams) for smaller downloads and
   much faster decompression on Android.
2. Verifies every generated patch by reconstructing the target APK and asserting
   byte-for-byte SHA-256 equality BEFORE any patch is uploaded to GitHub Releases.
3. Downloads up to N previous compatible GitHub Releases' APKs (if available),
   generates differential patches against each, keeps only beneficial patches
   (< 70% of full APK size by default), and emits a v2 `version.json` manifest
   (plus optional `content_manifest.json`).

Requirements on CI runner:
- `bsdiff` / `bspatch` (apt-get install -y bsdiff)
- `zstd` Python bindings (`pip install zstandard`) OR falls back cleanly to
  standard `BSDIFF40` (bzip2) if `zstandard` is unavailable.
"""

from __future__ import annotations

import argparse
import bz2
import datetime
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Tuple

try:
    import zstandard as zstd  # type: ignore

    HAS_ZSTD = True
except Exception:
    HAS_ZSTD = False


HEADER_SIZE = 32
MAGIC_BSDIFF40 = b"BSDIFF40"
MAGIC_BSDZST10 = b"BSDZST10"


def read_offt(buf: bytes, offset: int) -> int:
    y = buf[offset + 7] & 0x7F
    for idx in range(offset + 6, offset - 1, -1):
        y = y * 256 + (buf[idx] & 0xFF)
    if buf[offset + 7] & 0x80:
        y = -y
    return y


def write_offt(val: int) -> bytes:
    neg = val < 0
    v = -val if neg else val
    out = bytearray(8)
    for i in range(8):
        out[i] = v & 0xFF
        v >>= 8
    if neg:
        out[7] |= 0x80
    return bytes(out)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def repack_bsdiff40_to_bsdzst10(bsdiff_path: Path, out_path: Path, level: int = 19) -> None:
    """Repacks standard BSDIFF40 (3 bzip2 streams) into BSDZST10 (3 Zstandard streams)."""
    if not HAS_ZSTD:
        raise RuntimeError("Python package 'zstandard' is not installed")
    raw = bsdiff_path.read_bytes()
    if len(raw) < HEADER_SIZE or raw[:8] != MAGIC_BSDIFF40:
        raise ValueError(f"Not a valid BSDIFF40 file: {bsdiff_path}")
    ctrl_len = read_offt(raw, 8)
    diff_len = read_offt(raw, 16)
    new_size = read_offt(raw, 24)
    if ctrl_len < 0 or diff_len < 0 or new_size < 0:
        raise ValueError("Invalid negative header lengths in BSDIFF40")
    extra_off = HEADER_SIZE + ctrl_len + diff_len
    if extra_off > len(raw):
        raise ValueError("Truncated BSDIFF40 file")

    ctrl_plain = bz2.decompress(raw[HEADER_SIZE : HEADER_SIZE + ctrl_len]) if ctrl_len else b""
    diff_plain = bz2.decompress(raw[HEADER_SIZE + ctrl_len : extra_off]) if diff_len else b""
    extra_plain = bz2.decompress(raw[extra_off:]) if len(raw) > extra_off else b""

    cctx = zstd.ZstdCompressor(level=level)
    ctrl_z = cctx.compress(ctrl_plain)
    diff_z = cctx.compress(diff_plain)
    extra_z = cctx.compress(extra_plain)

    header = MAGIC_BSDZST10 + write_offt(len(ctrl_z)) + write_offt(len(diff_z)) + write_offt(new_size)
    with out_path.open("wb") as f:
        f.write(header)
        f.write(ctrl_z)
        f.write(diff_z)
        f.write(extra_z)


def apply_patch_verify(old_apk: Path, patch_path: Path, expected_sha256: str) -> bool:
    """Reconstructs APK from BSDIFF40 or BSDZST10 patch and verifies exact SHA-256."""
    raw = patch_path.read_bytes()
    if len(raw) < HEADER_SIZE:
        return False
    magic = raw[:8]
    ctrl_len = read_offt(raw, 8)
    diff_len = read_offt(raw, 16)
    new_size = read_offt(raw, 24)
    extra_off = HEADER_SIZE + ctrl_len + diff_len

    if magic == MAGIC_BSDZST10:
        if not HAS_ZSTD:
            return False
        dctx = zstd.ZstdDecompressor()
        ctrl = dctx.decompress(raw[HEADER_SIZE : HEADER_SIZE + ctrl_len]) if ctrl_len else b""
        diff = dctx.decompress(raw[HEADER_SIZE + ctrl_len : extra_off]) if diff_len else b""
        extra = dctx.decompress(raw[extra_off:]) if len(raw) > extra_off else b""
    elif magic == MAGIC_BSDIFF40:
        ctrl = bz2.decompress(raw[HEADER_SIZE : HEADER_SIZE + ctrl_len]) if ctrl_len else b""
        diff = bz2.decompress(raw[HEADER_SIZE + ctrl_len : extra_off]) if diff_len else b""
        extra = bz2.decompress(raw[extra_off:]) if len(raw) > extra_off else b""
    else:
        return False

    old_data = old_apk.read_bytes()
    old_len = len(old_data)
    out = bytearray(new_size)

    old_pos = 0
    new_pos = 0
    c_pos = 0
    d_pos = 0
    e_pos = 0

    while new_pos < new_size:
        if c_pos + 24 > len(ctrl):
            return False
        add_len = read_offt(ctrl, c_pos)
        copy_len = read_offt(ctrl, c_pos + 8)
        seek_delta = read_offt(ctrl, c_pos + 16)
        c_pos += 24
        if add_len < 0 or copy_len < 0 or new_pos + add_len + copy_len > new_size:
            return False
        if d_pos + add_len > len(diff) or e_pos + copy_len > len(extra):
            return False

        for i in range(add_len):
            b = diff[d_pos + i]
            if 0 <= old_pos + i < old_len:
                b = (b + old_data[old_pos + i]) & 0xFF
            out[new_pos + i] = b
        new_pos += add_len
        old_pos += add_len
        d_pos += add_len

        out[new_pos : new_pos + copy_len] = extra[e_pos : e_pos + copy_len]
        new_pos += copy_len
        e_pos += copy_len
        old_pos += seek_delta

    return hashlib.sha256(out).hexdigest() == expected_sha256


def generate_patch(
    old_apk: Path,
    new_apk: Path,
    new_sha256: str,
    from_code: int,
    to_code: int,
    out_dir: Path,
    max_ratio: float = 0.75,
) -> Optional[Dict[str, object]]:
    """Generates bsdiff (+ Zstd repack), verifies reconstruction, and returns manifest entry if beneficial."""
    bsdiff_bin = shutil.which("bsdiff")
    if not bsdiff_bin:
        print("WARN: 'bsdiff' binary not found; skipping patch generation.", file=sys.stderr)
        return None

    new_size = new_apk.stat().st_size
    base_sha = sha256_file(old_apk)

    with tempfile.TemporaryDirectory() as td:
        tmp_bsdiff = Path(td) / f"patch-{from_code}-to-{to_code}.bsdiff"
        subprocess.run([bsdiff_bin, str(old_apk), str(new_apk), str(tmp_bsdiff)], check=True)

        candidates: List[Tuple[str, str, Path]] = [("bsdiff40", ".bsdiff", tmp_bsdiff)]
        if HAS_ZSTD:
            tmp_bsdz = Path(td) / f"patch-{from_code}-to-{to_code}.bsdz"
            try:
                repack_bsdiff40_to_bsdzst10(tmp_bsdiff, tmp_bsdz, level=19)
                candidates.append(("bsdzst10", ".bsdz", tmp_bsdz))
            except Exception as exc:
                print(f"WARN: Zstd repack failed ({exc}); falling back to bsdiff40.", file=sys.stderr)

        best_fmt, best_ext, best_path = min(candidates, key=lambda c: c[2].stat().st_size)
        best_size = best_path.stat().st_size
        ratio = best_size / max(new_size, 1)

        if ratio >= max_ratio:
            print(
                f"INFO: Patch {from_code}->{to_code} ({best_fmt}, {best_size} B, {ratio*100:.1f}%) "
                f"is not beneficial vs full APK ({new_size} B); skipping.",
                file=sys.stderr,
            )
            return None

        if not apply_patch_verify(old_apk, best_path, new_sha256):
            print(f"ERROR: Patch verification failed for {from_code}->{to_code}!", file=sys.stderr)
            return None

        final_name = f"patch-{from_code}-to-{to_code}{best_ext}"
        final_path = out_dir / final_name
        shutil.copy2(best_path, final_path)
        patch_sha = sha256_file(final_path)
        print(
            f"OK: Generated verified {best_fmt} patch {final_name} "
            f"({best_size / (1024*1024):.2f} MB, {(1-ratio)*100:.1f}% smaller than full APK).",
            file=sys.stderr,
        )
        return {
            "fromVersionCode": from_code,
            "toVersionCode": to_code,
            "format": best_fmt,
            "fileName": final_name,
            "sizeBytes": best_size,
            "sha256": patch_sha,
            "baseApkSha256": base_sha,
        }


def fetch_previous_releases(repo: str, token: str, limit: int = 3) -> List[Dict[str, object]]:
    headers = {"User-Agent": "AlDanafCI/3.0", "Accept": "application/vnd.github+json"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(f"https://api.github.com/repos/{repo}/releases?per_page={limit * 2}", headers=headers)
    with urllib.request.urlopen(req, timeout=20) as resp:
        data = json.loads(resp.read().decode("utf-8"))
    return [r for r in data if not r.get("draft") and not r.get("prerelease")][:limit]


def download_file(url: str, dest: Path, token: str = "") -> None:
    headers = {"User-Agent": "AlDanafCI/3.0"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=180) as resp, dest.open("wb") as out:
        shutil.copyfileobj(resp, out, length=1024 * 1024)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--new-apk", required=True)
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--package-name", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--release-tag", required=True)
    parser.add_argument("--repo", default="")
    parser.add_argument("--release-notes", default="")
    parser.add_argument("--signing-cert-sha256", default="")
    parser.add_argument("--min-supported-version-code", type=int, default=1)
    parser.add_argument("--max-previous-releases", type=int, default=3)
    parser.add_argument("--content-manifest-url", default="")
    parser.add_argument("--old-apk", action="append", default=[], help="Local test mode: code=path")
    args = parser.parse_args()

    new_apk = Path(args.new_apk)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    new_sha = sha256_file(new_apk)
    new_size = new_apk.stat().st_size

    patches: List[Dict[str, object]] = []
    base_url = f"https://github.com/{args.repo}/releases/download/{args.release_tag}" if args.repo else ""

    # Mode 1: explicit local --old-apk code=path (used in tests and manual release runs)
    for spec in args.old_apk:
        if "=" not in spec:
            continue
        code_s, path_s = spec.split("=", 1)
        from_code = int(code_s)
        old_path = Path(path_s)
        if from_code >= args.version_code or not old_path.exists():
            continue
        entry = generate_patch(old_path, new_apk, new_sha, from_code, args.version_code, out_dir)
        if entry:
            fname = entry.pop("fileName")
            entry["url"] = f"{base_url}/{fname}" if base_url else str(out_dir / fname)
            patches.append(entry)

    # Mode 2: fetch recent compatible releases from GitHub Releases API (CI mode)
    gh_token = os.environ.get("GH_TOKEN", "").strip()
    if not args.old_apk and args.repo:
        try:
            releases = fetch_previous_releases(args.repo, gh_token, args.max_previous_releases)
            with tempfile.TemporaryDirectory() as td:
                for rel in releases:
                    assets = {a["name"]: a for a in rel.get("assets", [])}
                    ver_asset = assets.get("version.json")
                    apk_asset = assets.get("AlDanaf-release.apk")
                    if not ver_asset or not apk_asset:
                        continue
                    try:
                        ver_path = Path(td) / "ver.json"
                        download_file(ver_asset["browser_download_url"], ver_path)
                        ver_data = json.loads(ver_path.read_text(encoding="utf-8"))
                        from_code = int(ver_data.get("versionCode") or 0)
                        prev_cert = str(ver_data.get("signingCertSha256") or "").strip().lower()
                        if args.signing_cert_sha256 and prev_cert and prev_cert != args.signing_cert_sha256.lower():
                            print(f"Skipping release {from_code}: different signing cert.", file=sys.stderr)
                            continue
                        if from_code <= 0 or from_code >= args.version_code:
                            continue
                        old_apk_path = Path(td) / f"old-{from_code}.apk"
                        download_file(apk_asset["browser_download_url"], old_apk_path)
                        entry = generate_patch(old_apk_path, new_apk, new_sha, from_code, args.version_code, out_dir)
                        if entry:
                            fname = entry.pop("fileName")
                            entry["url"] = f"{base_url}/{fname}"
                            patches.append(entry)
                    except Exception as exc:
                        print(f"WARN: Failed patch build for release {rel.get('tag_name')}: {exc}", file=sys.stderr)
        except Exception as exc:
            print(f"INFO: Could not fetch previous releases ({exc}); publishing full APK manifest.", file=sys.stderr)

    full_apk_url = f"{base_url}/AlDanaf-release.apk" if base_url else ""
    manifest = {
        "schemaVersion": 2,
        "packageName": args.package_name,
        "versionCode": args.version_code,
        "versionName": args.version_name,
        "minSupportedVersionCode": args.min_supported_version_code,
        "releaseNotes": args.release_notes.strip() or f"إصدار جديد {args.version_name}",
        "forceUpdate": False,
        "updatedAt": datetime.date.today().isoformat(),
        "downloadUrl": "https://eldanfapps.ai.studio/#app/com-eldanf-app-l77x",
        "fullApkUrl": full_apk_url,
        "apkUrl": full_apk_url,  # Backward compatibility for older app versions (v1 clients)
        "fullApkSizeBytes": new_size,
        "fullApkSha256": new_sha,
        "sha256": new_sha,  # Backward compatibility for v1 clients
        "signingCertSha256": args.signing_cert_sha256.lower(),
        "contentManifestUrl": args.content_manifest_url,
        "patches": sorted(patches, key=lambda p: p["fromVersionCode"], reverse=True),
    }

    manifest_path = out_dir / "version.json"
    manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {manifest_path} (patches={len(patches)}, fullApkSize={new_size})", file=sys.stderr)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
