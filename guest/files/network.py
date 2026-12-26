"""Guest-only TUN relay, optional HTTPS proxy and phone-loopback previews."""
import queue
import select
import socket
import struct
import threading

WINDOW = 8
CHUNK = 16384
STREAMS = 96


def exact(sock, n):
    result = bytearray()
    while len(result) < n:
        data = sock.recv(n - len(result))
        if not data:
            raise EOFError
        result.extend(data)
    return bytes(result)


def address_size(family):
    if family not in (1, 4):
        raise ValueError('Expected a numeric TUN endpoint')
    return 4 if family == 1 else 16


class Channel:
    def __init__(self, client=None):
        self.incoming = queue.Queue(WINDOW + 4)
        self.credit = threading.BoundedSemaphore(WINDOW)
        self.client = client
        self.report_close = False


class Network:
    def __init__(self, emit):
        self.emit = emit
        self.channels = {}
        self.serial = 0
        self.lock = threading.Lock()
        self.listeners = []
        self.limit = threading.BoundedSemaphore(STREAMS)
        self.closed = False

    def start(self, public=False):
        if self.listeners or self.closed:
            return
        try:
            for port in ([3128, 1080] if public else [3128]):
                server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                self.listeners.append(server)
                server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                server.bind(('127.0.0.1', port))
                server.listen(64)
                threading.Thread(target=self.serve, args=(server, port == 1080), daemon=True).start()
        except OSError:
            self.close()
            raise

    def serve(self, server, tunnel):
        while not self.closed:
            try:
                client, _ = server.accept()
            except OSError:
                return
            if not self.limit.acquire(blocking=False):
                client.close()
                continue
            with self.lock:
                self.serial = self.serial % 2147483647 + 1
                stream = struct.pack('!I', self.serial)
            threading.Thread(target=self.connect, args=(stream, client, tunnel), daemon=True).start()

    def handle(self, kind, payload):
        if self.closed or len(payload) < 4:
            return
        stream = payload[:4]
        if kind == b'PORTOPEN':
            if len(payload) != 6 or not stream[0] & 128 or stream in self.channels:
                return
            port, = struct.unpack('!H', payload[4:])
            if not port or not self.limit.acquire(blocking=False):
                self.emit(b'NETDONE', stream)
                return
            self.channels[stream] = Channel()
            threading.Thread(target=self.forward, args=(stream, port), daemon=True).start()
            return
        channel = self.channels.get(stream)
        if channel is None:
            return
        try:
            if kind == b'NETACK':
                channel.credit.release()
            else:
                channel.incoming.put_nowait((kind, payload[4:]))
        except (ValueError, queue.Full):
            if kind != b'UDPRX' and channel.client:
                self.interrupt(channel.client)

    def forward(self, stream, port):
        channel = self.channels.get(stream)
        if channel is None:
            self.limit.release()
            return
        channel.report_close = True
        try:
            client = socket.create_connection(('127.0.0.1', port), timeout=8)
            channel.client = client
            self.emit(b'NETOK', stream)
            self.pump(stream, channel)
        except (OSError, queue.Empty):
            pass
        finally:
            self.finish(stream, channel)

    def connect(self, stream, client, tunnel=False):
        channel = Channel(client)
        self.channels[stream] = channel
        try:
            client.settimeout(15)
            if tunnel:
                version, n = exact(client, 2)
                if version != 5 or 0 not in exact(client, n):
                    return
                client.sendall(b'\x05\x00')
                version, command, reserved, family = exact(client, 4)
                if version != 5 or reserved != 0:
                    return
                target = bytes([family]) + exact(client, address_size(family) + 2)
                channel.report_close = True
                if command == 3:
                    self.udp(stream, channel)
                    return
                if command != 1:
                    return
                self.emit(b'TCPOPEN', stream + target)
                ok = channel.incoming.get(timeout=25)[0] == b'NETOK'
                client.sendall(bytes([5, 0 if ok else 4, 0, 1]) + bytes(6))
                if not ok:
                    return
            else:
                header = bytearray()
                while not header.endswith(b'\r\n\r\n'):
                    if len(header) > 8192:
                        return
                    header.extend(exact(client, 1))
                request = bytes(header).split(b'\r\n', 1)[0].split()
                if (len(request) != 3 or request[0] != b'CONNECT' or
                        not request[1].endswith(b':443') or len(request[1]) > 257):
                    client.sendall(b'HTTP/1.1 403 Forbidden\r\n\r\n')
                    return
                channel.report_close = True
                self.emit(b'NETOPEN', stream + request[1][:-4])
                if channel.incoming.get(timeout=25)[0] != b'NETOK':
                    client.sendall(b'HTTP/1.1 502 Bad Gateway\r\n\r\n')
                    return
                client.sendall(b'HTTP/1.1 200 Connection Established\r\n\r\n')
            self.pump(stream, channel)
        except (ValueError, EOFError, OSError, queue.Empty):
            pass
        finally:
            self.finish(stream, channel)

    def pump(self, stream, channel):
        client = channel.client
        client.settimeout(1800)
        threading.Thread(target=self.upload, args=(stream, channel), daemon=True).start()
        incoming_finished = outgoing_finished = False
        while not self.closed:
            kind, data = channel.incoming.get(timeout=1810)
            if kind == b'NETRX':
                client.sendall(data)
                self.emit(b'NETACK', stream)
            elif kind == b'NETFIN':
                client.shutdown(socket.SHUT_WR)
                incoming_finished = True
            elif kind == b'LOCALFIN':
                outgoing_finished = True
            else:
                return
            if outgoing_finished and incoming_finished:
                return

    def upload(self, stream, channel):
        try:
            while self.channels.get(stream) is channel and channel.credit.acquire(timeout=120):
                data = channel.client.recv(CHUNK)
                if not data:
                    self.emit(b'NETFIN', stream)
                    self.handle(b'LOCALFIN', stream)
                    return
                self.emit(b'NETTX', stream + data)
        except OSError:
            pass
        if self.channels.get(stream) is channel:
            self.handle(b'NETDONE', stream)

    def udp(self, stream, channel):
        # Hev sends the original numeric destination in the RFC 1928 envelope.
        client = channel.client
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            udp.bind(('127.0.0.1', 0))
            port = udp.getsockname()[1]
            client.sendall(b'\x05\x00\x00\x01\x7f\x00\x00\x01' + struct.pack('!H', port))
            peer = None
            while not self.closed:
                inputs, _, _ = select.select([client, udp], [], [], 0.025)
                if client in inputs:
                    return
                if udp in inputs:
                    data, source = udp.recvfrom(65535)
                    if source[0] != '127.0.0.1' or (peer and source != peer):
                        continue
                    if len(data) < 10 or data[:3] != bytes(3) or data[3] not in (1, 4):
                        continue
                    if len(data) < 6 + address_size(data[3]):
                        continue
                    peer = source
                    self.emit(b'UDPTX', stream + data[3:])
                while True:
                    try:
                        kind, data = channel.incoming.get_nowait()
                    except queue.Empty:
                        break
                    if kind != b'UDPRX':
                        return
                    if peer:
                        udp.sendto(bytes(3) + data, peer)

    @staticmethod
    def interrupt(client):
        try:
            client.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        client.close()

    def finish(self, stream, channel):
        if self.channels.pop(stream, None) and channel.report_close:
            self.emit(b'NETDONE', stream)
        if channel.client:
            self.interrupt(channel.client)
        self.limit.release()

    def close(self):
        self.closed = True
        for server in self.listeners:
            self.interrupt(server)
        self.listeners.clear()
        for stream, channel in list(self.channels.items()):
            if channel.client:
                self.interrupt(channel.client)
            try:
                channel.incoming.put_nowait((b'NETDONE', b''))
            except queue.Full:
                pass
