"""Deterministic tests for the optional virtio-gpu capability probe."""
import importlib.util
import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest


spec = importlib.util.spec_from_file_location('graphics', Path(__file__).parent / 'files/graphics.py')
graphics = importlib.util.module_from_spec(spec)
spec.loader.exec_module(graphics)


class VirtioGpuProbeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = TemporaryDirectory()
        root = Path(self.tmp.name)
        self.sysfs = root / 'sys'
        self.dev = root / 'dev'
        (self.sysfs / 'class/drm').mkdir(parents=True)
        (self.dev / 'dri').mkdir(parents=True)
        self.addCleanup(self.tmp.cleanup)

    def add_device(self, name, driver, node=True):
        card = self.sysfs / 'class/drm' / name
        (card / 'device').mkdir(parents=True)
        target = self.sysfs / 'devices' / driver
        target.mkdir(parents=True, exist_ok=True)
        (card / 'device/driver').symlink_to(target)
        if node:
            (self.dev / 'dri' / name).symlink_to('/dev/null')

    def test_requires_matching_card_and_render_nodes(self):
        self.add_device('card0', 'virtio_gpu')
        self.assertFalse(graphics.virtio_gpu_ready(str(self.sysfs), str(self.dev)))
        render = self.sysfs / 'class/drm/renderD128'
        (render / 'device').mkdir(parents=True)
        (render / 'device/driver').symlink_to(self.sysfs / 'devices/virtio_gpu')
        self.assertFalse(graphics.virtio_gpu_ready(str(self.sysfs), str(self.dev)))
        (self.dev / 'dri/renderD128').symlink_to('/dev/null')
        self.assertTrue(graphics.virtio_gpu_ready(str(self.sysfs), str(self.dev)))

    def test_different_render_driver_does_not_claim_virtio_gpu(self):
        self.add_device('card0', 'virtio_gpu')
        self.add_device('renderD128', 'other_gpu')
        self.assertFalse(graphics.virtio_gpu_ready(str(self.sysfs), str(self.dev)))

    def test_second_virtio_driver_device_does_not_match_card(self):
        card = self.sysfs / 'class/drm/card0'
        render = self.sysfs / 'class/drm/renderD128'
        (card / 'device').mkdir(parents=True)
        (render / 'device').mkdir(parents=True)
        (self.sysfs / 'devices/a/virtio_gpu').mkdir(parents=True)
        (self.sysfs / 'devices/b/virtio_gpu').mkdir(parents=True)
        (card / 'device/driver').symlink_to(self.sysfs / 'devices/a/virtio_gpu')
        (render / 'device/driver').symlink_to(self.sysfs / 'devices/b/virtio_gpu')
        (self.dev / 'dri/card0').symlink_to('/dev/null')
        (self.dev / 'dri/renderD128').symlink_to('/dev/null')
        self.assertFalse(graphics.virtio_gpu_ready(str(self.sysfs), str(self.dev)))

    def test_missing_card_node_is_not_ready(self):
        self.add_device('card0', 'virtio_gpu', node=False)
        self.add_device('renderD128', 'virtio_gpu')
        self.assertFalse(graphics.virtio_gpu_ready(str(self.sysfs), str(self.dev)))

    def test_capabilities_require_userspace_markers(self):
        self.add_device('card0', 'virtio_gpu')
        render = self.sysfs / 'class/drm/renderD128'
        (render / 'device').mkdir(parents=True)
        (render / 'device/driver').symlink_to(self.sysfs / 'devices/virtio_gpu')
        (self.dev / 'dri/renderD128').symlink_to('/dev/null')
        root = Path(self.tmp.name) / 'root'
        for path in ('usr/bin/Xorg', 'usr/bin/eglinfo', 'usr/bin/glxinfo', 'usr/bin/vulkaninfo',
                     'usr/lib/xorg/modules/drivers/modesetting_drv.so',
                     'usr/lib/aarch64-linux-gnu/libEGL.so.1',
                     'usr/lib/aarch64-linux-gnu/libGL.so.1',
                     'usr/lib/aarch64-linux-gnu/libvulkan.so.1'):
            target = root / path
            target.parent.mkdir(parents=True, exist_ok=True)
            target.touch()
            if '/bin/' in '/' + path:
                target.chmod(0o755)
        self.assertIn('drm-xorg-v1', graphics.capabilities(str(self.sysfs), str(self.dev), str(root)))
        self.assertIn('egl-userspace-v1', graphics.capabilities(str(self.sysfs), str(self.dev), str(root)))
        self.assertIn('vulkan-userspace-v1', graphics.capabilities(str(self.sysfs), str(self.dev), str(root)))
        self.assertEqual('drm-xorg', graphics.profile(str(self.sysfs), str(self.dev), str(root)))

    def test_profile_stays_compat_without_drm(self):
        root = Path(self.tmp.name) / 'root'
        (root / 'usr/bin').mkdir(parents=True)
        xorg = root / 'usr/bin/Xorg'
        xorg.touch()
        xorg.chmod(0o755)
        self.assertEqual('compat-xvfb', graphics.profile(str(self.sysfs), str(self.dev), str(root)))
