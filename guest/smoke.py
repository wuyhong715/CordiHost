#!/usr/bin/python3
"""Test the exact kernel, initrd, disk and bidirectional hvc0 used in the app."""
import base64
import json
import os
from pathlib import Path
import re
import select
import struct
import subprocess
import sys
import time

from PIL import Image, ImageStat
from io import BytesIO

out = Path(sys.argv[1]).resolve()
bundle = out / 'guest'
params = Path(__file__).with_name('boot-params.txt').read_text().strip()
trial = out / 'trial.img'
subprocess.run(['cp', '--sparse=always', '--reflink=auto', out / 'root.img', trial], check=True)
os.truncate(trial, 16 * 1024**3)
command = [
    'qemu-system-aarch64', '-machine', 'virt', '-cpu', 'max', '-m', '1536',
    '-nodefaults', '-display', 'none', '-no-reboot', '-snapshot',
    '-kernel', str(bundle / 'kernel'), '-initrd', str(bundle / 'initrd'),
    '-append', params + ' cordihost.public=1', '-drive', f'file={trial},if=none,format=raw,id=root',
    '-device', 'virtio-blk-pci,drive=root', '-device', 'virtio-gpu-pci', '-device', 'virtio-serial-pci',
    '-chardev', 'stdio,id=console,signal=off', '-device', 'virtconsole,chardev=console',
]
started = time.monotonic()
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
        if kind in (b'ERROR', b'WARNING', b'DESKERR', b'TABFAIL', b'TABWARN'):
            raise RuntimeError(decoded)
        if isinstance(tag, tuple) and kind in tag:
            return kind, decoded
        if kind == tag:
            return decoded


def expect_output(marker):
    output = bytearray()
    for _ in range(60):
        output.extend(receive(b'OUT', 50))
        if marker in output:
            return
    raise AssertionError(output[-600:])


def verify_shared_capture():
    # The compatibility reader can also produce a valid picture. Exercise
    # MIT-SHM on the running ARM64 guest independently and compare pixels in
    # a static piece of wallpaper, away from the clock, pointer and caret.
    probe = b"""
from io import BytesIO
import os
from PIL import Image
from Xlib import X, display
from cordi_desktop import SharedCapture
d = display.Display()
root = d.screen().root
reader = SharedCapture(os.environ['DISPLAY'], root.id)
try:
    box = (850, 248, 107, 81)
    old = root.get_image(*box, X.ZPixmap, 0xffffffff).data
    assert reader.read(box, False) == (box, old)
    for w, h in ((1024, 640), (511, 317), (1024, 640)):
        area, data = reader.read((0, 0, w, h), True)
        assert area == (0, 0, w, h)
        image = Image.open(BytesIO(data))
        image.load()
        assert image.format == 'JPEG' and image.size == (w, h)
    win = root.create_window(850, 248, 107, 81, 0, X.CopyFromParent,
                             override_redirect=1, background_pixel=0x010203)
    win.map()
    d.sync()
    assert reader.read(box, True, initial=True) == (None, None)
    ink = win.create_gc(foreground=0x01022a)
    win.fill_rectangle(ink, 5, 7, 1, 1)
    d.sync()
    assert reader.read(box, True, initial=True) == (None, None)
    ink.change(foreground=0x01022b)
    win.fill_rectangle(ink, 5, 7, 1, 1)
    d.sync()
    assert reader.read(box, True, initial=True)[1].startswith(b'\\xff\\xd8')
    reader.read((0, 0, 1024, 640), False)
    assert reader.read(box, False, True) == (None, None)
    ink.change(foreground=0x55aade)
    win.fill_rectangle(ink, 14, 3, 10, 7)
    d.sync()
    area, data = reader.read(box, False, True)
    assert area == (863, 250, 12, 9), area
    assert data == root.get_image(*area, X.ZPixmap, 0xffffffff).data
    assert reader.read(box, False, True) == (None, None)
    win.destroy()
    d.sync()
finally:
    reader.close()
    d.close()
"""
    command = (b"echo " + base64.b64encode(probe) +
               b" | base64 -d | PYTHONPATH=/usr/local/lib python3 - && echo CAPTURE-''OK || echo CAPTURE-''FAIL\r")
    assert len(command) < 4096
    send(b'IN', command)
    output = bytearray()
    for _ in range(60):
        output.extend(receive(b'OUT', 50))
        if b'CAPTURE-OK' in output or b'CAPTURE-FAIL' in output:
            break
    assert b'CAPTURE-OK' in output, output[-640:]
    print('MIT-SHM raw pixels and repeated direct JPEG capture passed', flush=True)


