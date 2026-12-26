"""Request/reply transport from this guest's Unix socket to the Android UI."""
import os
import queue
import select
import socket
import struct
import threading

LIMIT = 65536


def exact(client, size):
    data = bytearray()
    while len(data) < size:
        block = client.recv(size - len(data))
        if not block:
            raise EOFError
        data.extend(block)
    return bytes(data)


class Agent:
    def __init__(self, emit, path='/run/user/1000/cordi.sock'):
        self.emit = emit
        self.path = path
        self.active = {}
        self.listener = None
        self.slots = threading.BoundedSemaphore(8)
        self.serial = 0

    def start(self):
        server = socket.socket(socket.AF_UNIX)
        server.bind(self.path)
        os.chmod(self.path, 0o600)
        server.listen(8)
        self.listener = server
        threading.Thread(target=self._serve, args=(server,), daemon=True).start()

    def _serve(self, server):
        while self.listener is server:
            try:
                client, _ = server.accept()
            except OSError:
                return
            if not self.slots.acquire(blocking=False):
                client.close()
                continue
            self.serial = self.serial % 2147483647 + 1
            key = struct.pack('!I', self.serial)
            threading.Thread(target=self._call, args=(client, key), daemon=True).start()

    def _call(self, client, key):
        try:
            client.settimeout(10)
            length, = struct.unpack('!I', exact(client, 4))
            if not 1 <= length <= LIMIT:
                return
            request = exact(client, length)
            reply = queue.Queue(1)
            self.active[key] = reply
            self.emit(b'ACALL', key + request)
            while self.listener:
                try:
                    data = reply.get(timeout=1)
                except queue.Empty:
                    if not select.select([client], [], [], 0)[0]:
                        continue
                    break
                client.sendall(struct.pack('!I', len(data)) + data)
                return
            self.emit(b'ACANCEL', key)
        except (OSError, EOFError):
            pass
        finally:
            self.active.pop(key, None)
            client.close()
            self.slots.release()

    def answer(self, data):
        reply = self.active.get(data[:4])
        if reply and not reply.full() and 4 < len(data) <= LIMIT + 4:
            reply.put_nowait(data[4:])

    def close(self):
        server = self.listener
        self.listener = None
        if server:
            server.close()
            try:
                os.unlink(self.path)
            except FileNotFoundError:
                pass
        for key in list(self.active):
            self.answer(key + b'\1Session stopped')
