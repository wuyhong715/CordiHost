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
