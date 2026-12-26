from pathlib import Path
import os
import socket
import stat
import struct
import tempfile
import unittest
import queue

from files import agent


class AgentChannelTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.path = str(Path(temp.name) / 'session.sock')
        self.events = queue.Queue()
        self.server = agent.Agent(lambda k, b: self.events.put((k, b)), self.path)
        self.server.start()
        self.addCleanup(self.server.close)

    def connect(self):
        client = socket.socket(socket.AF_UNIX)
        self.addCleanup(client.close)
        client.settimeout(3)
        client.connect(self.path)
        return client

    def test_framed_call_and_isolated_replies(self):
        self.assertEqual(stat.S_IMODE(os.stat(self.path).st_mode), 0o600)
        clients = [self.connect(), self.connect()]
        calls = []
        for c, data in zip(clients, [b'Cpull\0docs/src', b'J{"jsonrpc":"2.0","id":1}']):
            for b in struct.pack('!I', len(data)) + data:
                c.sendall(bytes([b]))
            tag, body = self.events.get(timeout=3)
            self.assertEqual((tag, body[4:]), (b'ACALL', data))
            calls.append(body[:4])
        self.assertNotEqual(calls[0], calls[1])
        for i in (1, 0):
            self.server.answer(calls[i] + b'\0' + bytes([i]))
            self.assertEqual(agent.exact(clients[i], 6), struct.pack('!I', 2) + b'\0' + bytes([i]))

    def test_invalid_length_and_cancellation(self):
        c = self.connect()
        c.sendall(struct.pack('!I', agent.LIMIT + 1))
        self.assertEqual(c.recv(4), b'')
        self.assertTrue(self.events.empty())
        c = self.connect()
        c.sendall(struct.pack('!I', 2) + b'Cx')
        tag, body = self.events.get(timeout=2)
        self.assertEqual(tag, b'ACALL')
        c.close()
        self.assertEqual(self.events.get(timeout=3), (b'ACANCEL', body[:4]))
