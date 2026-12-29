#!/usr/bin/env python3
"""
Generates an independent `content_manifest.json` for large downloadable assets
(audio packs, reciter catalogs, images, reference datasets) hosted on GitHub Releases
or any HTTPS CDN. Unchanged files keep identical SHA-256 hashes so clients skip them.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
from pathlib import Path
from typing import Dict, List


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--content-dir", required=True)
    parser.add_argument("--base-url", required=True, help="HTTPS base URL where content files are hosted")
    parser.add_argument("--content-version", type=int, required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--category", default="general")
    parser.add_argument("--optional", action="store_true")
    args = parser.parse_args()

    root = Path(args.content_dir)
    base_url = args.base_url.rstrip("/")
    files: List[Dict[str, object]] = []

    for path in sorted(root.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(root).as_posix()
        files.append(
            {
                "id": rel.replace("/", "__"),
                "relativePath": rel,
                "category": args.category,
                "version": args.content_version,
                "url": f"{base_url}/{rel}",
                "sizeBytes": path.stat().st_size,
                "sha256": sha256_file(path),
                "optional": args.optional,
            }
        )

    manifest = {
        "schemaVersion": 1,
        "contentVersion": args.content_version,
        "updatedAt": datetime.date.today().isoformat(),
        "files": files,
    }
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Wrote {out_path} ({len(files)} file(s))")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
