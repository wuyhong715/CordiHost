"""Stream files in ~/Share using non-following directory descriptors."""
import errno
import hashlib
import heapq
import json
import os
import secrets
import stat
import unicodedata
import zlib

CHUNK = 64 * 1024
PAGE = 64
RESERVED = '.cordi-incoming-'
DIR_FLAGS = os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY | os.O_CLOEXEC


def expand_block(data):
    """A single bounded zlib stream per request, with no trailing bytes."""
    length = int.from_bytes(data[:4], 'big')
    if not (4096 <= length <= CHUNK and 4 < len(data) <= length * 7 // 8):
        raise ValueError('文件分块长度无效')
    codec = zlib.decompressobj()
    try:
        block = codec.decompress(memoryview(data)[4:], length + 1)
    except zlib.error:
        raise ValueError('文件分块损坏') from None
    if len(block) != length or not codec.eof or codec.unused_data or codec.unconsumed_tail:
        raise ValueError('文件分块不完整或超长')
    return block


def valid(name):
    return (bool(name.strip()) and name not in ('.', '..') and not name.startswith(RESERVED)
            and '/' not in name and '\\' not in name
            and all(unicodedata.category(c) not in ('Cc', 'Cf', 'Cs', 'Zl', 'Zp') for c in name)
            and len(name.encode()) <= 255)


def parts(path):
    if not isinstance(path, str):
        raise ValueError('路径无效')
    names = path.split('/') if path else []
    if len(names) > 64 or not all(map(valid, names)) or len(path.encode()) > 3072:
        raise ValueError('路径无效或过长')
    return names


def desktop_document(root, path, expected):
    """Validate a selection separately from in-progress console transfers."""
    names = parts(path)
    if not names or expected < 0:
        raise ValueError('文件无效，请刷新')
    source = Share(root)
    try:
        source.open(names[:-1])
        info = os.stat(names[-1], dir_fd=source.directory, follow_symlinks=False)
        if not source.allowed(info) or info.st_size != expected:
            raise ValueError('文件已更改，请刷新')
        return os.path.join(os.path.abspath(root), *names)
    except OSError:
        raise ValueError('文件已移动或无法访问，请刷新') from None
    finally:
        source.close()


class Share:
    """Each operation walks below an owned directory, never an agent-supplied host path."""

    def __init__(self, path):
        self.path = path
        self.directory = self.stream = self.temporary = self.name = None
        self.digest = None

    def open(self, names):
        try:
            os.mkdir(self.path, 0o700)
        except FileExistsError:
            pass
        self.directory = os.open(self.path, DIR_FLAGS)
        for name in names:
            child = os.open(name, DIR_FLAGS, dir_fd=self.directory)
            os.close(self.directory)
            self.directory = child
        if os.fstat(self.directory).st_uid != os.getuid():
            raise ValueError('目录归属异常')

    def close(self):
        if self.stream is not None:
            os.close(self.stream)
            self.stream = None
        if self.temporary is not None:
            try:
                os.unlink(self.temporary, dir_fd=self.directory)
            except FileNotFoundError:
                pass
            self.temporary = None
        if self.directory is not None:
            os.close(self.directory)
            self.directory = None
        self.name = self.digest = None

    @staticmethod
    def allowed(st):
        return stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and st.st_uid == os.getuid()

    def entries(self, after):
        with os.scandir(self.directory) as entries:
            for entry in entries:
                if entry.name <= after or not valid(entry.name):
                    continue
                try:
                    info = entry.stat(follow_symlinks=False)
                except OSError:
                    continue
                if self.allowed(info):
                    yield entry.name, info.st_size, info.st_mtime_ns
                elif stat.S_ISDIR(info.st_mode) and info.st_uid == os.getuid():
                    yield entry.name, -1, info.st_mtime_ns

    def handle(self, kind, data):
        if kind == b'FCANCEL':
            self.close()
            return b''
        if kind in (b'FLIST', b'FPAGE', b'FPUT', b'FGET', b'FMKDIR'):
            self.close()
            if kind in (b'FLIST', b'FPAGE'):
                path, after = ('', '') if kind == b'FLIST' else json.loads(data)
                if not isinstance(after, str) or (after and not valid(after)):
                    raise ValueError('分页位置无效')
                self.open(parts(path))
                if kind == b'FLIST':  # 0.1 console
                    batch = heapq.nlargest(32, (x for x in self.entries('') if x[1] >= 0), key=lambda x: x[2])
                else:
                    batch = heapq.nsmallest(PAGE, self.entries(after))
                self.close()
                return json.dumps([[n, size] for n, size, _ in batch], ensure_ascii=False).encode()
            names = parts(data.decode())
            if not names:
                raise ValueError('文件名无效')
            name = names.pop()
            self.open(names)
            if kind == b'FMKDIR':
                os.mkdir(name, mode=0o700, dir_fd=self.directory)
                self.close()
                return b''
            if kind == b'FPUT':
                try:
                    os.stat(name, dir_fd=self.directory, follow_symlinks=False)
                except FileNotFoundError:
                    pass
                else:
                    raise FileExistsError
                temporary = RESERVED + secrets.token_hex(12)
                self.stream = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL |
                                      os.O_NOFOLLOW, 0o600, dir_fd=self.directory)
                self.temporary = temporary
            else:
                self.stream = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                                      dir_fd=self.directory)
                if not self.allowed(os.fstat(self.stream)):
                    raise ValueError('仅支持本人拥有的普通文件')
            self.name = name
            self.digest = hashlib.sha256()
        elif self.stream is None:
            raise ValueError('文件会话已结束')
        elif kind in (b'FNEXT', b'FREAD') and not self.temporary:
            chunk = os.read(self.stream, CHUNK if kind == b'FREAD' else 4092)
            self.digest.update(chunk)
            if not chunk and kind == b'FNEXT':
                self.close()
            return chunk
        elif kind == b'FHASH' and not self.temporary:
            if os.read(self.stream, 1):
                raise ValueError('文件已更改，请刷新')
            digest = self.digest.digest()
            self.close()
            return digest
        elif kind in (b'FWRITE', b'FZWRITE') and self.temporary and 0 < len(data) <= CHUNK:
            if kind == b'FZWRITE':
                data = expand_block(data)
            self.digest.update(data)
            view = memoryview(data)
            while view:
                n = os.write(self.stream, view)
                if n <= 0:
                    raise OSError('short write')
                view = view[n:]
        elif kind == b'FSAVE' and self.temporary:
            if data and self.digest.digest() != data:
                raise ValueError('传输校验失败')
            os.fsync(self.stream)
            os.link(self.temporary, self.name, src_dir_fd=self.directory,
                    dst_dir_fd=self.directory, follow_symlinks=False)
            self.close()
        else:
            raise ValueError('文件请求无效')
        return b''

    def receive(self, kind, payload, emit):
        if not 4 <= len(payload) <= CHUNK + 4:
            return
        request = payload[:4]
        try:
            result = self.handle(kind, payload[4:])
        except (ValueError, TypeError, OSError) as error:
            self.close()
            if isinstance(error, FileExistsError):
                description = '存在同名文件，请先重命名'
            elif isinstance(error, OSError) and error.errno == errno.ENOSPC:
                description = 'Debian 磁盘空间不足'
            elif isinstance(error, (OSError, TypeError)):
                description = '无法访问共享目录或文件'
            else:
                description = str(error)
            emit(b'FERR', request + description.encode()[:256])
        else:
            emit(b'FOK', request + result)
