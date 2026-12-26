#!/usr/bin/python3
"""One local hvc0 session. No Android commands or guest agent."""
import base64
import fcntl
import importlib.util
import threading
import io
import os
import pty
import pwd
import select
import signal
import struct
import subprocess
import termios
import time
import tty

PREFIX = b'CH1 '
WIDTH, HEIGHT = 1024, 640
MAX_LINE = 128 * 1024
WRITE_LOCK = threading.Lock()

# Python -I intentionally ignores user-controlled module paths.
def bundled(name):
    spec = importlib.util.spec_from_file_location(name, '/usr/local/lib/' + name + '.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


network = bundled('cordi_network')
exchange = bundled('cordi_exchange')
agents = bundled('cordi_agent')


def write_all(fd, data):
    view = memoryview(data)
    while view:
        view = view[os.write(fd, view):]


def reply(fd, kind, payload=b''):
    with WRITE_LOCK:
        write_all(fd, PREFIX + kind + b' ' + base64.b64encode(payload) + b'\n')


def configure_session():
    user = pwd.getpwnam('cordi')
    os.initgroups(user.pw_name, user.pw_gid)
    os.setgid(user.pw_gid)
    os.setuid(user.pw_uid)
    os.environ.clear()
    os.environ.update(
        NO_PROXY='127.0.0.1,localhost,::1', no_proxy='127.0.0.1,localhost,::1',
        HOME=user.pw_dir, SHELL=user.pw_shell, USER=user.pw_name, LOGNAME=user.pw_name,
        PATH='/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin',
        LANG='C.UTF-8', TERM='xterm-256color', DISPLAY=':0', XDG_RUNTIME_DIR='/run/user/1000',
    )
    if not os.path.exists('/run/cordi-public'):
        os.environ.update(HTTPS_PROXY='http://127.0.0.1:3128', https_proxy='http://127.0.0.1:3128')
    os.chdir(user.pw_dir)


class Desktop:
    """Pull frames only while the Android display tab is visible."""

    def __init__(self):
        self.processes = []
        self.display = None
        self.last = None
        self.waiting = 0

    def spawn(self, *args):
        self.processes.append(subprocess.Popen(
            args, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            start_new_session=True,
        ))

    def open(self):
        from Xlib import display
        if self.display:
            return
        self.spawn('Xvfb', ':0', '-screen', '0', f'{WIDTH}x{HEIGHT}x24',
                   '-nolisten', 'tcp', '-noreset', '-ac')
        for _ in range(200):
            try:
                self.display = display.Display(':0')
                break
            except Exception:
                time.sleep(0.05)
        if not self.display:
            self.close()
            raise RuntimeError('X server did not start')
        self.root = self.display.screen().root
        self.spawn('icewm')
        self.spawn('icewmbg', '--image=/home/cordi/.icewm/themes/Cordi/wall.png')
        self.spawn('xterm', '-geometry', '76x23+78+58', '-fa', 'DejaVu Sans Mono', '-fs', '13',
                   '-fg', '#e7faf4', '-bg', '#10202a', '-title', 'CordiHost  /  Debian')
        self.last = None
        self.waiting = time.monotonic()

    def close(self):
        if self.display:
            self.display.close()
            self.display = None
        for process in reversed(self.processes):
            if process.poll() is None:
                process.terminate()
        self.processes.clear()
        self.last = None

    def frame(self, force):
        from PIL import Image
        from Xlib import X
        self.open()
        raw = self.root.get_image(0, 0, WIDTH, HEIGHT, X.ZPixmap, 0xffffffff).data
        if not force and raw == self.last:
            return b''
        picture = Image.frombytes('RGB', (WIDTH, HEIGHT), raw, 'raw', 'BGRX')
        # Xvfb comes up before IceWM and its clients. Keep the Android loading
        # indicator until the desktop has actually painted something.
        if self.last is None and all(high - low < 64 for low, high in picture.getextrema()):
            if time.monotonic() - self.waiting > 45:
                raise RuntimeError('X11 desktop has not drawn a window')
            return b''
        self.last = raw
        buf = io.BytesIO()
        picture.save(buf, 'JPEG', quality=82, subsampling=0)
        return buf.getvalue()

    def input(self, command):
        from Xlib import X, XK
        from Xlib.ext import xtest
        if not self.display:
            return
        action, *values = command.decode('ascii').split()
        if action in ('down', 'move', 'up', 'click'):
            x, y, button = map(int, values)
            if 0 <= x < WIDTH and 0 <= y < HEIGHT and 1 <= button <= 5:
                xtest.fake_input(self.display, X.MotionNotify, x=x, y=y)
                if action in ('down', 'click'):
                    xtest.fake_input(self.display, X.ButtonPress, button)
                if action in ('up', 'click'):
                    xtest.fake_input(self.display, X.ButtonRelease, button)
        elif action == 'key':
            (name,) = values
            symbol = ord(name) if len(name) == 1 else XK.string_to_keysym(name)
            code = self.display.keysym_to_keycode(symbol)
            if code:
                shift = self.display.keycode_to_keysym(code, 1) == symbol
                modifier = self.display.keysym_to_keycode(XK.XK_Shift_L)
                if shift:
                    xtest.fake_input(self.display, X.KeyPress, modifier)
                xtest.fake_input(self.display, X.KeyPress, code)
                xtest.fake_input(self.display, X.KeyRelease, code)
                if shift:
                    xtest.fake_input(self.display, X.KeyRelease, modifier)
        self.display.sync()


def session(serial):
    configure_session()
    child, master = pty.fork()
    if child == 0:
        os.execv('/bin/bash', ['/bin/bash', '-i'])
    desktop = Desktop()
    def emit(kind, body):
        reply(serial, kind, body)

    proxy = network.Network(emit)
    share = exchange.Share('/home/cordi/Share')
    agent = agents.Agent(emit)
    agent.start()
    buf = bytearray()
    reply(serial, b'CAPS', b'share-v1 share-v2 public-v1 preview-v1 agent-v1 grow-v1')
    reply(serial, b'HELLO', b'debian-13 arm64 v1')
    if os.path.exists('/run/cordi-resize-failed'):
        reply(serial, b'WARNING', 'ext4 自动扩容失败，请检查 /run/cordi-resize.log'.encode())
    try:
        while True:
            ready, _, _ = select.select([serial, master], [], [], 1)
            if master in ready:
                try:
                    data = os.read(master, 4096)
                except OSError:
                    return
                if not data:
                    return
                reply(serial, b'OUT', data)
            if serial not in ready:
                continue
            chunk = os.read(serial, 4096)
            if not chunk:
                return
            buf.extend(chunk)
            while b'\n' in buf:
                line, _, buf = buf.partition(b'\n')
                if len(line) > MAX_LINE or not line.startswith(PREFIX):
                    continue
                try:
                    kind, _, encoded = bytes(line[4:]).partition(b' ')
                    payload = base64.b64decode(encoded, validate=True)
                    if kind == b'IN':
                        write_all(master, payload)
                    elif kind == b'SIZE':
                        cols, rows = map(int, payload.split())
                        if 1 <= cols <= 512 and 1 <= rows <= 256:
                            fcntl.ioctl(master, termios.TIOCSWINSZ,
                                        struct.pack('HHHH', rows, cols, 0, 0))
                    elif kind == b'FRAME':
                        reply(serial, b'JPEG', desktop.frame(payload == b'force'))
                    elif kind == b'X':
                        desktop.input(payload)
                    elif kind == b'NETWORK' and payload in (b'1', b'public'):
                        public = payload == b'public' and os.path.exists('/run/cordi-public')
                        try:
                            proxy.start(public)
                            reply(serial, b'NETREADY', b'public' if public else b'https')
                        except OSError:
                            reply(serial, b'WARNING', '来宾网络服务启动失败'.encode())
                    elif kind in (b'NETACK', b'NETOK', b'NETRX', b'NETFIN', b'NETDONE', b'UDPRX', b'PORTOPEN'):
                        proxy.handle(kind, payload)
                    elif kind == b'AREPLY':
                        agent.answer(payload)
                    elif kind in (b'FLIST', b'FPAGE', b'FMKDIR', b'FREAD', b'FHASH',
                                  b'FGET', b'FNEXT', b'FPUT', b'FWRITE', b'FSAVE', b'FCANCEL'):
                        share.receive(kind, payload, emit)
                    elif kind == b'STOP':
                        return
                except Exception as error:
                    reply(serial, b'ERROR', str(error).encode()[:512])
            if len(buf) > MAX_LINE:
                buf.clear()
    finally:
        agent.close()
        proxy.close()
        share.close()
        desktop.close()
        os.close(master)
        try:
            os.kill(child, signal.SIGHUP)
        except ProcessLookupError:
            pass
        reply(serial, b'BYE')


if __name__ == '__main__':
    port = os.open('/dev/hvc0', os.O_RDWR | os.O_NOCTTY | os.O_CLOEXEC)
    tty.setraw(port, termios.TCSANOW)
    write_all(port, b'\n')
    session(port)
