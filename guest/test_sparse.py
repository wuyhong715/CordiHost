import hashlib
from io import BytesIO
from pathlib import Path
import importlib.util
import struct
import unittest

spec = importlib.util.spec_from_file_location('sparse_disk', Path(__file__).with_name('sparse.py'))
sparse = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sparse)


class SparseTest(unittest.TestCase):
    def test_zero_runs_preserve_data_across_extents(self):
        block = 65536
        hole = bytes(block)
        one = hole[:-1] + b'x'
        two = b'y' + hole[1:]
        for raw in (hole, one, hole+one+two+hole, one+hole+hole+two):
            out = BytesIO()
            spec = sparse.pack_disk(BytesIO(raw), out)
            self.assertEqual(spec['length'], len(raw))
            self.assertEqual(spec['packedLength'], len(out.getvalue()))
            self.assertEqual(spec['sha256'], hashlib.sha256(raw).hexdigest())
            self.assertEqual(spec['packedSha256'], hashlib.sha256(out.getvalue()).hexdigest())
            out.seek(0)
            header = struct.unpack('<IHHHHIIII', out.read(28))
            self.assertEqual(header[:7], (0xed26ff3a, 1, 0, 28, 12, block, len(raw)//block))
            logical = bytearray()
            for _ in range(header[7]):
                kind, flags, count, total = struct.unpack('<HHII', out.read(12))
                self.assertEqual(0, flags)
                if kind == 0xcac3:
                    self.assertEqual(12, total)
                    logical.extend(bytes(count*block))
                else:
                    self.assertEqual(0xcac1, kind)
                    self.assertEqual(12+count*block, total)
                    logical.extend(out.read(count*block))
            self.assertEqual(logical, raw)
            self.assertFalse(out.read())

    def test_requires_a_whole_number_of_blocks(self):
        for bad in (b'', b'broken', bytes(65535)):
            with self.assertRaises(ValueError):
                sparse.pack_disk(BytesIO(bad), BytesIO())
