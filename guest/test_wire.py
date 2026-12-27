import base64
import importlib.util
from pathlib import Path
import socket
import threading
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

    def test_optional_file_replies_require_explicit_opt_in(self):
        rx, tx = socket.socketpair()
        self.console.replies = tx.detach()
        with rx:
            self.console.negotiate(b'v2 display')
            self.assertEqual(self.reader.recv(64), b'CH1 WIREOK djI=\n')
            self.console.emit(b'FOK', b'abcd')
            self.assertEqual(self.reader.recv(64), b'CH2 FOK 4\nabcd')
            self.assertFalse(self.console.file_port)
        with self.assertRaises(ValueError):
            wire.output_port(b'other')

    def test_backpressure_on_file_replies_does_not_block_the_display(self):
        rx, tx = socket.socketpair()
        screen, frames = socket.socketpair()
        tx.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 4096)
        tx.setblocking(False)
        self.console.replies = tx.detach()
        self.console.frames = frames.detach()
        with rx, screen:
            rx.settimeout(3)
            screen.settimeout(3)
            self.console.negotiate(b'v2 display files')
            self.assertEqual(self.reader.recv(64), b'CH1 WIREOK ' + base64.b64encode(b'v2 display files') + b'\n')
            block = b'1234' + bytes(range(256)) * 256
            expected = wire.header(b'FOK', len(block)) + block
            worker = threading.Thread(target=self.console.emit, args=(b'FOK', block))
            worker.start()
            prefix = rx.recv(5)
            self.assertTrue(worker.is_alive())
            self.console.emit(b'PATCH', b'pixels')
            self.assertEqual(screen.recv(64), b'CH2 PATCH 6\npixels')
            self.console.emit(b'OUT', b'terminal')
            self.assertEqual(self.reader.recv(64), b'CH2 OUT 8\nterminal')
            while len(prefix) < len(expected):
                chunk = rx.recv(4096)
                self.assertTrue(chunk)
                prefix += chunk
            worker.join(3)
            self.assertFalse(worker.is_alive())
            self.assertEqual(prefix, expected)
        self.console.emit(b'FOK', b'1234' + bytes(65536))
        reply = self.reader.recv(512).splitlines()
        self.assertEqual(reply[0], b'CH1 WIREOK ' + base64.b64encode(b'v2 display'))
        self.assertTrue(reply[1].startswith(b'CH1 FERR '))
        self.assertTrue(base64.b64decode(reply[1].split()[2]).startswith(b'1234'))
        self.assertFalse(self.console.file_port)
        self.assertTrue(self.console.dedicated)

    def test_display_failure_does_not_interrupt_file_acknowledgements(self):
        rx, tx = socket.socketpair()
        screen, frames = socket.socketpair()
        self.console.frames = frames.detach()
        self.console.replies = tx.detach()
        screen.close()
        with rx:
            rx.settimeout(2)
            self.console.negotiate(b'v2 display files')
            self.reader.recv(64)
            self.console.emit(b'JPEG', b'img')
            self.assertEqual(self.reader.recv(64),
                             b'CH1 WIREOK ' + base64.b64encode(b'v2 files') + b'\nCH2 JPEG 3\nimg')
            self.console.emit(b'FOK', b'1234')
            self.assertEqual(rx.recv(64), b'CH2 FOK 4\n1234')
            self.assertTrue(self.console.file_port)
        self.console.emit(b'FOK', b'1234')
        self.assertEqual(self.reader.recv(64), b'CH1 WIREOK djI=\nCH2 FOK 4\n1234')

    def test_invalid_headers_are_rejected_before_processing_body(self):
        for bad in (b'CH2 FWRITE -1\n', b'CH2 FWRITE 87425\n', b'CH2 FWRITE 65569\n' + b'x'*65569,
                    b'CH2 FWRITE 1\n\x0f', b'CH2 NETRX 1\n\x10', b'CH2 NETRX 2\n\x10q', b'CH2 FWRITE 0x10\n',
                    b'CH2 STOP 1\n', b'CH2 NETRX 12x\n', b'Z' * (wire.MAX_LINE + 1)):
            console = wire.Console(self.writer.fileno())
            console.negotiate(b'v2')
            with self.assertRaises(ValueError):
                list(console.receive(bad))
