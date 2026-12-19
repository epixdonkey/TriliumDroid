#!/usr/bin/env python3
"""Fetch the color icon packs into the app.

Source: https://github.com/Aervorn/Trilium_Color-Icon-Packs -- per pack a Trilium
manifest and a COLRv1 font, published as WOFF2. Android needs TTF, so every font
is decompressed with fontTools. Checksums from release.json are verified before
anything is written.

    python3 -m pip install fonttools brotli
    scripts/update-icon-packs.py [release tag, default: latest]

Writes app/src/main/res/font/icon_pack_<prefix>.ttf and
app/src/main/assets/icon_packs/<prefix>.manifest.json. A pack added by a new
release also needs an entry in IconPacks.kt; a new RELEASE is noted there too.
"""
import hashlib
import io
import json
import sys
import urllib.request
from pathlib import Path

from fontTools.ttLib import TTFont

REPO = "Aervorn/Trilium_Color-Icon-Packs"


def fetch(url):
    with urllib.request.urlopen(url, timeout=120) as response:
        return response.read()


def main():
    tag = sys.argv[1] if len(sys.argv) > 1 else "latest"
    base = f"https://github.com/{REPO}/releases/latest/download/" if tag == "latest" \
        else f"https://github.com/{REPO}/releases/download/{tag}/"
    release = json.loads(fetch(base + "release.json"))

    downloads = []
    for pack in release["packs"]:
        font = fetch(base + pack["font"])
        manifest = fetch(base + pack["manifest"])
        for data, expected in ((font, pack["fontSha256"]), (manifest, pack["manifestSha256"])):
            if hashlib.sha256(data).hexdigest() != expected:
                sys.exit(f"{pack['prefix']}: SHA-256 mismatch, nothing written")
        downloads.append((pack, font, manifest))

    app = Path(__file__).resolve().parent.parent / "app" / "src" / "main"
    fonts = app / "res" / "font"
    manifests = app / "assets" / "icon_packs"
    manifests.mkdir(parents=True, exist_ok=True)

    bundled = set()
    for pack, font, manifest in downloads:
        prefix = pack["prefix"]
        ttf = TTFont(io.BytesIO(font))
        ttf.flavor = None
        # keep the font's own date, so that the same release always gives the same bytes
        ttf.recalcTimestamp = False
        ttf_file = fonts / f"icon_pack_{prefix}.ttf"
        ttf.save(ttf_file)
        (manifests / f"{prefix}.manifest.json").write_bytes(manifest)
        bundled |= {ttf_file.name, f"{prefix}.manifest.json"}
        print(f"{prefix}: {pack['icons']} icons, WOFF2 {len(font)} B -> TTF {ttf_file.stat().st_size} B")

    stale = [p.name for p in fonts.glob("icon_pack_*.ttf") if p.name not in bundled]
    stale += [p.name for p in manifests.glob("*.manifest.json") if p.name not in bundled]
    if stale:
        print(f"not part of the release any more, remove by hand: {', '.join(stale)}")
    print(f"{release['version']}: {len(downloads)} packs, {release['totalIcons']} icons")


if __name__ == "__main__":
    main()
