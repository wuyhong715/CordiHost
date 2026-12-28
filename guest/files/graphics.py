"""Small, side-effect-free probes for optional guest graphics devices."""
import glob
import os
import stat


def _driver(path):
    """Return the canonical kernel driver path behind a sysfs link."""
    try:
        return os.path.realpath(path)
    except OSError:
        return ''


def _device(path):
    try:
        return stat.S_ISCHR(os.stat(path).st_mode)
    except OSError:
        return False


def virtio_gpu_ready(sysfs='/sys', dev='/dev'):
    """Check for a virtio-gpu DRM card and its matching render node.

    A render node from another device must not advertise the capability. Both
    sysfs entries and character-device nodes are required because the minimal
    init creates nodes after switch_root when udev did not carry them over.
    """
    drm = os.path.join(sysfs, 'class', 'drm')
    cards = glob.glob(os.path.join(drm, 'card[0-9]'))
    for card in cards:
        card_driver = _driver(os.path.join(card, 'device', 'driver'))
        if os.path.basename(card_driver) != 'virtio_gpu':
            continue
        card_name = os.path.basename(card)
        if not _device(os.path.join(dev, 'dri', card_name)):
            continue
        for render in glob.glob(os.path.join(drm, 'renderD[0-9]*')):
            if _driver(os.path.join(render, 'device', 'driver')) != card_driver:
                continue
            render_name = os.path.basename(render)
            if _device(os.path.join(dev, 'dri', render_name)):
                return True
    return False


def _has_executable(name, root='/'):
    """Check an image-local executable without trusting the host PATH."""
    for directory in ('usr/bin', 'bin', 'usr/local/bin'):
        path = os.path.join(root, directory, name)
        if os.access(path, os.X_OK):
            return True
    return False


def _has_file(path, root='/'):
    return os.path.isfile(os.path.join(root, path.lstrip('/')))


def _has_library(name, root='/'):
    for directory in ('usr/lib', 'lib'):
        if glob.glob(os.path.join(root, directory, '*', name)) or \
                os.path.isfile(os.path.join(root, directory, name)):
            return True
    return False


def capabilities(sysfs='/sys', dev='/dev', root='/'):
    """Return conservative guest graphics capabilities.

    Presence of the userspace tools is reported separately from a live EGL or
    Vulkan context.  Context creation belongs to the desktop profile because
    it needs a display or a DRM lease and must not delay the serial handshake.
    """
    result = []
    drm = virtio_gpu_ready(sysfs, dev)
    if drm:
        result += ['virtio-gpu-v1', 'drm-v1']
    if drm and _has_executable('Xorg', root) and _has_file(
            '/usr/lib/xorg/modules/drivers/modesetting_drv.so', root):
        result.append('drm-xorg-v1')
    if drm and _has_executable('eglinfo', root) and _has_library('libEGL.so.1', root):
        result.append('egl-userspace-v1')
    if drm and _has_executable('glxinfo', root) and _has_library('libGL.so.1', root):
        result.append('glx-userspace-v1')
    if drm and _has_executable('vulkaninfo', root) and _has_library('libvulkan.so.1', root):
        result.append('vulkan-userspace-v1')
    return tuple(result)


def profile(sysfs='/sys', dev='/dev', root='/'):
    """Select a display profile without starting a server or touching DRM."""
    return 'drm-xorg' if 'drm-xorg-v1' in capabilities(sysfs, dev, root) else 'compat-xvfb'
