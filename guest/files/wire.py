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


def display_port():
    """Open only the fixed, local virtio port before dropping privileges."""
    directory = '/sys/class/virtio-ports'
    try:
        for entry in os.listdir(directory):
            if not re.fullmatch(r'vport[0-9]+p[0-9]+', entry):
                continue
            with open(f'{directory}/{entry}/name', 'rb') as name:
                if name.read(64).strip() == DISPLAY:
                    return os.open('/dev/' + entry, os.O_WRONLY | os.O_NOFOLLOW | os.O_NONBLOCK | os.O_CLOEXEC)
    except OSError:
        pass  # AVF, single-port QEMU, or an unavailable optional backend.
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
                raise TimeoutError('display port stalled')
            continue
        if n <= 0:
            raise OSError('console disconnected')
        view = view[n:]


class Console:
    def __init__(self, serial, frames=None):
        self.serial = serial
        self.frames = frames
        self.binary = self.dedicated = False
        self.lock = threading.Lock()
        self.buffer = bytearray()
        self.pending = None

    def negotiate(self, option):
        if self.binary or option not in (b'v2', b'v2 display'):
            return
        with self.lock:
            self.dedicated = self.frames is not None and option == b'v2 display'
            self._announce()
            self.binary = True

    def _announce(self):
        selected = b'v2 display' if self.dedicated else b'v2'
        write_all(self.serial, b'CH1 WIREOK ' + base64.b64encode(selected) + b'\n')

    def emit(self, kind, payload=b''):
        # Exactly one X worker owns the dedicated output. A slow screen must
        # not keep the console lock from the terminal, network and file ACKs.
        if kind in FRAMES and self.dedicated:
            try:
                deadline = time.monotonic() + 4
                write_all(self.frames, header(kind, len(payload)), deadline)
                write_all(self.frames, payload, deadline)
                return
            except OSError:
                self.dedicated = False
                self.close()
                with self.lock:
                    self._announce()
                # Retry the entire patch on the negotiated console. The peer
                # discards any partial frame on the disconnected socket.
        with self.lock:
            if self.binary and kind in RAW_OUTPUT:
                write_all(self.serial, header(kind, len(payload)))
                write_all(self.serial, payload)
            else:
                write_all(self.serial, b'CH1 ' + kind + b' ' + base64.b64encode(payload) + b'\n')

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
        if self.frames is not None:
            os.close(self.frames)
            self.frames = None
