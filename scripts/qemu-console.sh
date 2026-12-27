#!/bin/bash
# Only the test APK uses this runner socket. The on-device VM uses stdio.
set -euo pipefail
dir="$RUNNER_TEMP/cordi-guest"
mkdir -p "$dir"
for file in kernel initrd; do
    gzip -dc "dist/assets/guest/$file.chz" | dd of="$dir/$file" bs=65536 conv=sparse status=none
done
# Decode the APK's sparse data with AOSP libsparse, independently of Kotlin.
gzip -dc dist/assets/guest/root.img.chz > "$dir/root.simg"
simg2img "$dir/root.simg" "$dir/root.img"
python3 - "$dir" <<'PY'
import hashlib, json, sys
from pathlib import Path
directory = Path(sys.argv[1])
disk = json.loads(Path('dist/assets/guest/manifest.json').read_text())['files']['root.img']
for filename, length, digest in [('root.simg', 'packedLength', 'packedSha256'), ('root.img', 'length', 'sha256')]:
    path = directory/filename
    assert path.stat().st_size == disk[length]
    with path.open('rb') as stream:
        assert hashlib.file_digest(stream, 'sha256').hexdigest() == disk[digest]
    print('Verified', filename, disk[length], disk[digest], flush=True)
(directory/'root.simg').unlink()
PY
truncate -s 16G "$dir/root.img"
exec qemu-system-aarch64 -machine virt -cpu max -smp 2 -m 1536 -nodefaults -display none -no-reboot \
    -kernel "$dir/kernel" -initrd "$dir/initrd" -append "$(cat guest/boot-params.txt) cordihost.public=1" \
    -drive "file=$dir/root.img,if=none,format=raw,id=root" -device virtio-blk-pci,drive=root -device virtio-gpu-pci \
    -device virtio-serial-pci -chardev "socket,id=console,host=127.0.0.1,port=14765,server=on,wait=on" \
    -device virtconsole,chardev=console
