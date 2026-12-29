#!/usr/bin/env python3
"""Catch Android asset transformations before publishing an installable artifact."""
import hashlib
from pathlib import Path
import re
import struct
import subprocess
import sys
import tempfile
import zipfile


def check_elf(binary, path, machine):
    # Native files are extracted by PackageManager. Their PT_LOAD segments
    # still need correct alignment on phones with 16 KiB pages.
    assert binary[:6] == b'\x7fELF\x02\x01', path
    assert struct.unpack_from('<H', binary, 18)[0] == machine, path
    start, = struct.unpack_from('<Q', binary, 32)
    size, count = struct.unpack_from('<HH', binary, 54)
    found = False
    for index in range(count):
        kind, flags, offset, address, _, _, _, align = struct.unpack_from('<II6Q', binary, start + index * size)
        if kind == 1:
            found = True
            assert align >= 16384 and (address - offset) % 16384 == 0, path
            assert flags & 3 != 3, f'Writable executable segment in {path}'
    assert found, path


def check_private_elf(load, root):
    """Follow a packaged executable's DT_NEEDED after AGP transforms."""
    system = {'libc.so', 'libm.so', 'libdl.so', 'liblog.so'}
    pending = {root}
    seen = set()
    with tempfile.TemporaryDirectory() as folder:
        elf = Path(folder) / 'current.so'
        while pending:
            name = pending.pop()
            seen.add(name)
            elf.write_bytes(load(name))
            dynamic = subprocess.check_output(['readelf', '-Wd', elf], text=True)
            assert '(RUNPATH)' not in dynamic and '(RPATH)' not in dynamic, name
            if name != root:
                assert f'Library soname: [{name}]' in dynamic, name
            needed = set(re.findall(r'Shared library: \[([^\]]+)\]', dynamic))
            pending.update(needed - system - seen)
    return seen


with zipfile.ZipFile(sys.argv[1]) as apk:
    names = set(apk.namelist())
    assert not any('preview_test_network' in name for name in names)
    for name in names:
        if name.endswith('.dex'):
            bytecode = apk.read(name)
            for fixture in (b'Lio/github/cordihost/test/LoopbackBrowser;',
                            b'Lio/github/cordihost/GuestConsoleTest$QemuAccess;', b'10.0.2.2'):
                assert fixture not in bytecode, 'Test fixture in production DEX'
    for name in ['index.html', 'xterm.js', 'xterm.css', 'addon-fit.js', 'console.js',
                 'ca.pem', 'android-tools.json', 'licenses/git-copyright.txt',
                 'licenses/sources.txt']:
        assert 'assets/terminal/' + name in names, name
    for abi, machine in [('arm64-v8a', 183), ('x86_64', 62)]:
        for exe in ['libcordipty.so', 'libcordicli.so', 'libbusybox.so', 'libbbcore.so', 'libandroid-selinux.so',
                    'libpcre2-8.so', 'libcordigit.so', 'libcordigitremote.so', 'libcordirg.so',
                    'libcordicurl.so', 'libcurl.so', 'libcordicrypto.so', 'libcordissl.so',
                    'libcordiproot.so', 'libcorditalloc.so', 'libandroid-shmem.so']:
            assert f'lib/{abi}/{exe}' in names
        for path in names:
            if path.startswith(f'lib/{abi}/') and path.endswith('.so'):
                check_elf(apk.read(path), path, machine)
        check_private_elf(lambda name: apk.read(f'lib/{abi}/{name}'), 'libcordiproot.so')
    manifest = 'assets/guest/manifest.json'
    with apk.open(manifest) as embedded, Path('dist', manifest).open('rb') as original:
        assert hashlib.file_digest(embedded, 'sha256').digest() == hashlib.file_digest(original, 'sha256').digest()
    # Debian images are released as separately verified, on-demand assets.
    # Keeping them out of the installable APK avoids OEM package-manager size
    # limits and lets PRoot download only its own rootfs.
    assert not any(name.startswith('assets/guest/') and name.endswith('.chz') for name in names)
    print('APK contains the guest manifest, the offline console and 16 KiB compatible native tools')