def verify_font_cache():
    # Report all three conditions independently. Split the marker in the
    # shell input to avoid matching readline's echo of our own command.
    send(b'IN', b"printf 'FONT-''CHECK %s %s %s.\\n' "
         b"\"$(fc-list :lang=zh-cn file | grep -c 'wqy-microhei\\.ttc')\" "
         b"\"$(compgen -G '/var/cache/fontconfig/*.cache-*' | wc -l)\" "
         b"\"$(compgen -G \"$HOME/.cache/fontconfig/*.cache-*\" | wc -l)\"\r")
    output = bytearray()
    for _ in range(60):
        output.extend(receive(b'OUT', 50))
        match = re.search(rb'FONT-CHECK (\d+) (\d+) (\d+)\.', output)
        if match:
            chinese, system, user = map(int, match.groups())
            print(f'Fontconfig Chinese files={chinese} system caches={system} user caches={user}', flush=True)
            assert chinese > 0 and system > 0 and user == 0, match[0]
            return
    raise AssertionError(output[-600:])


def windows_until(predicate, timeout=80):
    end = time.monotonic() + timeout
    while True:
        send(b'WINDOWS')
        items = json.loads(receive(b'WINDOWS', 30))
        for win in items:
            if predicate(win):
                return win
        if time.monotonic() > end:
            raise AssertionError(('window not found', items))
        time.sleep(0.4)


def capture(name, size, ready=None):
    # Expect the GTK client area to be painted, not just an X11 title bar.
    end = time.monotonic() + 60
    while True:
        send(b'FRAME', b'force')
        data = receive(b'JPEG', 60)
        assert data
        im = Image.open(BytesIO(data))
        assert im.size == size, (name, im.size)
        assert ImageStat.Stat(im).stddev[0] > 5
        if ready is None or ready(im):
            break
        if time.monotonic() > end:
            im.save(out / (name+'-pending.png'))
            raise AssertionError(name+' did not finish rendering')
        time.sleep(1)
    im.save(out / (name+'.png'))
    print('Captured', name, im.size, flush=True)


def fits(win, width, height):
    x, y, w, h = win['bounds']
    return 0 <= x < x+w <= width and 0 <= y < y+h <= height-38


def blue_folders(im):
    return sum(1 for r, g, b in im.resize((240, 160)).getdata()
               if b > 215 and g > 140 and b-r > 50) > 85


def painted_image(im):
    # The middle of the opened landscape contains the lake and mountains.
    part = im.crop((350, 240, 930, 690)).resize((160, 100))
    return sum(1 for r, g, b in part.getdata() if g-r > 25 and g > 65) > 4800


def install_buttons(im):
    return sum(1 for r, g, b in im.resize((240, 160)).getdata()
               if g > 200 and 150 < b < 225 and 85 < r < 170 and g-r > 65) > 145


def has_applications(win):
    # Appfinder presents the search bar before it populates its catalogue.
    x, y, w, h = win['bounds']
    def ready(im):
        rows = im.crop((x+18, y+76, x+w-18, y+h-62))
        return sum(1 for r, g, b in rows.getdata() if r+g+b > 540) > 500
    return ready


