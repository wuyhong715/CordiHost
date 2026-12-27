"""Write the RAW/DONT_CARE subset of Android sparse image v1.

The guest sees a fresh regular file that is logically byte-for-byte identical
to the tested disk. Android can seek over holes before decompression, hashing
the complete encoded stream instead of multiple GiB of known zeroes.
"""
import gzip
import hashlib
import struct

BLOCK = 65536
HEADER = struct.Struct('<IHHHHIIII')
CHUNK = struct.Struct('<HHII')
RAW, SKIP = 0xcac1, 0xcac3
MEMBER = 512 * 1024


class GzipMembers:
    """One standard gzip stream, independently inflatable in bounded pieces."""
    def __init__(self, output):
        self.output = output
        self.sizes = []
        self.pending = bytearray()

    def write(self, data):
        view = memoryview(data)
        while view:
            n = min(len(view), MEMBER - len(self.pending))
            self.pending.extend(view[:n])
            view = view[n:]
            if len(self.pending) == MEMBER:
                self.flush()
        return len(data)

    def flush(self):
        if self.pending:
            encoded = gzip.compress(self.pending, compresslevel=4, mtime=0)
            if self.output.write(encoded) != len(encoded):
                raise IOError('Incomplete gzip member')
            self.sizes.append(len(encoded))
            self.pending.clear()


def pack_disk(source, target):
    logical = hashlib.sha256()
    packed = hashlib.sha256()
    zero = bytes(BLOCK)
    segments = []
    count = 0
    while chunk := source.read(BLOCK):
        if len(chunk) != BLOCK:
            raise ValueError('Unaligned disk length')
        logical.update(chunk)
        kind = SKIP if chunk == zero else RAW
        if not segments or segments[-1][0] != kind or segments[-1][2] == 32768:
            segments.append([kind, count, 0])
        segments[-1][2] += 1
        count += 1
    if not count:
        raise ValueError('Empty disk')
    length = 0

    def emit(data):
        nonlocal length
        if target.write(data) != len(data):
            raise IOError('Incomplete sparse write')
        packed.update(data)
        length += len(data)

    emit(HEADER.pack(0xed26ff3a, 1, 0, HEADER.size, CHUNK.size, BLOCK, count, len(segments), 0))
    for kind, start, blocks in segments:
        size = blocks * BLOCK if kind == RAW else 0
        emit(CHUNK.pack(kind, 0, blocks, CHUNK.size + size))
        if size:
            source.seek(start * BLOCK)
            while size:
                data = source.read(min(size, 1024 * 1024))
                if not data:
                    raise IOError('Incomplete input disk')
                emit(data)
                size -= len(data)
    return {
        'length': count * BLOCK, 'sha256': logical.hexdigest(),
        'encoding': 'android-sparse-v1', 'packedLength': length, 'packedSha256': packed.hexdigest(),
    }
