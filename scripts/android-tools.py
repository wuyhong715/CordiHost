"""Prepare Bionic programs for the PTY from the signed Termux package index.

All binaries stay in the signed APK's native library directory. Android only
installs lib*.so names. Rewrite the versioned SONAMEs and each reference to
them as a unit so the loader never needs to search writable directories.
"""
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile

lock = Path('scripts/termux-assets.json')
hashes = json.loads(lock.read_text())
assets = Path('dist/assets/terminal')
archives = Path('dist/packages')
archives.mkdir(parents=True, exist_ok=True)
base = 'https://packages.termux.dev/apt/termux-main/'
programs = {
    'bin/busybox': 'libbusybox.so',
    'bin/curl': 'libcordicurl.so',
    'bin/git': 'libcordigit.so',
    'bin/rg': 'libcordirg.so',
    'libexec/git-core/git-remote-http': 'libcordigitremote.so',
}
renamed = {
    'libbusybox.so.1.38.0': 'libbbcore.so',
    'libcrypto.so.4': 'libcordicrypto.so',
    'libssl.so.4': 'libcordissl.so',
    'libz.so.1': 'libcordiz.so',
    'libzstd.so.1': 'libcordizstd.so',
}
system_libs = {'libc.so', 'libm.so', 'libdl.so', 'liblog.so'}


def obtain(name, digest):
    deb = archives / digest
    if not deb.is_file() or hashlib.sha256(deb.read_bytes()).hexdigest() != digest:
        print('Downloading', name, flush=True)
        subprocess.run(['curl', '-fsSL', '--max-time', '90', '--retry', '3',
                        '--proto', '=https', base + name, '--output', str(deb)], check=True)
        if hashlib.sha256(deb.read_bytes()).hexdigest() != digest:
            raise ValueError(f'Unexpected archive content for {name}')
    return deb


def needed(file):
    return set(subprocess.check_output(['patchelf', '--print-needed', file], text=True).splitlines())


def copy_elf(usr, dest, source, filename):
    output = dest / filename
    shutil.copyfile(usr / source, output)
    deps = needed(output)
    args = ['patchelf', '--page-size', '16384', '--remove-rpath']
    if Path(source).name in renamed:
        args += ['--set-soname', filename]
    for dep in sorted(deps.intersection(renamed)):
        args += ['--replace-needed', dep, renamed[dep]]
    subprocess.run([*args, output], check=True)
    output.chmod(0o755)
    expected = {renamed.get(d, d) for d in deps}
    if needed(output) != expected:
        raise ValueError(f'Unexpected ELF dependencies for {filename}')
    versions = subprocess.check_output(['readelf', '-V', output], text=True)
    if not set(re.findall(r'File: (\S+)', versions)).issubset(expected):
        raise ValueError(f'Unresolved symbol version provider for {filename}')
    return deps - system_libs


def install(usr, dest):
    required = set()
    for source, target in programs.items():
        required.update(copy_elf(usr, dest, source, target))
    installed = set()
    while required:
        lib = min(required)
        required.remove(lib)
        if not re.fullmatch(r'lib[\w.\-]+\.so(\.\d+)*', lib):
            raise ValueError(f'Invalid SONAME {lib}')
        filename = renamed.get(lib, lib)
        if not filename.endswith('.so'):
            raise ValueError(f'Unmapped SONAME {lib}')
        installed.add(lib)
        required.update(copy_elf(usr, dest, 'lib/' + lib, filename) - installed)


def notices(usr):
    folder = assets / 'licenses'
    folder.mkdir(exist_ok=True)
    for item in sorted((usr / 'share/doc').glob('*/copyright*')):
        shutil.copyfile(item, folder / f'{item.parent.name}-{item.name}.txt')
    shutil.copyfile(usr / 'etc/tls/cert.pem', assets / 'ca.pem')
    shutil.copyfile(lock, assets / 'android-tools.json')


for arch, abi in [('aarch64', 'arm64-v8a'), ('x86_64', 'x86_64')]:
    with tempfile.TemporaryDirectory() as temporary:
        for name, digest in hashes.items():
            if name.endswith((f'_{arch}.deb', '_all.deb')):
                subprocess.run(['dpkg-deb', '-x', obtain(name, digest), temporary], check=True)
        prefix = Path(temporary) / 'data/data/com.termux/files/usr'
        install(prefix, Path('dist/jniLibs') / abi)
        if arch == 'aarch64':
            notices(prefix)
