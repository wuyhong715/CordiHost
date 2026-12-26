"""Single-file transfers initiated by the Android picker, under the guest UID."""
import heapq
import json
import os
import secrets
import stat
import unicodedata

CHUNK = 4092
MAX_BYTES = 32 * 1024 * 1024
MAX_ITEMS = 32
RESERVED = '.cordi-incoming-'


def valid(name):
    return (bool(name.strip()) and name not in ('.', '..') and not name.startswith(RESERVED)
            and '/' not in name and '\\' not in name
            and all(unicodedata.category(c) not in ('Cc', 'Cf', 'Cs', 'Zl', 'Zp') for c in name)
            and len(name.encode()) <= 160)


class Share:
    """All path operations are relative to one open, non-symlink directory."""

    def __init__(self, path):
        self.path = path
        self.directory = self.stream = self.temporary = self.name = None
        self.total = 0

    def open(self):
        if self.directory is None:
            try:
                os.mkdir(self.path, 0o700)
            except FileExistsError:
                pass
            self.directory = os.open(self.path, os.O_DIRECTORY | os.O_NOFOLLOW | os.O_RDONLY)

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
        self.name = None
        self.total = 0

    @staticmethod
    def allowed(st):
        return (stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and
                st.st_uid == os.getuid() and st.st_size <= MAX_BYTES)

    def entries(self):
        with os.scandir(self.directory) as entries:
            for entry in entries:
                if not valid(entry.name):
                    continue
                try:
                    info = entry.stat(follow_symlinks=False)
                except OSError:
                    continue
                if self.allowed(info):
                    yield info.st_mtime_ns, entry.name, info.st_size

    def handle(self, kind, data):
        if kind == b'FCANCEL':
            self.close()
            return b''
        if kind in (b'FLIST', b'FPUT', b'FGET'):
            self.close()
            self.open()
            if kind == b'FLIST':
                recent = heapq.nlargest(MAX_ITEMS, self.entries())
                self.close()
                return json.dumps([[n, size] for _, n, size in recent], ensure_ascii=False).encode()
            name = data.decode()
            if not valid(name):
                raise ValueError('文件名无效')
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
                    raise ValueError('仅支持不超过 32 MiB 的普通文件')
            self.name = name
        elif self.stream is None:
            raise ValueError('文件会话已结束')
        elif kind == b'FNEXT' and not self.temporary:
            chunk = os.read(self.stream, CHUNK)
            self.total += len(chunk)
            if self.total > MAX_BYTES:
                raise ValueError('文件超过 32 MiB')
            if not chunk:
                self.close()
            return chunk
        elif kind == b'FWRITE' and self.temporary and 0 < len(data) <= CHUNK:
            self.total += len(data)
            if self.total > MAX_BYTES:
                raise ValueError('文件超过 32 MiB')
            view = memoryview(data)
            while view:
                view = view[os.write(self.stream, view):]
        elif kind == b'FSAVE' and self.temporary:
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
        except (ValueError, OSError) as error:
            self.close()
            if isinstance(error, FileExistsError):
                description = '存在同名文件，请先重命名'
            elif isinstance(error, OSError):
                description = '无法访问共享目录或文件'
            else:
                description = str(error)
            emit(b'FERR', request + description.encode()[:256])
        else:
            emit(b'FOK', request + result)
