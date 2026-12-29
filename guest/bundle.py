#!/usr/bin/python3
"""Bundle tested assets with hashes over the exact bytes written by the service."""
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import sys

from sparse import GzipMembers, pack_disk

out = Path(sys.argv[1]).resolve()
assets = out / 'guest'
manifest = {
    'format': 2,
    'kernelVersion': (out / 'kernel-version').read_text().strip(),
    'params': Path(__file__).with_name('boot-params.txt').read_text().strip(),
    'files': {},
}
# A .gz asset is transparently unpacked and renamed by Android Gradle Plugin.
for name in ('kernel', 'initrd', 'root.img', 'proot-rootfs.tar'):
    path = (out if name in ('root.img', 'proot-rootfs.tar') else assets) / name
    digest = hashlib.sha256()
    output_name = 'proot-rootfs.chz' if name == 'proot-rootfs.tar' else name + '.chz'
    with path.open('rb') as src, (assets / output_name).open('wb') as archive:
        if name == 'root.img':
            members = GzipMembers(archive)
            entry = pack_disk(src, members)
            members.flush()
            entry['gzipMembers512K'] = members.sizes
            manifest['files'][name] = entry
            continue
        with gzip.GzipFile(fileobj=archive, mode='wb', compresslevel=4) as dest:
            while chunk := src.read(1024 * 1024):
                digest.update(chunk)
                dest.write(chunk)
    manifest['files'][name] = {'length': path.stat().st_size, 'sha256': digest.hexdigest()}
    path.unlink()
shutil.copyfile(out / 'packages.txt', assets / 'packages.txt')
(assets / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
# Keep the per-member offset table out of the Actions log.
entry = manifest['files']['root.img']
entry['gzipMembers512K'] = len(entry['gzipMembers512K'])
print(json.dumps(manifest, indent=2))
