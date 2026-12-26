"""Independent login PTYs on the shared guest console.

The initial PTY uses IN / SIZE / OUT for compatibility. Additional shells use
a four-byte network-order ID before the same payload. No ID is recycled.
"""

import fcntl
import os
import signal
import struct
import subprocess
import termios
import time

MAX_TABS = 8
MAX_PENDING = 256 * 1024
FIRST = struct.pack('!I', 1)
COMMANDS = (b'IN', b'SIZE', b'TABOPEN', b'TABCLOSE', b'TABIN', b'TABSIZE')


class Shell:
    def __init__(self):
        self.pending = bytearray()
        self.master, slave = os.openpty()
        try:
            os.set_blocking(self.master, False)
            self.resize(80, 24)
            # The bridge also runs the desktop, agent and network threads.
            # Never run Python between fork and exec in a multithreaded process.
            self.process = subprocess.Popen(
                ['/usr/bin/setsid', '--ctty', '/bin/bash', '-i'],
                stdin=slave, stdout=slave, stderr=slave, close_fds=True,
            )
        except Exception:
            os.close(self.master)
            raise
        finally:
            os.close(slave)

    def resize(self, cols, rows):
        if 1 <= cols <= 512 and 1 <= rows <= 256:
            fcntl.ioctl(self.master, termios.TIOCSWINSZ, struct.pack('HHHH', rows, cols, 0, 0))


class Terminals:
    def __init__(self, emit):
        self.emit = emit
        self.shells = {FIRST: Shell()}
        self.highest = 1
        self.retired = {}

    def readers(self):
        return [shell.master for shell in self.shells.values()]

    def writers(self):
        return [shell.master for shell in self.shells.values() if shell.pending]

    def _end(self, key, notify=True):
        shell = self.shells.pop(key, None)
        if not shell:
            return
        # hangup is scoped to this PTY's controlling session.
        os.close(shell.master)
        process = shell.process
        if process.poll() is None:
            process.send_signal(signal.SIGHUP)
            self.retired[process] = time.monotonic() + 1
        if notify:
            self.emit(b'TABEND', key)

    def pump(self, readable, writable):
        # One chunk per ready PTY keeps the desktop, network and other
        # terminals responsive even if a foreground program floods its PTY.
        for key, shell in list(self.shells.items()):
            fd = shell.master
            try:
                if fd in readable:
                    data = os.read(fd, 4096)
                    if not data:
                        self._end(key)
                        continue
                    if key == FIRST:
                        self.emit(b'OUT', data)
                    else:
                        self.emit(b'TABOUT', key + data)
                elif shell.process.poll() is not None:
                    # A background process may have inherited the slave fd.
                    self._end(key)
                    continue
                if fd in writable and shell.pending:
                    count = os.write(fd, shell.pending)
                    del shell.pending[:count]
            except BlockingIOError:
                continue
            except OSError:
                # Linux normally reports EIO when the slave closes.
                self._end(key)
        for process, deadline in list(self.retired.items()):
            if process.poll() is not None:
                del self.retired[process]
            elif time.monotonic() >= deadline:
                process.kill()

    def handle(self, kind, payload):
        if kind not in COMMANDS:
            return False
        if kind in (b'IN', b'SIZE'):
            key = FIRST
        elif len(payload) < 4:
            return True
        else:
            key, payload = payload[:4], payload[4:]
        if kind == b'TABOPEN':
            number, = struct.unpack('!I', key)
            if (payload or not self.highest < number <= 0x7fffffff or
                    len(self.shells) >= MAX_TABS or len(self.retired) >= MAX_TABS):
                self.emit(b'TABFAIL', key)
                return True
            self.highest = number
            try:
                self.shells[key] = Shell()
            except OSError:
                self.emit(b'TABFAIL', key)
            else:
                self.emit(b'TABOK', key)
            return True

        shell = self.shells.get(key)
        if kind == b'TABCLOSE' and not payload:
            self._end(key)
        elif shell and kind in (b'IN', b'TABIN'):
            if len(payload) > 4096 or len(shell.pending) + len(payload) > MAX_PENDING:
                self.emit(b'TABWARN', key)
            else:
                shell.pending.extend(payload)
        elif shell and kind in (b'SIZE', b'TABSIZE') and len(payload) <= 16:
            try:
                cols, rows = map(int, payload.split())
                shell.resize(cols, rows)
            except ValueError:
                pass
            except OSError:
                self._end(key)
        return True

    def close(self):
        for key in list(self.shells):
            self._end(key, notify=False)
        for process in self.retired:
            if process.poll() is None:
                process.kill()
            process.wait()
        self.retired.clear()
