#!/bin/bash
# The test APK owns the Android end. The production APK has no QEMU transport.
set -euo pipefail
dir="$RUNNER_TEMP/cordi-guest"
mkdir -p "$dir"
for file in kernel initrd root.img; do
    gzip -dc "dist/assets/guest/$file.chz" | dd of="$dir/$file" bs=65536 conv=sparse status=none
done
truncate -s 16G "$dir/root.img"
exec qemu-system-aarch64 -machine virt -cpu max -smp 2 -m 1536 -nodefaults -display none -no-reboot \
    -kernel "$dir/kernel" -initrd "$dir/initrd" -append "$(cat guest/boot-params.txt) cordihost.public=1" \
    -drive "file=$dir/root.img,if=none,format=raw,id=root" -device virtio-blk-pci,drive=root \
    -device virtio-serial-pci -chardev "socket,id=console,host=127.0.0.1,port=14765,server=on,wait=on" \
    -device virtconsole,chardev=console
