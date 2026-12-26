#!/usr/bin/env python3
"""Catch Android asset transformations before publishing an installable artifact."""
import hashlib
from pathlib import Path
import struct
import sys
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


with zipfile.ZipFile(sys.argv[1]) as apk:
    names = set(apk.namelist())
    assert not any('preview_test_network' in name for name in names)
    assert all(b'Lio/github/cordihost/test/LoopbackBrowser;' not in apk.read(name)
               for name in names if name.endswith('.dex'))
    for name in ['index.html', 'xterm.js', 'xterm.css', 'addon-fit.js', 'console.js',
                 'ca.pem', 'android-tools.json', 'licenses/git-copyright.txt']:
        assert 'assets/terminal/' + name in names, name
    for abi, machine in [('arm64-v8a', 183), ('x86_64', 62)]:
        for exe in ['libcordipty.so', 'libcordicli.so', 'libbusybox.so', 'libbbcore.so', 'libandroid-selinux.so',
                    'libpcre2-8.so', 'libcordigit.so', 'libcordigitremote.so', 'libcordirg.so',
                    'libcordicurl.so', 'libcurl.so', 'libcordicrypto.so', 'libcordissl.so']:
            assert f'lib/{abi}/{exe}' in names
        for path in names:
            if path.startswith(f'lib/{abi}/') and path.endswith('.so'):
                check_elf(apk.read(path), path, machine)
    for name in ['manifest.json', 'root.img.chz', 'kernel.chz', 'initrd.chz']:
        path = 'assets/guest/' + name
        with apk.open(path) as embedded, Path('dist', path).open('rb') as original:
            assert hashlib.file_digest(embedded, 'sha256').digest() == hashlib.file_digest(original, 'sha256').digest()
        if name.endswith('.chz'):
            assert apk.getinfo(path).compress_type == zipfile.ZIP_STORED
            assert apk.open(path).read(2) == b'\x1f\x8b'
    print('APK contains intact guest assets, the offline console and 16 KiB compatible native tools')
