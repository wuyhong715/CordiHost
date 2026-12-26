#!/usr/bin/python3
"""Dispatch the user session over hvc0, independent of any one terminal."""
import base64
import importlib.util
import threading
import os
import pwd
import select
import termios
import tty

PREFIX = b'CH1 '
MAX_LINE = 128 * 1024
WRITE_LOCK = threading.Lock()

# Python -I intentionally ignores user-controlled module paths.
def bundled(name):
    spec = importlib.util.spec_from_file_location(name, '/usr/local/lib/' + name + '.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


network = bundled('cordi_network')
exchange = bundled('cordi_exchange')
agents = bundled('cordi_agent')
terminals = bundled('cordi_terminals')
displays = bundled('cordi_desktop')


def write_all(fd, data):
    view = memoryview(data)
    while view:
        view = view[os.write(fd, view):]


def reply(fd, kind, payload=b''):
    with WRITE_LOCK:
        write_all(fd, PREFIX + kind + b' ' + base64.b64encode(payload) + b'\n')


def configure_session():
    user = pwd.getpwnam('cordi')
    os.initgroups(user.pw_name, user.pw_gid)
    os.setgid(user.pw_gid)
    os.setuid(user.pw_uid)
    os.environ.clear()
    os.environ.update(
        NO_PROXY='127.0.0.1,localhost,::1', no_proxy='127.0.0.1,localhost,::1',
        HOME=user.pw_dir, SHELL=user.pw_shell, USER=user.pw_name, LOGNAME=user.pw_name,
        PATH='/usr/local/bin:/usr/bin:/bin:/usr/local/sbin:/usr/sbin:/sbin',
        LANG='C.UTF-8', TERM='xterm-256color', DISPLAY=':0', XDG_RUNTIME_DIR='/run/user/1000',
        DBUS_SESSION_BUS_ADDRESS='unix:path=/run/user/1000/bus', NO_AT_BRIDGE='1',
    )
    if not os.path.exists('/run/cordi-public'):
        os.environ.update(HTTPS_PROXY='http://127.0.0.1:3128', https_proxy='http://127.0.0.1:3128')
    os.chdir(user.pw_dir)


def session(serial):
    configure_session()

    def emit(kind, body):
        reply(serial, kind, body)

    tabs = terminals.Terminals(emit)
    desktop = displays.Desktop(emit, lambda path, size:
                               exchange.desktop_document('/home/cordi/Share', path, size))
    proxy = network.Network(emit)
    share = exchange.Share('/home/cordi/Share')
    agent = agents.Agent(emit)
    agent.start()
    buf = bytearray()
    reply(serial, b'CAPS', b'share-v1 share-v2 public-v1 preview-v1 agent-v1 grow-v1 tabs-v1 surface-v1 '
                           b'document-v1 pointer-v2 windows-v2')
    reply(serial, b'HELLO', b'debian-13 arm64 v1')
    if os.path.exists('/run/cordi-resize-failed'):
        reply(serial, b'WARNING', 'ext4 自动扩容失败，请检查 /run/cordi-resize.log'.encode())
    try:
        while True:
            ready, writable, _ = select.select([serial, *tabs.readers()], tabs.writers(), [], 0.25)
            tabs.pump(ready, writable)
            if serial not in ready:
                continue
            chunk = os.read(serial, 4096)
            if not chunk:
                return
            buf.extend(chunk)
            while b'\n' in buf:
                line, _, buf = buf.partition(b'\n')
                if len(line) > MAX_LINE or not line.startswith(PREFIX):
                    continue
                try:
                    kind, _, encoded = bytes(line[4:]).partition(b' ')
                    payload = base64.b64decode(encoded, validate=True)
                    if tabs.handle(kind, payload) or desktop.handle(kind, payload):
                        continue
                    elif kind == b'NETWORK' and payload in (b'1', b'public'):
                        public = payload == b'public' and os.path.exists('/run/cordi-public')
                        try:
                            proxy.start(public)
                            reply(serial, b'NETREADY', b'public' if public else b'https')
                        except OSError:
                            reply(serial, b'WARNING', '来宾网络服务启动失败'.encode())
                    elif kind in (b'NETACK', b'NETOK', b'NETRX', b'NETFIN', b'NETDONE', b'UDPRX', b'PORTOPEN'):
                        proxy.handle(kind, payload)
                    elif kind == b'AREPLY':
                        agent.answer(payload)
                    elif kind in (b'FLIST', b'FPAGE', b'FMKDIR', b'FREAD', b'FHASH',
                                  b'FGET', b'FNEXT', b'FPUT', b'FWRITE', b'FSAVE', b'FCANCEL'):
                        share.receive(kind, payload, emit)
                    elif kind == b'STOP':
                        return
                except Exception as error:
                    reply(serial, b'ERROR', str(error).encode()[:512])
            if len(buf) > MAX_LINE:
                buf.clear()
    finally:
        agent.close()
        proxy.close()
        share.close()
        desktop.close()
        tabs.close()
        reply(serial, b'BYE')


if __name__ == '__main__':
    port = os.open('/dev/hvc0', os.O_RDWR | os.O_NOCTTY | os.O_CLOEXEC)
    tty.setraw(port, termios.TCSANOW)
    write_all(port, b'\n')
    session(port)