def verify_workstation():
    xterm = windows_until(lambda w: w['program'].lower() == 'xterm')
    target = str(xterm['id']).encode()
    send(b'MAXIMIZE', target)
    windows_until(lambda w: w['active'] and w['id'] == xterm['id'] and w['maximized'])
    send(b'RESTORE', target)
    windows_until(lambda w: w['active'] and w['id'] == xterm['id'] and not w['maximized'])
    send(b'MINIMIZE', target)
    windows_until(lambda w: w['id'] == xterm['id'] and w['minimized'])
    send(b'FOCUS', target)
    windows_until(lambda w: w['active'] and w['id'] == xterm['id'] and not w['minimized'])
    print('Window maximize, restore, minimize and refocus passed', flush=True)
    # A keypress on a stable display must send a decodable dirty rectangle,
    # even when periodic full frames or clock redraws happen during this test.
    for i in range(15):
        send(b'FRAME', b'watch')
        send(b'TEXT', b': live' if not i else b'.')
        frame_type, data = receive((b'JPEG', b'PATCH'), 40)
        if frame_type != b'PATCH':
            continue
        w, h, left, top = struct.unpack('!4H', data[:8])
        assert (w, h) == (1024, 640)
        part = Image.open(BytesIO(data[8:]))
        part.load()
        assert 0 < part.width <= w-left and 0 < part.height <= h-top
        assert part.width * part.height < w*h
        print('XDamage partial frame', part.format, part.size, left, top, flush=True)
        break
    else:
        raise AssertionError('XTerm editing never produced a partial update')
    send(b'X', b'key Return')
    send(b'SUBMIT', "echo '中文输入正常' > /tmp/ime".encode())
    send(b'IN', ("for i in {1..30}; do test -s /tmp/ime && break; sleep 1; done; "
                 "test \"$(cat /tmp/ime)\" = 中文输入正常 && echo IME-''PASS\r").encode())
    expect_output(b'IME-PASS')
    send(b'CLIPREAD', b'clip-tst')
    assert receive(b'CLIP').startswith(b'clip-tst' + "echo '中文输入正常'".encode())
    print('CJK input, ordered Return and clipboard passed', flush=True)
    send(b'VIEW', b'1280 800')
    time.sleep(1)
    capture('wide', (1280, 800))
    # All launches go through the same protocol and command table as the
    # Android app. Confirm the resulting X11 windows, not just a process ID.
    for app, match in [
        ('files', 'thunar'), ('editor', 'mousepad'), ('images', 'ristretto'),
        ('calculator', 'galculator'), ('archive', 'xarchiver'),
        ('tasks', 'taskmanager'), ('software', 'cordisoftware'), ('apps', 'appfinder'),
        ('share', 'thunar'), ('terminal', 'xterm')
    ]:
        send(b'APP', app.encode())
        win = windows_until(lambda w: match in w['program'].lower() and w['active']
                            and (app != 'terminal' or w['id'] != xterm['id'])
                            and (app != 'share' or 'Share' in w['title']), 160)
        print('GUI', app, win['program'], flush=True)
        time.sleep(4)
        capture('app-'+app, (1280, 800), {'files': blue_folders, 'images': painted_image, 'apps': has_applications(win),
                                         'software': install_buttons}.get(app))
        if app == 'files':
            send(b'VIEW', b'720 1024')
            for wid in (win['id'], xterm['id']):
                windows_until(lambda w: w['id'] == wid and fits(w, 720, 1024))
            capture('portrait', (720, 1024), blue_folders)
            send(b'VIEW', b'1280 800')
            windows_until(lambda w: w['id'] == win['id'] and fits(w, 1280, 800))
    send(b'FOCUS', str(xterm['id']).encode())
    windows_until(lambda w: w['active'] and w['id'] == xterm['id'])
    time.sleep(1)
    capture('workstation', (1280, 800))
    print('Live portrait resize, graphical apps and window switching passed', flush=True)


