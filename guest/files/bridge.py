#!/usr/bin/python3
"""Dispatch the user session over hvc0, independent of any one terminal."""
import importlib.util
import os
import pwd
import select
import termios
import sys
import tty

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
wire = bundled('cordi_wire')
graphics = bundled('cordi_graphics')


def configure_session():
    # A kernel parameter requests the accelerated profile, but it is only
    # exposed when this image has both a virtio DRM device and the matching
    # Xorg modesetting module. Otherwise Xvfb remains the first attempt.
    native_display = (os.environ.get('CORDI_NATIVE_DISPLAY') == '1' and
                      'drm-xorg-v1' in graphics.capabilities())
    direct_network = os.environ.get('CORDI_DIRECT_NETWORK') == '1'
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
    if native_display:
        os.environ['CORDI_NATIVE_DISPLAY'] = '1'
    if not direct_network and not os.path.exists('/run/cordi-public'):
        os.environ.update(HTTPS_PROXY='http://127.0.0.1:3128', https_proxy='http://127.0.0.1:3128')
    os.chdir(user.pw_dir)


def session(serial, output=None):
    frames = None if output is not None else wire.output_port(wire.DISPLAY)
    replies = None if output is not None else wire.output_port(wire.FILE_REPLIES)
    console = wire.Console(serial, frames, replies, output)
    configure_session()
    emit = console.emit

    tabs = terminals.Terminals(emit)
    desktop = displays.Desktop(emit, lambda path, size:
                               exchange.desktop_document('/home/cordi/Share', path, size))
    proxy = network.Network(emit)
    share = exchange.Share('/home/cordi/Share')
    agent = agents.Agent(emit)
    agent.start()
    caps = (b'share-v1 share-v2 public-v1 preview-v1 agent-v1 grow-v1 tabs-v1 surface-v1 '
            b'document-v1 pointer-v2 windows-v2 wire-v2e watch-v1 upload-zlib-v1')
    # Report the kernel and userspace pieces independently.  A caller may use
    # virtio-gpu-v1 for compute or DRM probing while waiting for a native
    # display profile.  Never claim Xorg/EGL/Vulkan until the matching files
    # and DRM nodes are present in this image.
    graphics_caps = graphics.capabilities()
    caps += b' ' + b' '.join(cap.encode() for cap in graphics_caps)
    if (os.environ.get('CORDI_NATIVE_DISPLAY') == '1' and
            'drm-xorg-v1' in graphics_caps):
        caps += b' native-display-v1'
    if console.frames is not None:
        caps += b' display-port-v1'
    if console.replies is not None:
        caps += b' reply-port-v1'
    if output is not None:
        # PRoot runs as the Android application UID and inherits its network.
        # There is no TUN relay or guest network mode on this path.
        caps += b' direct-network-v1'
    emit(b'CAPS', caps)
    emit(b'HELLO', b'debian-13 arm64 v1')
    if os.path.exists('/run/cordi-resize-failed'):
        emit(b'WARNING', 'ext4 自动扩容失败，请检查 /run/cordi-resize.log'.encode())
    try:
        while True:
            ready, writable, _ = select.select([serial, *tabs.readers()], tabs.writers(), [], 0.25)
            tabs.pump(ready, writable)
            if serial not in ready:
                continue
            chunk = os.read(serial, 32768)
            if not chunk:
                return
            for kind, payload in console.receive(chunk):
                try:
                    if kind == b'WIRE':
                        console.negotiate(payload)
                        continue
                    if tabs.handle(kind, payload) or desktop.handle(kind, payload):
                        continue
                    elif kind == b'NETWORK' and payload in (b'1', b'public'):
                        public = payload == b'public' and os.path.exists('/run/cordi-public')
                        try:
                            proxy.start(public)
                            emit(b'NETREADY', b'public' if public else b'https')
                        except OSError:
                            emit(b'WARNING', '来宾网络服务启动失败'.encode())
                    elif kind in (b'NETACK', b'NETOK', b'NETRX', b'NETFIN', b'NETDONE', b'UDPRX', b'PORTOPEN'):
                        proxy.handle(kind, payload)
                    elif kind == b'AREPLY':
                        agent.answer(payload)
                    elif kind in (b'FLIST', b'FPAGE', b'FMKDIR', b'FREAD', b'FHASH',
                                  b'FGET', b'FNEXT', b'FPUT', b'FWRITE', b'FZWRITE', b'FSAVE', b'FCANCEL'):
                        was_dedicated = console.file_port
                        share.receive(kind, payload, emit)
                        if kind == b'FREAD' and was_dedicated and not console.file_port:
                            # Further reads already in flight must not flood
                            # hvc0 with 64 KiB blocks after a port failure.
                            share.close()
                    elif kind == b'STOP':
                        return
                except Exception as error:
                    emit(b'ERROR', str(error).encode()[:512])
    finally:
        agent.close()
        proxy.close()
        share.close()
        desktop.close()
        tabs.close()
        console.close()
        emit(b'BYE')


if __name__ == '__main__':
    if '--stdio' in sys.argv[1:]:
        # PRoot has no virtio console. Standard input/output remain a raw
        # framed byte stream owned by the host process.
        os.environ['CORDI_DIRECT_NETWORK'] = '1'
        session(0, 1)
    else:
        port = os.open('/dev/hvc0', os.O_RDWR | os.O_NOCTTY | os.O_CLOEXEC)
        tty.setraw(port, termios.TCSANOW)
        wire.write_all(port, b'\n')
        session(port)
