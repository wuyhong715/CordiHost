"""Optional, guest-loopback HTTPS proxy. TLS stays between the app and its server."""
import queue
import socket
import struct
import threading

WINDOW = 4
CHUNK = 4092


class Channel:
    def __init__(self):
        self.incoming = queue.Queue(WINDOW + 2)
        self.credit = threading.BoundedSemaphore(WINDOW)


class Network:
    def __init__(self, emit):
        self.emit = emit
        self.channels = {}
        self.serial = 0
        self.listener = None
        self.limit = threading.BoundedSemaphore(8)

    def start(self):
        if self.listener:
            return
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(('127.0.0.1', 3128))
        server.listen(8)
        self.listener = server
        threading.Thread(target=self.serve, args=(server,), daemon=True).start()

    def serve(self, server):
        while self.listener is server:
            try:
                client, _ = server.accept()
            except OSError:
                return
            if not self.limit.acquire(blocking=False):
                client.close()
                continue
            self.serial = self.serial % 2147483647 + 1
            stream = struct.pack('!I', self.serial)
            threading.Thread(target=self.connect, args=(stream, client), daemon=True).start()

    def handle(self, kind, payload):
        channel = self.channels.get(payload[:4])
        if channel is None:
            return
        if kind == b'NETACK':
            channel.credit.release()
        else:
            channel.incoming.put_nowait((kind, payload[4:]))

    def connect(self, stream, client):
        channel = Channel()
        try:
            client.settimeout(12)
            header = bytearray()
            while not header.endswith(b'\r\n\r\n'):
                data = client.recv(1)
                if not data or len(header) > 8192:
                    return
                header.extend(data)
            request = bytes(header).split(b'\r\n', 1)[0].split()
            if (len(request) != 3 or request[0] != b'CONNECT' or
                    not request[1].endswith(b':443') or len(request[1]) > 257):
                client.sendall(b'HTTP/1.1 403 Forbidden\r\n\r\n')
                return
            self.channels[stream] = channel
            self.emit(b'NETOPEN', stream + request[1][:-4])
            if channel.incoming.get(timeout=20)[0] != b'NETOK':
                client.sendall(b'HTTP/1.1 502 Bad Gateway\r\n\r\n')
                return
            client.sendall(b'HTTP/1.1 200 Connection Established\r\n\r\n')
            client.settimeout(120)
            threading.Thread(target=self.upload, args=(stream, client, channel), daemon=True).start()
            while True:
                kind, data = channel.incoming.get(timeout=130)
                if kind != b'NETRX':
                    return
                client.sendall(data)
                self.emit(b'NETACK', stream)
        except (OSError, queue.Empty):
            pass
        finally:
            if self.channels.pop(stream, None):
                self.emit(b'NETDONE', stream)
            try:
                client.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            client.close()
            self.limit.release()

    def upload(self, stream, client, channel):
        try:
            while self.channels.get(stream) is channel and channel.credit.acquire(timeout=60):
                data = client.recv(CHUNK)
                if not data:
                    return
                self.emit(b'NETTX', stream + data)
        except OSError:
            pass
        finally:
            if self.channels.get(stream) is channel:
                channel.incoming.put_nowait((b'NETDONE', b''))

    def close(self):
        listener = self.listener
        self.listener = None
        if listener:
            listener.close()
        for channel in list(self.channels.values()):
            try:
                channel.incoming.put_nowait((b'NETDONE', b''))
            except queue.Full:
                pass
