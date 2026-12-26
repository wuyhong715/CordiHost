"""Exercise the guest side without a listener or external connections."""
import importlib.util
from pathlib import Path
import queue
import socket
import struct
import threading
import unittest

spec = importlib.util.spec_from_file_location("cordi_network", Path(__file__).parent / "files/network.py")
bridge = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bridge)


class GuestProxyTest(unittest.TestCase):
    def setUp(self):
        self.events = queue.Queue()
        self.net = bridge.Network(lambda tag, body: self.events.put((tag, body)))
        self.client, server = socket.socketpair()
        self.client.settimeout(2)
        self.key = b'\0\0\0\1'
        self.net.limit.acquire()
        self.worker = threading.Thread(target=self.net.connect, args=(self.key, server), daemon=True)
        self.worker.start()

    def tearDown(self):
        self.client.close()
        self.net.close()
        self.worker.join(2)
        self.assertFalse(self.worker.is_alive())

    def test_control_and_data(self):
        self.assertFalse(self.net.listeners)
        self.client.sendall(b'CONNECT deb.debian.org:443 HTTP/1.1\r\n\r\n')
        self.assertEqual(self.events.get(timeout=2), (b'NETOPEN', self.key + b'deb.debian.org'))
        self.net.handle(b'NETOK', self.key)
        self.assertIn(b'200 Connection Established', self.client.recv(512))
        self.client.sendall(b'ab' * 12500)
        actual = bytearray()
        while len(actual) < 25000:
            tag, data = self.events.get(timeout=2)
            self.assertEqual(tag, b'NETTX')
            self.assertEqual(data[:4], self.key)
            self.assertLessEqual(len(data), bridge.CHUNK + 4)
            actual.extend(data[4:])
            self.net.handle(b'NETACK', self.key)
        self.assertEqual(actual, b'ab' * 12500)
        self.net.handle(b'NETRX', self.key + b'hello')
        self.assertEqual(self.client.recv(1024), b'hello')
        self.assertEqual(self.events.get(timeout=2), (b'NETACK', self.key))
        self.net.handle(b'NETDONE', self.key)
        self.assertEqual(self.events.get(timeout=2), (b'NETDONE', self.key))
        self.assertEqual(self.client.recv(1), b'')

    def test_other_port_refused_before_host_request(self):
        self.client.sendall(b'CONNECT deb.debian.org:80 HTTP/1.1\r\n\r\n')
        self.assertIn(b'403 Forbidden', self.client.recv(512))
        self.assertTrue(self.events.empty())


class TunnelTest(unittest.TestCase):
    def setUp(self):
        self.events = queue.Queue()
        self.net = bridge.Network(lambda tag, body: self.events.put((tag, body)))
        self.addCleanup(self.net.close)
        self.client, server = socket.socketpair()
        self.addCleanup(self.client.close)
        self.client.settimeout(3)
        self.key = struct.pack('!I', 10)
        self.net.limit.acquire()
        self.worker = threading.Thread(target=self.net.connect, args=(self.key, server, True), daemon=True)
        self.worker.start()
        self.client.sendall(bytes([5, 1, 0]))
        self.assertEqual(bridge.exact(self.client, 2), bytes([5, 0]))

    def test_tcp_to_numeric_endpoint_preserves_half_close(self):
        addr = bytes([1, 1, 1, 1, 1, 1, 187])
        self.client.sendall(bytes([5, 1, 0]) + addr)
        self.assertEqual(self.events.get(timeout=2), (b'TCPOPEN', self.key + addr))
        self.net.handle(b'NETOK', self.key)
        self.assertEqual(bridge.exact(self.client, 10)[:2], bytes([5, 0]))
        self.client.sendall(b'query')
        self.client.shutdown(socket.SHUT_WR)
        self.assertEqual(self.events.get(timeout=2), (b'NETTX', self.key + b'query'))
        self.assertEqual(self.events.get(timeout=2), (b'NETFIN', self.key))
        self.net.handle(b'NETRX', self.key + b'response')
        self.net.handle(b'NETFIN', self.key)
        self.assertEqual(bridge.exact(self.client, 8), b'response')
        self.worker.join(3)
        self.assertFalse(self.worker.is_alive())

    def test_datagram_address_and_reply(self):
        self.client.sendall(bytes([5, 3, 0, 1]) + bytes(6))
        reply = bridge.exact(self.client, 10)
        self.assertEqual(reply[:8], bytes([5, 0, 0, 1, 127, 0, 0, 1]))
        port, = struct.unpack('!H', reply[-2:])
        packet = bytes([1, 198, 18, 0, 2, 0, 53]) + b'question'
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            udp.settimeout(3)
            udp.sendto(bytes(3) + packet, ('127.0.0.1', port))
            self.assertEqual(self.events.get(timeout=3), (b'UDPTX', self.key + packet))
            self.net.handle(b'UDPRX', self.key + packet)
            self.assertEqual(udp.recv(1024), bytes(3) + packet)
        self.client.close()
        self.worker.join(2)
        self.assertFalse(self.worker.is_alive())

    def test_forward_is_limited_to_guest_loopback(self):
        stream = struct.pack('!I', 2**31 + 9)
        with socket.socket() as server:
            server.bind(('127.0.0.1', 0))
            server.listen(1)
            server.settimeout(2)
            self.net.handle(b'PORTOPEN', stream + struct.pack('!H', server.getsockname()[1]))
            accepted, peer = server.accept()
            with accepted:
                self.assertEqual(peer[0], '127.0.0.1')
                self.assertEqual(self.events.get(timeout=2), (b'NETOK', stream))
                self.net.handle(b'NETRX', stream + b'GET')
                accepted.settimeout(3)
                self.assertEqual(bridge.exact(accepted, 3), b'GET')
                self.assertEqual(self.events.get(timeout=2), (b'NETACK', stream))
                accepted.sendall(b'200')
                self.assertEqual(self.events.get(timeout=2), (b'NETTX', stream + b'200'))
                self.net.handle(b'NETDONE', stream)


if __name__ == '__main__':
    unittest.main()
