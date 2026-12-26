#!/usr/bin/python3
"""Bundle tested assets with hashes over the exact bytes written by the service."""
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import sys

from sparse import pack_disk

out = Path(sys.argv[1]).resolve()
assets = out / 'guest'
manifest = {
    'format': 2,
    'kernelVersion': (out / 'kernel-version').read_text().strip(),
    'params': Path(__file__).with_name('boot-params.txt').read_text().strip(),
    'files': {},
}
# A .gz asset is transparently unpacked and renamed by Android Gradle Plugin.
for name in ('kernel', 'initrd', 'root.img'):
    path = (out if name == 'root.img' else assets) / name
    digest = hashlib.sha256()
    with path.open('rb') as src, gzip.open(assets / (name + '.chz'), 'wb', compresslevel=4) as dest:
        if name == 'root.img':
            manifest['files'][name] = pack_disk(src, dest)
            continue
        while chunk := src.read(1024 * 1024):
            digest.update(chunk)
            dest.write(chunk)
    manifest['files'][name] = {'length': path.stat().st_size, 'sha256': digest.hexdigest()}
    path.unlink()
shutil.copyfile(out / 'packages.txt', assets / 'packages.txt')
(assets / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps(manifest, indent=2))
