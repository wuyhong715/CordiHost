import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from files import exchange


class TransferTest(unittest.TestCase):
    def setUp(self):
        self.temp = TemporaryDirectory()
        self.path = Path(self.temp.name) / 'Share'
        self.share = exchange.Share(self.path)
        self.addCleanup(self.temp.cleanup)
        self.addCleanup(self.share.close)
        self.key = bytes(range(4))

    def send(self, kind, payload=b'', *, error=False):
        replies = []
        self.share.receive(kind.encode(), self.key + payload, lambda k, b: replies.append((k, b)))
        [(reply, result)] = replies
        self.assertEqual(reply, b'FERR' if error else b'FOK', result)
        self.assertEqual(result[:4], self.key)
        return result[4:]

    def test_binary_and_utf8(self):
        name = '工程 1.tar'.encode()
        self.send('FPUT', name)
        part = bytes(range(256)) * 15
        self.send('FWRITE', part)
        self.send('FWRITE', part)
        self.send('FSAVE')
        self.assertEqual(json.loads(self.send('FLIST')), [[name.decode(), 2 * len(part)]])
        self.send('FGET', name)
        self.assertEqual(self.send('FNEXT') + self.send('FNEXT'), part + part)
        self.assertEqual(self.send('FNEXT'), b'')

    def test_atomic_commit_and_cancel(self):
        self.send('FPUT', b'pending')
        self.send('FWRITE', b'partial')
        self.assertFalse((self.path / 'pending').exists())
        self.send('FCANCEL')
        self.assertFalse(list(self.path.iterdir()))
        self.send('FPUT', b'pending')
        (self.path / 'pending').write_bytes(b'original')
        self.send('FSAVE', error=True)
        self.send('FPUT', b'pending', error=True)
        self.assertEqual((self.path / 'pending').read_bytes(), b'original')

    def test_invalid_names_and_non_regular_files(self):
        for name in [b'', b'.', b'..', b'/file', b'a/b', b'\\', b'\x00', b'\n', b'\xff', b'y' * 161]:
            self.send('FPUT', name, error=True)
        (self.path / 'link').symlink_to(self.path)
        os.mkfifo(self.path / 'pipe')
        for name in [b'link', b'pipe']:
            self.send('FGET', name, error=True)
        self.assertEqual(json.loads(self.send('FLIST')), [])

    def test_limit_drops_partial_file(self):
        with patch.object(exchange, 'MAX_BYTES', 4):
            self.send('FPUT', b'large')
            self.send('FWRITE', b'12345', error=True)
            self.assertFalse(list(self.path.iterdir()))


if __name__ == '__main__':
    unittest.main()
