#!/usr/bin/python3
"""Test the exact kernel, initrd, disk and bidirectional hvc0 used in the app."""
import base64
import os
from pathlib import Path
import select
import subprocess
import sys
import time

from PIL import Image, ImageStat
from io import BytesIO

out = Path(sys.argv[1]).resolve()
bundle = out / 'guest'
params = Path(__file__).with_name('boot-params.txt').read_text().strip()
command = [
    'qemu-system-aarch64', '-machine', 'virt', '-cpu', 'max', '-m', '1536',
    '-nodefaults', '-display', 'none', '-no-reboot', '-snapshot',
    '-kernel', str(bundle / 'kernel'), '-initrd', str(bundle / 'initrd'),
    '-append', params, '-drive', f'file={out}/root.img,if=none,format=raw,id=root',
    '-device', 'virtio-blk-pci,drive=root', '-device', 'virtio-serial-pci',
    '-chardev', 'stdio,id=console,signal=off', '-device', 'virtconsole,chardev=console',
]
qemu = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, bufsize=0)
buffer = bytearray()


def send(tag, data=b''):
    qemu.stdin.write(b'CH1 ' + tag + b' ' + base64.b64encode(data) + b'\n')


def receive(tag, timeout=120):
    global buffer
    end = time.monotonic() + timeout
    while True:
        while b'\n' not in buffer:
            left = end - time.monotonic()
            if left <= 0 or not select.select([qemu.stdout], [], [], left)[0]:
                raise TimeoutError((tag, buffer[-300:]))
            data = os.read(qemu.stdout.fileno(), 65536)
            if not data:
                raise EOFError((tag, buffer[-300:]))
            buffer.extend(data)
        line, _, buffer = buffer.partition(b'\n')
        if not line.startswith(b'CH1 '):
            print(line[:320].decode(errors='replace'), flush=True)
            continue
        kind, _, payload = bytes(line[4:]).partition(b' ')
        decoded = base64.b64decode(payload)
        if kind == b'ERROR':
            raise RuntimeError(decoded)
        if kind == tag:
            return decoded


try:
    assert receive(b'CAPS', 240) == b'share-v1'
    assert receive(b'HELLO') == b'debian-13 arm64 v1'
    send(b'SIZE', b'95 32')
    send(b'IN', b"printf 'guest=%s,%s,%s!\\n' \"$(id -un)\" \"$(uname -m)\" \"$(stty size)\"\r")
    output = bytearray()
    for _ in range(40):
        output.extend(receive(b'OUT', 20))
        if b'guest=cordi,aarch64,32 95!' in output:
            break
    assert b'guest=cordi,aarch64,32 95!' in output, output
    print('PTY, input, resize, user and architecture passed', flush=True)
    send(b'FRAME', b'force')
    receive(b'JPEG')
    send(b'IN', b"for i in {1..60}; do test -e /tmp/cordi-xterm-ready && break; sleep 1; done; test -e /tmp/cordi-xterm-ready && echo XTERM-''READY\r")
    output.clear()
    for _ in range(40):
        output.extend(receive(b'OUT', 80))
        if b'XTERM-READY' in output:
            break
    assert b'XTERM-READY' in output, output
    # Check the actual XTest key path by writing a file from the graphical shell.
    send(b'X', b'click 320 241 1')
    for key in 't o u c h space slash t m p slash k b d Return'.split():
        send(b'X', b'key ' + key.encode())
    send(b'IN', b"for i in {1..20}; do test -e /tmp/kbd && break; sleep 1; done; test -e /tmp/kbd && echo KEYBOARD-''OK\r")
    output.clear()
    for _ in range(40):
        output.extend(receive(b'OUT', 30))
        if b'KEYBOARD-OK' in output:
            break
    send(b'FRAME', b'force')
    frame = Image.open(BytesIO(receive(b'JPEG')))
    assert frame.size == (1024, 640)
    assert ImageStat.Stat(frame).stddev[0] > 5
    frame.save(out / 'desktop.png')
    assert b'KEYBOARD-OK' in output, output
    print('Xterm window and graphical keyboard passed', flush=True)
    send(b'X', b'move 320 241 1')
    send(b'IN', b"python3 -c 'from Xlib import display; p=display.Display().screen().root.query_pointer(); print(\"pointer\",p.root_x,p.root_y)'\r")
    output.clear()
    for _ in range(40):
        output.extend(receive(b'OUT', 20))
        if b'pointer 320 241' in output:
            break
    assert b'pointer 320 241' in output, output
    print('Desktop and touch coordinates passed', flush=True)
    send(b'STOP')
    receive(b'BYE')
    assert qemu.wait(timeout=40) == 0
    print('Clean poweroff passed')
finally:
    if qemu.poll() is None:
        qemu.kill()
        qemu.wait()
