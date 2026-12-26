"""Exercise the guest side without a listener or external connections."""
import importlib.util
from pathlib import Path
import queue
import socket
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
        self.assertIsNone(self.net.listener)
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
            self.assertLessEqual(len(data), 4096)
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


if __name__ == '__main__':
    unittest.main()
