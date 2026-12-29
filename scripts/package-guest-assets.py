#!/usr/bin/env python3
"""Create deterministic, independently downloadable Debian runtime archives.

The APK contains only guest/manifest.json.  The AVF image and PRoot userspace
are already gzip-compressed .chz streams, so ZIP_STORED avoids a second pass
and lets the app download only the selected backend's files.
"""
from __future__ import annotations

import hashlib
import sys
import zipfile
from pathlib import Path


def add_file(archive: zipfile.ZipFile, source: Path, name: str) -> None:
    info = zipfile.ZipInfo(name, date_time=(1980, 1, 1, 0, 0, 0))
    info.compress_type = zipfile.ZIP_STORED
    info.external_attr = 0o100644 << 16
    with archive.open(info, "w") as target, source.open("rb") as src:
        while chunk := src.read(1024 * 1024):
            target.write(chunk)


def package(root: Path, output: Path, version: str, name: str, files: list[str]) -> None:
    output.parent.mkdir(parents=True, exist_ok=True)
    temporary = output.with_suffix(output.suffix + ".part")
    temporary.unlink(missing_ok=True)
    with zipfile.ZipFile(temporary, "w", allowZip64=True) as archive:
        for filename in files:
            source = root / filename
            if not source.is_file():
                raise FileNotFoundError(source)
            add_file(archive, source, filename)
    temporary.replace(output)
    digest = hashlib.sha256()
    with output.open("rb") as stream:
        while chunk := stream.read(1024 * 1024):
            digest.update(chunk)
    output.with_name(output.name + ".sha256").write_text(
        f"{digest.hexdigest()}  {output.name}\n", encoding="ascii"
    )
    print(f"{name}: {output} ({output.stat().st_size} bytes)")


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit("usage: package-guest-assets.py DIST VERSION")
    dist = Path(sys.argv[1]).resolve()
    version = sys.argv[2].removeprefix("v")
    if not version:
        raise SystemExit("version must not be empty")
    guest = dist / "guest"
    output = dist / "guest-pack"
    package(
        guest,
        output / f"CordiHost-{version}-guest-avf.zip",
        version,
        "AVF",
        ["manifest.json", "kernel.chz", "initrd.chz", "root.img.chz"],
    )
    package(
        guest,
        output / f"CordiHost-{version}-guest-proot.zip",
        version,
        "PRoot",
        ["proot-rootfs.chz"],
    )


if __name__ == "__main__":
    main()
