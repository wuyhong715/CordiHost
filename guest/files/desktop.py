"""A local X11 workstation for the unprivileged Debian user.

The display, applications, PTYs and Android foreground service all have
separate lifetimes. No network display listener is needed. Input and image
capture each own an X connection. A slow encoder or display port does not
hold up keystrokes, network ACKs or terminal traffic.
"""
from collections import OrderedDict, deque
import io
import json
import os
import queue
import select
import struct
import subprocess
import threading
import time
import unicodedata

MODES = ((1024, 640), (720, 1024), (800, 600), (1280, 800), (1600, 900), (1920, 1080),
         (720, 1200), (1440, 640))
APPS = frozenset('files share editor images archive tasks calculator apps software terminal'.split())
WINDOW_COMMANDS = (b'FOCUS', b'MAXIMIZE', b'RESTORE', b'MINIMIZE')
COMMANDS = (b'FRAME', b'UNWATCH', b'VIEW', b'X', b'APP', b'WINDOWS', b'TEXT', b'SUBMIT', b'CLIPREAD', b'OPENFILE', b'NATIVEOFF') + WINDOW_COMMANDS
VIEWERS = {b'editor': '/usr/bin/mousepad', b'images': '/usr/bin/ristretto'}
CLIP_LIMIT = 8192
DEVNULL = subprocess.DEVNULL
QUALITIES = (86, 72, 54, 28)
MAX_JPEG = 1500000
WALLPAPERS = '/usr/local/share/cordihost/wallpapers'


def wallpaper_key(path):
    # Only the small, bundled PNG has prepared versions. Do not hash large
    # user replacements, and never use a stale crop for a different source.
    import hashlib
    with open(path, 'rb') as source:
        data = source.read(256 * 1024 + 1)
    if len(data) <= 256 * 1024:
        return hashlib.sha256(data).hexdigest()


def fitted_wallpaper(path, width, height):
    from PIL import Image, ImageOps
    try:
        with Image.open(path) as source:
            if source.width * source.height > 16000000:
                raise ValueError('background too large')
            picture = ImageOps.fit(source.convert('RGB'), (width, height),
                                   method=Image.Resampling.BILINEAR, centering=(0.68, 0.5))
            return picture.tobytes('raw', 'BGRX')
    except Image.DecompressionBombError as error:
        raise ValueError('background too large') from error


