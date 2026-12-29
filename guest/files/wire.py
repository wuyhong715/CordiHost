"""Bidirectional console framing. Old clients stay on CH1 until they opt in."""
import base64
import os
import re
import select
import threading
import time

MAX_LINE = 128 * 1024
MAX_RAW = 65536 + 32
MAX_QUOTED = MAX_RAW * 4 // 3
RAW_INPUT = frozenset((b'IN', b'TABIN', b'NETRX', b'UDPRX', b'AREPLY', b'FPAGE', b'FWRITE', b'FZWRITE',
                       b'TEXT', b'SUBMIT', b'OPENFILE'))
FRAMES = frozenset((b'JPEG', b'PATCH'))
RAW_OUTPUT = FRAMES | {b'OUT', b'TABOUT', b'NETTX', b'UDPTX', b'FOK', b'ACALL', b'WINDOWS', b'CLIP'}
DISPLAY = b'io.github.cordihost.frames'
FILE_REPLIES = b'io.github.cordihost.replies'


def output_port(expected):
    """Open only fixed, output-only virtio ports before dropping privileges."""
    if expected not in (DISPLAY, FILE_REPLIES):
        raise ValueError('unsupported port')
    directory = '/sys/class/virtio-ports'
    # A virtio-gpu PCI device can finish probing after virtio-serial. Keep the
    # optional port negotiation from racing that enumeration, while returning
    # immediately on AVF guests that do not expose the sysfs directory.
    deadline = time.monotonic() + 10
    while True:
        try:
            for entry in os.listdir(directory):
                if not re.fullmatch(r'vport[0-9]+p[0-9]+', entry):
                    continue
                with open(f'{directory}/{entry}/name', 'rb') as name:
                    if name.read(64).strip() == expected:
                        return os.open('/dev/' + entry, os.O_WRONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
        except OSError:
            if not os.path.isdir(directory):
                break  # AVF, single-port QEMU, or an unavailable backend.
        if time.monotonic() >= deadline:
            break
        time.sleep(0.05)
    return None


def header(kind, length):
    return b'CH2 ' + kind + b' ' + str(length).encode('ascii') + b'\n'


def write_all(fd, data, deadline=None):
    view = memoryview(data)
    while view:
        try:
            n = os.write(fd, view)
        except BlockingIOError:
            if deadline is None:
                raise
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not select.select([], [fd], [], remaining)[1]:
                raise TimeoutError('output port stalled')
            continue
        if n <= 0:
            raise OSError('console disconnected')
        view = view[n:]


class Console:
    def __init__(self, serial, frames=None, replies=None, output=None):
        self.serial = serial
        self.output = serial if output is None else output
        self.frames = frames
        self.replies = replies
        self.binary = self.dedicated = self.file_port = False
        self.lock = threading.Lock()
        self.buffer = bytearray()
        self.pending = None

    def negotiate(self, option):
        if self.binary or option not in (b'v2', b'v2 display', b'v2 files', b'v2 display files'):
            return
        with self.lock:
            self.dedicated = self.frames is not None and b'display' in option.split()
            self.file_port = self.replies is not None and b'files' in option.split()
            self._announce()
            self.binary = True

    def _announce(self):
        selected = b'v2 display' if self.dedicated else b'v2'
        if self.file_port:
            selected += b' files'
        write_all(self.output, b'CH1 WIREOK ' + base64.b64encode(selected) + b'\n')

    def _release(self, port):
        fd = getattr(self, port)
        if fd is not None:
            setattr(self, port, None)
            try:
                os.close(fd)
            except OSError:
                pass

    def emit(self, kind, payload=b''):
        # Exactly one X worker owns the dedicated output. A slow screen must
        # not keep the console lock from the terminal, network and file ACKs.
        if kind in FRAMES and self.dedicated:
            fd = self.frames
            if fd is None:
                return  # Session is closing.
            try:
                deadline = time.monotonic() + 4
                write_all(fd, header(kind, len(payload)), deadline)
                write_all(fd, payload, deadline)
                return
            except OSError:
                with self.lock:
                    if not self.dedicated:
                        return
                    self.dedicated = False
                    self._release('frames')
                    self._announce()
                # Retry the entire patch on the negotiated console. The peer
                # discards any partial frame on the disconnected socket.
        # A virtconsole may discard output under backpressure. A regular
        # virtserialport can throttle instead. Only the bridge loop writes
        # these replies. The display must remain independent of bulk I/O.
        if kind == b'FOK' and self.file_port:
            try:
                deadline = time.monotonic() + 8
                write_all(self.replies, header(kind, len(payload)), deadline)
                write_all(self.replies, payload, deadline)
                return
            except OSError:
                with self.lock:
                    self.file_port = False
                    self._release('replies')
                    self._announce()
                # Never append a tail to a partial response on another fd.
                # Repeat an id-only ACK in full. Data must be retried in
                # a new transaction, including any final short read.
                if len(payload) > 4:
                    kind = b'FERR'
                    payload = payload[:4] + '文件通道已断开，请重试'.encode()
        with self.lock:
            if self.binary and kind in RAW_OUTPUT:
                write_all(self.output, header(kind, len(payload)))
                write_all(self.output, payload)
            else:
                write_all(self.output, b'CH1 ' + kind + b' ' + base64.b64encode(payload) + b'\n')

    def receive(self, chunk):
        """Parse arbitrary read boundaries without rescanning partial bodies."""
        self.buffer.extend(chunk)
        pos = 0
        while True:
            if self.pending is not None:
                kind, length = self.pending
                if len(self.buffer) - pos < length:
                    break
                self.pending = None
                body = bytes(memoryview(self.buffer)[pos:pos+length])
                pos += length
                # hvc0 intercepts Ctrl-O before the tty raw-mode setting.
                # Only Android-to-guest CH2 bodies use DLE byte stuffing.
                if b'\x0f' in body or re.search(rb'\x10(?![OP])', body):
                    raise ValueError('invalid console escape')
                if b'\x10' in body:
                    body = body.replace(b'\x10O', b'\x0f').replace(b'\x10P', b'\x10')
                if len(body) > MAX_RAW:
                    raise ValueError('oversized binary payload')
                yield kind, body
                continue
            end = self.buffer.find(b'\n', pos)
            if end < 0:
                if len(self.buffer) - pos > MAX_LINE:
                    raise ValueError('oversized console line')
                break
            line = bytes(self.buffer[pos:end])
            pos = end + 1
            if len(line) > MAX_LINE:
                raise ValueError('oversized console line')
            if line.startswith(b'CH2 ') and self.binary:
                kind, _, size = line[4:].partition(b' ')
                if (kind not in RAW_INPUT or not 1 <= len(size) <= 5 or
                        not size.isdigit() or int(size) > MAX_QUOTED):
                    raise ValueError('invalid binary header')
                self.pending = kind, int(size)
            elif line.startswith(b'CH1 '):
                kind, _, encoded = line[4:].partition(b' ')
                try:
                    value = base64.b64decode(encoded, validate=True)
                except ValueError:
                    continue
                yield kind, value
        if pos:
            del self.buffer[:pos]

    def close(self):
        with self.lock:
            self.dedicated = self.file_port = False
            self._release('frames')
            self._release('replies')
