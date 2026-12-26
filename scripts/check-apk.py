#!/usr/bin/env python3
"""Catch Android asset transformations before publishing an installable artifact."""
import hashlib
from pathlib import Path
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    names = set(apk.namelist())
    for name in ['index.html', 'xterm.js', 'xterm.css', 'addon-fit.js', 'console.js',
                 'ca.pem', 'android-tools.json', 'licenses/git-copyright.txt']:
        assert 'assets/terminal/' + name in names, name
    for abi in ['arm64-v8a', 'x86_64']:
        for exe in ['libcordipty.so', 'libbusybox.so', 'libbbcore.so', 'libandroid-selinux.so',
                    'libpcre2-8.so', 'libcordigit.so', 'libcordigitremote.so', 'libcordirg.so',
                    'libcordicurl.so', 'libcurl.so', 'libcordicrypto.so', 'libcordissl.so']:
            assert f'lib/{abi}/{exe}' in names
    for name in ['manifest.json', 'root.img.chz', 'kernel.chz', 'initrd.chz']:
        path = 'assets/guest/' + name
        with apk.open(path) as embedded, Path('dist', path).open('rb') as original:
            assert hashlib.file_digest(embedded, 'sha256').digest() == hashlib.file_digest(original, 'sha256').digest()
        if name.endswith('.chz'):
            assert apk.getinfo(path).compress_type == zipfile.ZIP_STORED
            assert apk.open(path).read(2) == b'\x1f\x8b'
    print('APK contains intact compressed guest, both PTYs and the offline console')
