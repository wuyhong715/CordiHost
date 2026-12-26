"""Prepare Bionic binaries for both supported ABIs from the signed Termux archive.
Hashes are pinned from its verified InRelease and Packages.gz indexes. The APK
installer only extracts lib*.so names, so give libbusybox a compatible SONAME.
"""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile

hashes = json.loads(Path('scripts/termux-assets.json').read_text())
assets = Path('dist/assets/terminal')
base = 'https://packages.termux.dev/apt/termux-main/'


def patch(file, *args):
    subprocess.run(['patchelf', '--page-size', '16384', *args, str(file)], check=True)


for arch, abi in [('aarch64', 'arm64-v8a'), ('x86_64', 'x86_64')]:
    dest = Path('dist/jniLibs') / abi
    with tempfile.TemporaryDirectory() as temporary:
        work = Path(temporary)
        for name, digest in hashes.items():
            if not name.endswith(f'_{arch}.deb'):
                continue
            print('Preparing', name, flush=True)
            deb = work / 'package.deb'
            subprocess.run(['curl', '-fsSL', '--max-time', '90', '--retry', '3', base + name,
                            '--output', str(deb)], check=True)
            if hashlib.sha256(deb.read_bytes()).hexdigest() != digest:
                raise ValueError(f'Unexpected archive content for {name}')
            subprocess.run(['dpkg-deb', '-x', str(deb), str(work)], check=True)
        usr = work / 'data/data/com.termux/files/usr'
        core = dest / 'libbbcore.so'
        exe = dest / 'libbusybox.so'
        shutil.copyfile(usr / 'bin/busybox', exe)
        shutil.copyfile(usr / 'lib/libbusybox.so.1.38.0', core)
        patch(core, '--set-soname', core.name)
        patch(exe, '--replace-needed', 'libbusybox.so.1.38.0', core.name)
        for dependency in ['libandroid-selinux.so', 'libpcre2-8.so']:
            shutil.copyfile(usr / 'lib' / dependency, dest / dependency)
        for file in [exe, core, dest / 'libandroid-selinux.so', dest / 'libpcre2-8.so']:
            patch(file, '--remove-rpath')
            file.chmod(0o755)
        shutil.copyfile(usr / 'share/doc/pcre2/copyright', assets / 'pcre2.LICENSE')
shutil.copyfile('scripts/termux-assets.json', assets / 'android-tools.json')
shutil.copyfile('/usr/share/common-licenses/GPL-2', assets / 'GPL-2')