def wallpaper_pixels(path, width, height, directory=WALLPAPERS):
    import zlib
    key = wallpaper_key(path)
    if key:
        try:
            size = width * height * 4
            with open(os.path.join(directory, f'{key}-{width}x{height}.z'), 'rb') as prepared:
                decoder = zlib.decompressobj()
                # A zlib stream can be slightly larger than its input.
                pixels = decoder.decompress(prepared.read(size + size // 100 + 64), size + 1)
                if decoder.eof and not decoder.unused_data and len(pixels) == size:
                    return pixels
        except (OSError, zlib.error):
            pass
    return fitted_wallpaper(path, width, height)


def region(rectangles, width, height):
    """Intersect the union of damage bounds with the current root window."""
    left, top, right, bottom = width, height, 0, 0
    for x, y, w, h in rectangles:
        if w <= 0 or h <= 0 or x >= width or y >= height or x+w <= 0 or y+h <= 0:
            continue
        left, top = min(left, max(0, x)), min(top, max(0, y))
        right, bottom = max(right, min(width, x+w)), max(bottom, min(height, y+h))
    if left < right and top < bottom:
        return left, top, right - left, bottom - top


def encode(picture, lossless):
    data = io.BytesIO()
    if lossless:
        picture.save(data, 'PNG', compress_level=1)
        return data.getvalue()
    # Worst-case photos or a full screen of noise must fit the 2 MiB
    # base64 line limit. Always send a complete, decodable image.
    for quality in QUALITIES:
        data.seek(0)
        data.truncate()
        picture.save(data, 'JPEG', quality=quality, subsampling=0 if quality == 86 else 2)
        if data.tell() <= MAX_JPEG:
            return data.getvalue()
    raise ValueError('画面过大，请降低分辨率')


class SharedCapture:
    """An event-free X connection with one reusable, private MIT-SHM buffer."""
    def __init__(self, screen, root, path='/usr/local/lib/cordi_capture.so'):
        import ctypes as c
        self.c = c
        self.lib = lib = c.CDLL(path)
        lib.capture_open.argtypes = [c.c_char_p, c.c_uint32]
        lib.capture_open.restype = c.c_void_p
        lib.capture_close.argtypes = [c.c_void_p]
        lib.capture_close.restype = None
        lib.capture_read.argtypes = [c.c_void_p, c.POINTER(c.c_int), c.c_int]
        lib.capture_read.restype = c.c_void_p
        lib.capture_painted.argtypes = [c.c_void_p]
        lib.capture_painted.restype = c.c_int
        lib.capture_jpeg.argtypes = [c.c_void_p, c.c_int, c.POINTER(c.c_ulong)]
        lib.capture_jpeg.restype = c.c_void_p
        self.session = lib.capture_open(screen.encode('ascii'), root)
        if not self.session:
            raise OSError('shared capture unavailable')

    def read(self, area, direct, trim=False, initial=False):
        box = (self.c.c_int * 4)(*area)
        pixels = self.lib.capture_read(self.session, box, int(trim))
        if not pixels:
            raise OSError('shared capture failed')
        if box[2] == 0 or (initial and not self.lib.capture_painted(self.session)):
            return None, None
        if not direct or (trim and box[2]*box[3] <= 150000):
            return tuple(box), self.c.string_at(pixels, 4 * box[2] * box[3])
        # Encode directly from Xvfb's BGRX pixels. No Python copy of a full
        # image, RGB conversion, or new JPEG buffer for each frame.
        size = self.c.c_ulong()
        for quality in QUALITIES:
            data = self.lib.capture_jpeg(self.session, quality, self.c.byref(size))
            if not data:
                raise OSError('JPEG compression failed')
            if 0 < size.value <= MAX_JPEG:
                return tuple(box), self.c.string_at(data, size.value)
        raise ValueError('画面过大，请降低分辨率')

    def close(self):
        self.lib.capture_close(self.session)
        self.session = None


def clean_title(value):
    return ''.join(ch for ch in value if unicodedata.category(ch)[0] != 'C')[:96].strip()


def read_clipboard():
    """Bound the wait and amount read even for a non-cooperative client."""
    child = subprocess.Popen(['xclip', '-selection', 'clipboard', '-out', '-target', 'UTF8_STRING'],
                             stdin=DEVNULL, stdout=subprocess.PIPE, stderr=DEVNULL)
    try:
        result = bytearray()
        end = time.monotonic() + 4
        while time.monotonic() < end:
            if not select.select([child.stdout], [], [], max(0, end-time.monotonic()))[0]:
                break
            block = os.read(child.stdout.fileno(), CLIP_LIMIT + 1 - len(result))
            if not block:
                if child.wait(timeout=1) != 0:
                    raise ValueError('Linux 剪贴板没有可用文本')
                value = result.decode('utf-8')
                if '\0' in value:
                    raise ValueError('仅可复制普通文本')
                return bytes(result)
            result.extend(block)
            if len(result) > CLIP_LIMIT:
                raise ValueError('剪贴板文本超过 8 KiB')
        raise ValueError('读取 Linux 剪贴板超时')
    finally:
        child.stdout.close()
        if child.poll() is None:
            child.kill()
        child.wait()


class ClipboardOwner(threading.Thread):
    """Serve a single UTF-8 clipboard value on its own X connection.

    Selection conversion is asynchronous, even across a display.sync().
    The next key (in particular Return) must follow SelectionNotify. Keep
    the selection available for subsequent pastes until another app copies.
    """
    def __init__(self, text):
        super().__init__(name='ime-selection', daemon=True)
        self.text = text
        self.ready = threading.Event()
        self.served = threading.Event()
        self.closed = threading.Event()
        self.start()

    def run(self):
        from Xlib import display, X, Xatom, protocol
        link = display.Display()
        try:
            win = link.screen().root.create_window(0, 0, 1, 1, 0, X.CopyFromParent)
            selection, targets, utf8, plain, text = map(link.intern_atom, (
                'CLIPBOARD', 'TARGETS', 'UTF8_STRING', 'text/plain;charset=utf-8', 'TEXT'))
            win.set_selection_owner(selection, X.CurrentTime)
            if link.get_selection_owner(selection) != win:
                return
            self.ready.set()
            while not self.closed.is_set():
                if not link.pending_events() and not select.select([link.fileno()], [], [], 0.2)[0]:
                    continue
                event = link.next_event()
                if event.type == X.SelectionClear:
                    return
                if event.type != X.SelectionRequest or event.selection != selection:
                    continue
                prop = event.property or event.target
                remote = event.requestor
                transfer = event.target in (utf8, plain, text)
                if event.target == targets:
                    remote.change_property(prop, Xatom.ATOM, 32, [targets, utf8, plain, text])
                elif transfer:
                    remote.change_property(prop, plain if event.target == plain else utf8, 8, self.text)
                else:
                    prop = X.NONE
                remote.send_event(protocol.event.SelectionNotify(
                    time=event.time, requestor=remote, selection=selection,
                    target=event.target, property=prop))
                link.sync()
                if transfer:
                    self.served.set()
        finally:
            link.close()

    def close(self):
        self.closed.set()
        self.join(0.5)


class Desktop:
    def __init__(self, emit, document=None):
        self.emit = emit
        self.document = document
        self.processes = []
        self.display = None
        self.capture = None
        self.encoder = None
        self.frames = queue.Queue(maxsize=1)
        self.pointer_position = None
        self.native_display = False
        self.mode = MODES[0]
        self.atoms = {}
        self.backgrounds = OrderedDict()
        self.last_full = 0
        self.painted = False
        self.buttons = set()
        self.damage = None
        self.selection = None
        self.condition = threading.Condition()
        # A waiting damage request is interruptible by keys, input mode
        # changes, a foreground transition or shutdown. Only the X worker
        # touches the display, including the pending Xlib event queue.
        self.wakeup = os.eventfd(0, os.EFD_CLOEXEC | os.EFD_NONBLOCK)
        self.selecting = False
        self.batch = 0
        self.watch_until = None
        self.requests = deque()
        self.stopping = threading.Event()
        self.thread = threading.Thread(target=self._worker, name='linux-desktop', daemon=True)
        self.thread.start()

    def handle(self, kind, payload):
        if kind not in COMMANDS:
            return False
        limit = 4096 if kind == b'OPENFILE' else CLIP_LIMIT if kind in (b'TEXT', b'SUBMIT') else 128
        if len(payload) > limit:
            return True
        with self.condition:
            if self.stopping.is_set():
                return True
            if kind == b'X' and payload.startswith(b'move ') and self.requests:
                prev, data = self.requests[-1]
                if prev == kind and data.startswith(b'move '):
                    self.requests.pop()
            if len(self.requests) >= 256:
                # Abort an overloaded input batch, never replay stale clicks.
                self.requests.clear()
                self.requests.append((b'X', b'reset'))
                self.emit(b'DESKERR', '桌面输入繁忙，请重试'.encode())
            self.requests.append((kind, payload))
            self._wake()
        return True

    def _wake(self):
        if self.selecting:
            os.eventfd_write(self.wakeup, 1)
        else:
            self.condition.notify()

    def _next(self):
        with self.condition:
            if self.watch_until is None:
                self.condition.wait_for(lambda: self.requests or self.stopping.is_set(), 5)
            if self.stopping.is_set():
                return None
            if self.requests:
                if self.watch_until is not None and self.batch >= 8:
                    # Continuous motion must not starve screen updates.
                    self.batch = 0
                    return b'FRAME', b'watch'
                self.batch += 1
                return self.requests.popleft()
            self.batch = 0
            if self.watch_until is None:
                return None
            self.selecting = True
        try:
            timeout = max(0, self.watch_until - time.monotonic())
            # Xlib can already have consumed bytes while handling an input.
            if self.painted and timeout and not self.display.pending_events():
                ready, _, _ = select.select([self.wakeup, self.display], [], [], timeout)
                if self.wakeup in ready:
                    os.eventfd_read(self.wakeup)
                    return None
            return b'FRAME', b'watch'
        finally:
            with self.condition:
                self.selecting = False

    def _worker(self):
        try:
            while not self.stopping.is_set():
                kind = b'FRAME'
                try:
                    task = self._next()
                    if self.stopping.is_set():
                        break
                    self.processes = [p for p in self.processes if p.poll() is None]
                    if not task:
                        continue
                    kind, data = task
                    self._dispatch(kind, data)
                except Exception as error:
                    if self.stopping.is_set():
                        break
                    if kind == b'FRAME':
                        self.watch_until = None
                        self.painted = False
                        if self.native_display:
                            # Xorg can connect and still fail while applying
                            # the requested mode or initializing capture.
                            # Drop the failed Xorg server so the next frame
                            # request can open the durable Xvfb path.
                            self.native_display = False
                            os.environ.pop('CORDI_NATIVE_DISPLAY', None)
                            self._drop_display()
                            self.emit(b'NATIVEFAIL', 'Xorg modesetting 初始化失败，已回退 Xvfb'.encode())
                        self.emit(b'ERROR', str(error).encode()[:512])
                    else:
                        self.emit(b'DESKERR', str(error).encode()[:512])
        finally:
            os.close(self.wakeup)
            self._finish()

    def _dispatch(self, kind, data):
        if kind == b'VIEW':
            mode = tuple(map(int, data.split()))
            if mode not in MODES:
                raise ValueError('不可用的桌面分辨率')
            if not self.display:
                self.mode = mode
            elif mode != self.mode:
                self.resize(mode)
        elif kind == b'NATIVEOFF':
            # Android could not attach the crosvm Surface. This normally
            # arrives before the first FRAME, so the next open() selects Xvfb.
            # Clearing the marker also prevents a later reconnect from
            # repeatedly attempting the known-bad profile.
            os.environ.pop('CORDI_NATIVE_DISPLAY', None)
            self.native_display = False
        elif kind == b'FRAME':
            self.open()
            self.frame(data)
        elif kind == b'UNWATCH':
            if self.watch_until is not None:
                self.watch_until = None
                self.emit(b'JPEG', b'')
        elif kind == b'APP':
            app = data.decode('ascii')
            if app not in APPS:
                raise ValueError('未知的应用')
            self.open()
            self.spawn('/usr/local/bin/cordi-app', app)
        elif kind == b'OPENFILE':
            # A native toolbar choice is required. Never execute a shared
            # document or ask the desktop to resolve an arbitrary association.
            app, length, path = data.split(b' ', 2)
            if app not in VIEWERS or not self.document or not length.isdigit():
                raise ValueError('暂不支持该文件')
            selected = self.document(path.decode(), int(length))
            self.open()
            self.spawn(VIEWERS[app], selected)
        elif not self.display:
            return
        elif kind == b'X':
            self.input(data)
        elif kind in (b'TEXT', b'SUBMIT'):
            if data:
                self.text(data)
            if kind == b'SUBMIT':
                self.input(b'key Return')
        elif kind == b'WINDOWS':
            listing = json.dumps(self.windows(), ensure_ascii=False, separators=(',', ':')).encode()
            self.emit(b'WINDOWS', listing)
        elif kind in WINDOW_COMMANDS:
            target = int(data)
            if not any(w['id'] == target for w in self.windows()):
                raise ValueError('窗口已关闭')
            if kind == b'MINIMIZE':
                self.run('xdotool', 'windowminimize', str(target))
                return
            self.run('wmctrl', '-i', '-a', hex(target))
            if kind in (b'MAXIMIZE', b'RESTORE'):
                action = 'add' if kind == b'MAXIMIZE' else 'remove'
                self.run('wmctrl', '-i', '-r', hex(target), '-b', action + ',maximized_vert,maximized_horz')
        elif kind == b'CLIPREAD' and len(data) == 8:
            self.emit(b'CLIP', data + read_clipboard())

    def spawn(self, *args):
        self.processes = [p for p in self.processes if p.poll() is None]
        env = dict(os.environ, LANG='zh_CN.UTF-8', LANGUAGE='zh_CN', LC_NUMERIC='C')
        child = subprocess.Popen(args, stdin=DEVNULL, stdout=DEVNULL, stderr=DEVNULL,
                                 env=env, start_new_session=True)
        self.processes.append(child)
        return child

    @staticmethod
    def run(*args, data=None):
        return subprocess.run(args, input=data, stdin=DEVNULL if data is None else None,
                              stdout=DEVNULL, stderr=DEVNULL, check=True, timeout=12)

    def _atom(self, name):
        # These identifiers are constant for the lifetime of the X server.
        # Resolving every one for every window requires a synchronous reply.
        if name not in self.atoms:
            self.atoms[name] = self.display.intern_atom(name)
        return self.atoms[name]

    def _switch_output(self, w, h):
        """Resize our single Xvfb output without starting three xrandr processes."""
        from Xlib.ext import randr
        screen = self.root.xrandr_get_screen_resources_current()
        if len(screen.outputs) != 1 or len(screen.crtcs) != 1:
            raise RuntimeError('未找到桌面显示器')
        output, crtc = screen.outputs[0], screen.crtcs[0]
        target = next((m.id for m in screen.modes if (m.width, m.height) == (w, h)), None)
        if target is None:
            # Xvfb advertises only its initial mode. Use the same 60 Hz
            # timings as our previous xrandr --newmode invocation.
            name = f'{w}x{h}'
            info = dict(id=0, width=w, height=h, dot_clock=(w+160)*(h+24)*60,
                        h_sync_start=w+40, h_sync_end=w+80, h_total=w+160, h_skew=0,
                        v_sync_start=h+3, v_sync_end=h+9, v_total=h+24,
                        name_length=len(name), flags=randr.HSyncNegative | randr.VSyncPositive)
            target = self.root.xrandr_create_mode(info, name).mode
            self.display.xrandr_add_output_mode(output, target)
            screen = self.root.xrandr_get_screen_resources_current()

        def activate(mode, outputs):
            reply = self.display.xrandr_set_crtc_config(
                crtc, screen.config_timestamp, 0, 0, mode, randr.Rotate_0, outputs)
            if reply.status != randr.SetConfigSuccess:
                raise RuntimeError('切换分辨率失败')

        def size(width, height):
            # Match Xvfb's default 100 dpi, including after repeated rotations.
            self.root.xrandr_set_screen_size(width, height, round(width*.254), round(height*.254))

        before = self.display.xrandr_get_crtc_info(crtc, screen.config_timestamp)
        # The active scanout can exceed one edge of the new root when the
        # phone rotates. Keep other clients out of this short transition.
        self.display.grab_server()
        try:
            activate(0, [])
            try:
                size(w, h)
                activate(target, [output])
            except Exception:
                if before.mode:
                    size(before.width, before.height)
                    activate(before.mode, [output])
                raise
        finally:
            self.display.ungrab_server()
            self.display.flush()

    def resize(self, mode):
        # No capture may span two XRandR geometries.
        self.frames.join()
        w, h = mode
        self.release_buttons()
        self.pointer_position = None
        self._switch_output(w, h)
        actual = self.root.get_geometry()
        if (actual.width, actual.height) != mode:
            raise RuntimeError('X11 未能切换分辨率')
        self.mode = mode
        self.painted = False
        self.waiting = time.monotonic()
        if self.capture is not None:
            self._fit_windows(w, h)
        self._wallpaper(w, h)

    def _wallpaper(self, width, height):
        # Install a pixmap of this exact size. With a persistent icewmbg the
        # old root pixmap can instead be tiled after a live RandR rotation.
        from Xlib import X
        try:
            path = os.path.expanduser('~/.icewm/themes/Cordi/wall.png')
            stat = os.stat(path)
            key = (width, height, stat.st_dev, stat.st_ino, stat.st_mtime_ns, stat.st_ctime_ns, stat.st_size)
            if key in self.backgrounds:
                self.backgrounds.move_to_end(key)
                self.root.change_attributes(background_pixmap=self.backgrounds[key])
                self.root.clear_area()
                self.display.sync()
                return
            pixels = wallpaper_pixels(path, width, height)
        except (OSError, ValueError):
            self.root.change_attributes(background_pixel=0x122a36)
            self.root.clear_area()
            return
        surface = self.root.create_pixmap(width, height, 24)
        gc = surface.create_gc()
        try:
            stride = width * 4
            rows = (240 * 1024) // stride  # stay below a core X11 request
            for y in range(0, height, rows):
                end = min(y + rows, height)
                surface.put_image(gc, 0, y, width, end-y, X.ZPixmap, 24, 0,
                                  pixels[y*stride:end*stride])
            self.root.change_attributes(background_pixmap=surface)
            self.root.clear_area()
            self.display.sync()
        except Exception:
            surface.free()
            raise
        finally:
            gc.free()
        # Keep only the current and previous orientation. Rotating back on
        # phones avoids decoding, scaling and uploading the same pixels.
        self.backgrounds[key] = surface
        if len(self.backgrounds) > 2:
            self.backgrounds.popitem(last=False)[1].free()

    def _fit_windows(self, width, height):
        # IceWM already moves maximized windows and the taskbar. Some
        # clients (notably xterm) retain their old size across a rotation.
        from Xlib import X, error, protocol
        atom = self._atom
        maximized = {atom('_NET_WM_STATE_MAXIMIZED_' + axis) for axis in ('HORZ', 'VERT')}
        for item in self.windows():
            try:
                win = self.display.create_resource_object('window', item['id'])
                state = win.get_property(atom('_NET_WM_STATE'), X.AnyPropertyType, 0, 32)
                if state and maximized.intersection(state.value):
                    continue
                left, top, old_w, old_h = item['bounds']
                w, h = min(width-12, old_w), min(height-90, old_h)
                x = max(0, min(left-2, width-w-6))
                y = max(0, min(top-38, height-h-84))
                if ((old_w, old_h) != (w, h) or left+w > width-2 or
                        top+h > height-42 or left < 2 or top < 38):
                    # EWMH, just like wmctrl -e 0,x,y,w,h. One request per
                    # window, no extra guest process during a rotation.
                    change = protocol.event.ClientMessage(
                        window=win, client_type=atom('_NET_MOVERESIZE_WINDOW'),
                        data=(32, [0x0f00, x, y, w, h]))
                    self.root.send_event(change, event_mask=X.SubstructureRedirectMask | X.SubstructureNotifyMask)
            except error.XError:
                continue  # The application may have closed during resize.
        self.display.flush()

    def open(self):
        if self.display:
            return
        from Xlib import X, display
        try:
            address = os.environ['DBUS_SESSION_BUS_ADDRESS']
            self.spawn('dbus-daemon', '--session', '--address=' + address, '--nofork', '--nopidfile')
            screen = os.environ['DISPLAY']
            native = os.environ.get('CORDI_NATIVE_DISPLAY') == '1'

            def connect(server):
                until = time.monotonic() + 35
                while server.poll() is None and time.monotonic() < until and not self.stopping.is_set():
                    try:
                        self.display = display.Display(screen)
                        return True
                    except Exception:
                        self.stopping.wait(0.08)
                return False

            if native:
                server = self.spawn(
                    'Xorg', screen, '-config', '/etc/X11/xorg.conf.d/20-cordi-modesetting.conf',
                    '-noreset', '-nolisten', 'tcp', '-logfile', '/tmp/cordi-xorg.log'
                )
                connected = connect(server)
                if not connected:
                    if server.poll() is None:
                        server.terminate()
                    self.emit(b'NATIVEFAIL', 'Xorg modesetting 启动失败，已回退 Xvfb'.encode())
                    native = False
                    # Avoid retrying a known-bad DRM profile on every frame.
                    os.environ.pop('CORDI_NATIVE_DISPLAY', None)
                    self.display = None
                    server = self.spawn('Xvfb', screen, '-screen', '0', '1920x1200x24',
                                        '-nolisten', 'tcp', '-noreset')
                    connected = connect(server)
            else:
                server = self.spawn('Xvfb', screen, '-screen', '0', '1920x1200x24',
                                    '-nolisten', 'tcp', '-noreset')
                connected = connect(server)
            self.native_display = native and connected
            if not self.display:
                raise RuntimeError('X11 启动失败')
            if self.native_display:
                # This is the runtime confirmation. CAPS only advertises that
                # the image contains the profile and DRM userspace markers.
                self.emit(b'NATIVEREADY', b'Xorg modesetting')
            self.root = self.display.screen().root
            # Android already generates key repeats for held keys. A slow
            # emulated server must not repeat between an XTest press/release.
            self.display.change_keyboard_control(auto_repeat_mode=X.AutoRepeatModeOff)
            self.resize(self.mode)
            # Xvfb can generate a 32-byte DamageNotify while servicing
            # GetImage on the root. On a shared socket that event can land
            # inside the pixel reply, shifting the rows by eight pixels.
            # Keep a separate, event-free reader for image data.
            try:
                self.capture = SharedCapture(screen, self.root.id)
            except (ImportError, OSError, AttributeError):
                self.capture = display.Display(screen)
            self.damage = None
            if self.display.has_extension('DAMAGE'):
                from Xlib.ext import damage
                self.display.damage_query_version()
                self.damage = self.root.damage_create(damage.DamageReportBoundingBox)
            resources = os.path.expanduser('~/.Xresources')
            if os.path.isfile(resources):
                self.run('xrdb', '-nocpp', '-merge', resources)
            self.spawn('icewm')
            # The main graphical shell is independent of the PTY tabs.
            geometry = '62x21+12+58' if self.mode[0] <= 800 else '66x20+50+58'
            self.spawn('xterm', '-geometry', geometry, '-fa', 'DejaVu Sans Mono', '-fs', '13',
                       '-fg', '#e7faf4', '-bg', '#10202a', '-title', 'CordiHost  /  Debian')
        except Exception:
            self._finish()
            raise

    def close(self):
        self.stopping.set()
        with self.condition:
            self._wake()
        self.thread.join(4)

    def _drop_display(self):
        """Close a failed X server without joining the worker thread."""
        self.atoms.clear()
        self.backgrounds.clear()
        self.buttons.clear()
        self.pointer_position = None
        if self.selection:
            try:
                self.selection.close()
            except Exception:
                pass
            self.selection = None
        for connection in (self.capture, self.display):
            if connection:
                try:
                    connection.close()
                except Exception:
                    pass
        self.capture = self.display = None
        self.root = None
        self.damage = None
        for process in reversed(self.processes):
            if process.poll() is None:
                process.terminate()
        for process in self.processes:
            try:
                process.wait(timeout=0.4)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        self.processes.clear()

    def _finish(self):
        if self.encoder is not None:
            self.frames.put(None)
            self.encoder.join()
            self.encoder = None
        self.atoms.clear()
        self.backgrounds.clear()  # closing the server below releases its pixmaps
        self.buttons.clear()
        self.pointer_position = None
        if self.selection:
            self.selection.close()
            self.selection = None
        for connection in (self.capture, self.display):
            if connection:
                try:
                    connection.close()
                except Exception:
                    pass
        self.capture = self.display = None
        for process in reversed(self.processes):
            if process.poll() is None:
                process.terminate()
        for process in self.processes:
            try:
                process.wait(timeout=0.4)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        self.processes.clear()

    def _damage_bounds(self):
        if self.damage is None:
            return (0, 0, *self.mode)
        self.display.sync()
        bounds = []
        for _ in range(self.display.pending_events()):
            event = self.display.next_event()
            if getattr(event, 'damage', None) == self.damage:
                rect = event.area
                bounds.append((rect.x, rect.y, rect.width, rect.height))
        if bounds:
            # Subtract BEFORE GetImage. Later draws either appear in this
            # sample or produce a notification for the following sample.
            self.display.damage_subtract(self.damage)
            self.display.sync()  # order the reset before the separate read
        return region(bounds, *self.mode)

    def _grab(self, area):
        raw = None
        if isinstance(self.capture, SharedCapture):
            try:
                patch = area[2:] != self.mode
                area, raw = self.capture.read(area, True, trim=patch, initial=not self.painted)
                if not area or not patch or area[2]*area[3] > 150000:
                    return area, raw
            except OSError:
                from Xlib import display
                self.capture.close()
                self.capture = display.Display(os.environ['DISPLAY'])
        from PIL import Image
        x, y, w, h = area
        if raw is None:
            from Xlib import X
            raw = self.capture.screen().root.get_image(x, y, w, h, X.ZPixmap, 0xffffffff).data
        image = Image.frombytes('RGB', (w, h), raw, 'raw', 'BGRX')
        if not self.painted and all(hi-lo < 40 for lo, hi in image.getextrema()):
            return area, None
        return area, encode(image, (w, h) != self.mode and w*h <= 150000)

    def frame(self, request):
        # One image credit at a time. A retry must observe whether the
        # previous image succeeded before consuming fresh damage.
        self.frames.join()
        now = time.monotonic()
        area = self._damage_bounds()
        watching = request == b'watch'
        if (request not in (b'diff', b'watch') or not self.painted or
                (area and now - self.last_full >= (90 if watching else 18))):
            area = (0, 0, *self.mode)
        if not area and watching:
            # One outstanding request, no idle XGetImage, no timer-driven
            # keyframes. The bounded heartbeat also recovers a missed wake.
            if self.watch_until is None:
                self.watch_until = now + 2.5
            if now < self.watch_until:
                return
        self.watch_until = None
        if not area:
            self.emit(b'JPEG', b'')
            return
        if self.encoder is None:
            self.encoder = threading.Thread(target=self._encode_frames, name='linux-display', daemon=True)
            self.encoder.start()
        self.frames.put((area, now))

    def _encode_frames(self):
        # Capture, encode and write in strict order. Meanwhile the X input
        # worker is free to send events to clients, even during a large JPEG.
        while True:
            frame = self.frames.get()
            try:
                if frame is None:
                    return
                if not self.stopping.is_set():
                    self._publish(*frame)
            except Exception as error:
                self.painted = False
                if not self.stopping.is_set():
                    try:
                        self.emit(b'ERROR', str(error).encode()[:512])
                    except OSError:
                        self.stopping.set()
            finally:
                self.frames.task_done()

    def _publish(self, area, now):
        area, data = self._grab(area)
        if not data:
            if not self.painted and now-self.waiting > 60:
                raise RuntimeError('桌面尚未绘制，请重新连接')
            self.emit(b'JPEG', b'')
            return
        x, y, w, h = area
        if (w, h) == self.mode:
            self.last_full = now
            self.emit(b'JPEG', data)
            self.painted = True
        else:
            # Small edits, selections and the blinking caret are lossless.
            header = struct.pack('!4H', *self.mode, x, y)
            self.emit(b'PATCH', header + data)

    def windows(self):
        from Xlib import X
        def prop(win, name, count):
            value = win.get_property(self._atom(name), X.AnyPropertyType, 0, count)
            return value.value if value else None

        active = prop(self.root, '_NET_ACTIVE_WINDOW', 1)
        ids = prop(self.root, '_NET_CLIENT_LIST_STACKING', 256)
        maximized = {self._atom('_NET_WM_STATE_MAXIMIZED_' + axis) for axis in ('HORZ', 'VERT')}
        hidden = self._atom('_NET_WM_STATE_HIDDEN')
        items = []
        if ids is not None:
            for wid in reversed(ids):
                try:
                    win = self.display.create_resource_object('window', wid)
                    title = prop(win, '_NET_WM_NAME', 128)
                    label = clean_title(title.decode('utf-8', 'replace') if title else win.get_wm_name() or '')
                    if label:
                        cls = (win.get_wm_class() or ('', ''))[-1]
                        pos = self.root.translate_coords(win, 0, 0)
                        size = win.get_geometry()
                        flags = set(prop(win, '_NET_WM_STATE', 32) or ())
                        items.append(dict(id=wid, title=label, program=clean_title(cls)[:48],
                                          bounds=[pos.x, pos.y, size.width, size.height],
                                          maximized=maximized <= flags, minimized=hidden in flags,
                                          active=bool(active and active[0] == wid)))
                except Exception:
                    continue  # Window disappeared between the two queries.
                if len(items) >= 24:
                    break
        return items

    def release_buttons(self):
        if self.display and self.buttons:
            from Xlib import X
            from Xlib.ext import xtest
            for button in self.buttons:
                xtest.fake_input(self.display, X.ButtonRelease, button)
            self.buttons.clear()
            self.display.flush()

    def modifier_keys(self, mask):
        if not mask:
            return ()
        from Xlib import XK
        return tuple(self.display.keysym_to_keycode(key) for i, key in enumerate(
            (XK.XK_Shift_L, XK.XK_Control_L, XK.XK_Alt_L, XK.XK_Super_L)) if mask & (1 << i))

    def pointer(self, action, x, y, button, mask=0):
        from Xlib import X
        from Xlib.ext import xtest
        if not (0 <= x < self.mode[0] and 0 <= y < self.mode[1] and 1 <= button <= 7 and 0 <= mask <= 3):
            return
        # Ctrl/Shift are scoped to the event. Unplugging a keyboard or
        # switching apps mid-drag must never leave a modifier pressed.
        modifiers = self.modifier_keys(mask)
        try:
            for mod in modifiers:
                xtest.fake_input(self.display, X.KeyPress, mod)
            # Android often ends a drag at the last MOVE coordinate. A second
            # XTest motion before release would drag the selection twice.
            if action != 'up' or (x, y) != self.pointer_position:
                xtest.fake_input(self.display, X.MotionNotify, x=x, y=y)
                self.pointer_position = x, y
            if action in ('down', 'click'):
                xtest.fake_input(self.display, X.ButtonPress, button)
                self.buttons.add(button)
            if action in ('up', 'click'):
                xtest.fake_input(self.display, X.ButtonRelease, button)
                self.buttons.discard(button)
        finally:
            for mod in reversed(modifiers):
                xtest.fake_input(self.display, X.KeyRelease, mod)

    def key(self, name, mask=0):
        from Xlib import X, XK
        from Xlib.ext import xtest
        symbol = ord(name) if len(name) == 1 else XK.string_to_keysym(name)
        code = self.display.keysym_to_keycode(symbol)
        if not code or not 0 <= mask <= 15:
            return
        if self.display.keycode_to_keysym(code, 1) == symbol:
            mask |= 1
        modifiers = self.modifier_keys(mask)
        for mod in modifiers:
            xtest.fake_input(self.display, X.KeyPress, mod)
        xtest.fake_input(self.display, X.KeyPress, code)
        xtest.fake_input(self.display, X.KeyRelease, code)
        for mod in reversed(modifiers):
            xtest.fake_input(self.display, X.KeyRelease, mod)

    def input(self, command):
        action, *values = command.decode('ascii').split()
        if action in ('down', 'move', 'up', 'click'):
            self.pointer(action, *map(int, values))
        elif action == 'reset':
            self.release_buttons()
        elif action == 'key':
            self.key(*values)
        elif action == 'chord':
            mask, name = values
            self.key(name, int(mask))
        self.display.flush()

    def text(self, data):
        text = data.decode('utf-8')
        if not text or '\0' in text or len(data) > CLIP_LIMIT:
            raise ValueError('粘贴内容无效')
        if len(text) <= 192 and all(' ' <= c <= '~' for c in text):
            for char in text:
                self.key('space' if char == ' ' else char)
        else:
            # Clipboard paste handles multi-codepoint IME commits, emoji
            # and non-Latin scripts. No text is included in process arguments.
            focus = self.display.get_input_focus().focus
            term = False
            for _ in range(8):
                if not hasattr(focus, 'get_wm_class') or focus == self.root:
                    break
                classes = focus.get_wm_class()
                if classes:
                    term = any(v.lower() in ('xterm', 'uxterm') for v in classes)
                    break
                focus = focus.query_tree().parent
            if self.selection:
                self.selection.close()
            self.selection = ClipboardOwner(data)
            if not self.selection.ready.wait(4):
                raise ValueError('Linux 剪贴板尚未就绪')
            self.key('v', 3 if term else 2)
            self.display.flush()
            if not self.selection.served.wait(5):
                raise ValueError('请先点击目标输入框，未能确认粘贴')
        self.display.flush()