try:
    caps = receive(b'CAPS', 240).split()
    print('Guest capabilities', caps, flush=True)
    send(b'IN', b"printf 'GPU-STATE driver=%s card=%s render=%s\\n' "
                 b"\"$(readlink -f /sys/class/drm/card0/device/driver 2>/dev/null || echo missing)\" "
                 b"\"$(test -c /dev/dri/card0 && echo present || echo missing)\" "
                 b"\"$(ls /dev/dri/renderD* 2>/dev/null | tr '\\n' ',' || echo missing)\"\r")
    gpu_state = bytearray()
    for _ in range(20):
        gpu_state.extend(receive(b'OUT', 20))
        if b'GPU-STATE ' in gpu_state:
            break
    print(gpu_state.decode(errors='replace')[-512:], flush=True)
    assert {b'share-v2', b'public-v1', b'preview-v1', b'agent-v1', b'grow-v1',
            b'tabs-v1', b'surface-v1', b'document-v1', b'pointer-v2', b'windows-v2',
            b'virtio-gpu-v1'}.issubset(caps)
    assert {b'wire-v2e', b'watch-v1', b'upload-zlib-v1'} <= set(caps)
    assert receive(b'HELLO') == b'debian-13 arm64 v1'
    print('QEMU start to HELLO ms', round((time.monotonic() - started)*1000), flush=True)
    send(b'SIZE', b'95 32')
    send(b'IN', b"printf 'guest=%s,%s,%s!\\n' \"$(id -un)\" \"$(uname -m)\" \"$(stty size)\"\r")
    output = bytearray()
    for _ in range(40):
        output.extend(receive(b'OUT', 20))
        if b'guest=cordi,aarch64,32 95!' in output:
            break
    assert b'guest=cordi,aarch64,32 95!' in output, output
    print('PTY, input, resize, user and architecture passed', flush=True)
    send(b'IN', b"test -c /dev/dri/card0 && test -e /dev/dri/renderD128 && "
                 b"test \"$(basename \"$(readlink /sys/class/drm/card0/device/driver)\")\" = virtio_gpu "
                 b"&& echo VIRTIO-''GPU-2D-PASS\r")
    expect_output(b'VIRTIO-GPU-2D-PASS')
    print('virtio-gpu DRM card and render node passed', flush=True)
    second = struct.pack('!I', 2)
    send(b'TABOPEN', second)
    assert receive(b'TABOK') == second
    send(b'TABSIZE', second + b'121 36')
    send(b'TABIN', second + b"cd /tmp; printf 'pane=%s!\\n' \"$(stty size)\"\r")
    pane = bytearray()
    while b'pane=36 121!' not in pane:
        data = receive(b'TABOUT', 40)
        assert data[:4] == second
        pane.extend(data[4:])
    send(b'TABCLOSE', second)
    assert receive(b'TABEND') == second
    send(b'IN', b"test \"$PWD\" = /home/cordi && test \"$(stty size)\" = '32 95' && echo TABS-''OK\r")
    expect_output(b'TABS-OK')
    print('Independent guest PTYs and close passed', flush=True)
    send(b'IN', b"test $(df -B1 --output=size / | tail -1) -gt 13500000000 && echo EXPANDED-''EXT4\r")
    expect_output(b'EXPANDED-EXT4')
    print('Online ext4 expansion from 4 to 16 GiB passed', flush=True)
    send(b'IN', b"cordi dirs\r")
    request = receive(b'ACALL', 40)
    assert request[4:] == b'Cdirs'
    send(b'AREPLY', request[:4] + b'\0CLI-ROUNDTRIP')
    expect_output(b'CLI-ROUNDTRIP')
    print('Unix socket CLI to console passed', flush=True)
    send(b'NETWORK', b'public')
    assert receive(b'NETREADY') == b'public'
    send(b'IN', b"python3 -c 'import socket; print(socket.gethostbyname(\"cordi.test\"))'\r")
    query = receive(b'UDPTX', 60)
    assert query[4:11] == bytes([1, 198, 18, 0, 2, 0, 53]), query[:40]
    msg = query[11:]
    question = msg[12:msg.index(b'\x00', 12)+5]
    assert question == b'\x05cordi\x04test\x00\x00\x01\x00\x01', question
    header = msg[:2] + struct.pack('!5H', 0x8180, 1, 1, 0, 0)
    record = struct.pack('!HHHIH4B', 0xc00c, 1, 1, 60, 4, 203, 0, 113, 55)
    send(b'UDPRX', query[:11] + header + question + record)
    expect_output(b'203.0.113.55')
    print('Guest gethostbyname through TUN and UDP to the console passed', flush=True)
    desktop_start = time.monotonic()
    # Xvfb can be ready before the window manager has painted any pixels.
    for _ in range(40):
        send(b'FRAME', b'force')
        if receive(b'JPEG'):
            break
        time.sleep(0.2)
    else:
        raise AssertionError('No painted desktop')
    print('Initial FRAME to JPEG ms', round((time.monotonic() - desktop_start)*1000), flush=True)
    send(b'IN', b"for i in {1..60}; do test -e /tmp/cordi-xterm-ready && break; sleep 1; done; test -e /tmp/cordi-xterm-ready && echo XTERM-''READY\r")
    output.clear()
    for _ in range(40):
        output.extend(receive(b'OUT', 80))
        if b'XTERM-READY' in output:
            break
    assert b'XTERM-READY' in output, output
    print('Initial FRAME to XTerm ready check ms', round((time.monotonic() - desktop_start)*1000), flush=True)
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
    verify_shared_capture()
    verify_workstation()
    # Check the actual ext4 image after XTerm and all GTK clients have
    # started as cordi. A stale system cache leaves duplicate user caches.
    verify_font_cache()
    print('Prebuilt Chinese font caches reused on first desktop login', flush=True)
    send(b'IN', b'exit\r')
    assert receive(b'TABEND') == struct.pack('!I', 1)
    windows_until(lambda w: w['program'].lower() == 'xterm')
    print('Desktop survived last terminal exit', flush=True)
    send(b'STOP')
    receive(b'BYE')
    assert qemu.wait(timeout=40) == 0
    print('Clean poweroff passed')
finally:
    if qemu.poll() is None:
        qemu.kill()
        qemu.wait()
    trial.unlink(missing_ok=True)
