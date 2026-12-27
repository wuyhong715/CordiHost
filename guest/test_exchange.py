import hashlib
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
import zlib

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

    def test_desktop_document_checks_selection_without_touching_transfer(self):
        self.send('FMKDIR', '照片'.encode())
        name = "照片/-旅行 手记'.txt"
        (self.path / name).write_bytes(b'hello')
        (self.path / 'alias').symlink_to('照片')
        (self.path / 'copy').symlink_to(name)
        self.send('FGET', name.encode())
        self.assertEqual(exchange.desktop_document(self.path, name, 5), str(self.path / name))
        for source, size in [(name, 4), ('照片', 0), ('copy', 5), ('', 0), ('missing', 0),
                             (name.replace('照片', 'alias'), 5), ('../outside', 5)]:
            with self.assertRaises(ValueError):
                exchange.desktop_document(self.path, source, size)
        os.link(self.path / name, self.path / 'hardlink')
        with self.assertRaises(ValueError):
            exchange.desktop_document(self.path, name, 5)
        self.assertEqual(self.send('FREAD'), b'hello')

    def test_invalid_names_and_non_regular_files(self):
        for name in [b'', b'.', b'..', b'/file', b'a/b', b'\\', b'\x00', b'\n', b'\xff', b'y' * 256]:
            self.send('FPUT', name, error=True)
        (self.path / 'link').symlink_to(self.path)
        os.mkfifo(self.path / 'pipe')
        for name in [b'link', b'pipe']:
            self.send('FGET', name, error=True)
        self.assertEqual(json.loads(self.send('FLIST')), [])

    def test_integrity_failure_drops_partial_file(self):
        self.send('FPUT', b'large')
        self.send('FWRITE', b'12345')
        self.send('FSAVE', bytes(32), error=True)
        self.assertFalse(list(self.path.iterdir()))

    def test_independent_compressed_blocks_and_raw_writes_share_one_digest(self):
        blocks = [bytes(range(256)) * 256, b'raw', bytes([15, 16]) * 2048]
        self.send('FPUT', b'code.txt')
        for index, block in enumerate(blocks):
            if index == 1:
                self.send('FWRITE', block)
            else:
                self.send('FZWRITE', len(block).to_bytes(4, 'big') + zlib.compress(block, 1))
        self.send('FSAVE', hashlib.sha256(b''.join(blocks)).digest())
        self.assertEqual((self.path / 'code.txt').read_bytes(), b''.join(blocks))

    def test_bad_compressed_block_aborts_the_entire_transaction(self):
        body = b'z' * exchange.CHUNK
        good = zlib.compress(body)
        length = len(body).to_bytes(4, 'big')
        for bad in (b'', length, length + good[:-1], length + good + b'!', length + good * 2,
                    length + good[:-1] + bytes([good[-1] ^ 1]), length + zlib.compress(body * 10),
                    length + zlib.compress(body[:-1]), (4095).to_bytes(4, 'big') + good,
                    (exchange.CHUNK + 1).to_bytes(4, 'big') + good, bytes([255]) * 8,
                    (4096).to_bytes(4, 'big') + os.urandom(4096)):
            self.send('FPUT', b'pending')
            self.send('FWRITE', b'partial')
            self.send('FZWRITE', bad, error=True)
            self.assertFalse(list(self.path.iterdir()))
            self.send('FSAVE', error=True)

    def test_stream_over_32_mib_and_verify_digest(self):
        block = bytes(range(256)) * 256
        self.send('FPUT', b'project.tar')
        sha = hashlib.sha256()
        for _ in range(513):
            sha.update(block)
            self.send('FWRITE', block)
        self.send('FSAVE', sha.digest())
        self.send('FGET', b'project.tar')
        for _ in range(513):
            self.assertEqual(self.send('FREAD'), block)
        self.assertEqual(self.send('FHASH'), sha.digest())

    def test_traverse_by_directory_descriptors_and_paginate(self):
        self.send('FMKDIR', '代码'.encode())
        self.send('FMKDIR', '代码/src'.encode())
        (self.path / '代码' / 'link').symlink_to(self.path.parent)
        for path in ['/代码', '代码/../hello', '代码/link/hello', '代码//x', '代码/./x']:
            self.send('FPUT', path.encode(), error=True)
        for i in range(81):
            (self.path / '代码' / f'a{i:02}').touch()
        def page(after):
            return json.loads(self.send('FPAGE', json.dumps(['代码', after]).encode()))
        first = page('')
        self.assertEqual(len(first), 64)
        second = page(first[-1][0])
        self.assertEqual(len(second), 18)
        self.assertEqual(second[-1], ['src', -1])
        self.assertNotIn('link', [x[0] for x in first + second])
        self.send('FPAGE', b'[17, ""]', error=True)


if __name__ == '__main__':
    unittest.main()
