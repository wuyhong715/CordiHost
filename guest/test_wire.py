import base64
import importlib.util
from pathlib import Path
import socket
import unittest


spec = importlib.util.spec_from_file_location('wire', Path(__file__).parent/'files/wire.py')
wire = importlib.util.module_from_spec(spec)
spec.loader.exec_module(wire)


class TransportTest(unittest.TestCase):
    def setUp(self):
        self.reader, self.writer = socket.socketpair()
        self.reader.settimeout(2)
        self.addCleanup(self.reader.close)
        self.addCleanup(self.writer.close)
        self.console = wire.Console(self.writer.fileno())
        self.addCleanup(self.console.close)

    def test_legacy_until_opt_in(self):
        body = b'\x00\nCH1 BYE \n' + bytes(range(256))
        self.console.negotiate(b'v3')
        self.console.emit(b'PATCH', body)
        packet = b'CH1 PATCH ' + base64.b64encode(body) + b'\n'
        self.assertEqual(self.reader.recv(512), packet)
        self.console.negotiate(b'v2 display')
        self.assertEqual(self.reader.recv(64), b'CH1 WIREOK djI=\n')
        self.console.emit(b'PATCH', body)
        self.assertEqual(self.reader.recv(512), wire.header(b'PATCH', len(body)) + body)
        self.console.emit(b'BYE')
        self.assertEqual(self.reader.recv(64), b'CH1 BYE \n')

    def test_arbitrary_fragmentation_and_pipelined_data(self):
        body = bytes(range(256)) * 256 + b'\x00\x01\n\r'
        quoted = body.replace(b'\x10', b'\x10P').replace(b'\x0f', b'\x10O')
        self.assertNotIn(b'\x0f', quoted)
        data = (b'noise\nCH1 WIRE djI=\n' + wire.header(b'FWRITE', len(quoted)) + quoted +
                b'CH1 X a2V5IEE=\nCH2 NETRX 0\nCH2 NETRX 6\n\n\n\x00\xff\r\nCH1 STOP \n')
        for block in (1, 7, 4095, 32768, len(data)):
            console = wire.Console(self.writer.fileno())
            packets = []
            for pos in range(0, len(data), block):
                for kind, payload in console.receive(data[pos:pos+block]):
                    if kind == b'WIRE':
                        console.negotiate(payload)
                    else:
                        packets.append((kind, payload))
            self.assertEqual(packets, [(b'FWRITE', body), (b'X', b'key A'), (b'NETRX', b''),
                                       (b'NETRX', b'\n\n\x00\xff\r\n'), (b'STOP', b'')])
            self.assertEqual(console.buffer, b'')

    def test_display_error_returns_complete_patch_on_console(self):
        rx, tx = socket.socketpair()
        with rx:
            self.console.frames = tx.detach()
            self.console.negotiate(b'v2 display')
            self.assertEqual(self.reader.recv(64), b'CH1 WIREOK djIgZGlzcGxheQ==\n')
            self.console.emit(b'JPEG', b'pixels')
            self.assertEqual(rx.recv(64), b'CH2 JPEG 6\npixels')
            self.console.emit(b'OUT', b'shell')
            self.assertEqual(self.reader.recv(64), b'CH2 OUT 5\nshell')
        self.console.emit(b'PATCH', b'image')
        self.assertEqual(self.reader.recv(64), b'CH1 WIREOK djI=\nCH2 PATCH 5\nimage')
        self.assertIsNone(self.console.frames)
        self.assertFalse(self.console.dedicated)

    def test_invalid_headers_are_rejected_before_processing_body(self):
        for bad in (b'CH2 FWRITE -1\n', b'CH2 FWRITE 87425\n', b'CH2 FWRITE 65569\n' + b'x'*65569,
                    b'CH2 FWRITE 1\n\x0f', b'CH2 NETRX 1\n\x10', b'CH2 NETRX 2\n\x10q', b'CH2 FWRITE 0x10\n',
                    b'CH2 STOP 1\n', b'CH2 NETRX 12x\n', b'Z' * (wire.MAX_LINE + 1)):
            console = wire.Console(self.writer.fileno())
            console.negotiate(b'v2')
            with self.assertRaises(ValueError):
                list(console.receive(bad))
