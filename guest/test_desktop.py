"""Deterministic bounds tests. Qt / GTK / XTerm are exercised by smoke.py."""
from pathlib import Path
import importlib.util
import queue
import unittest
from unittest.mock import Mock


spec = importlib.util.spec_from_file_location('workstation', Path(__file__).parent/'files/desktop.py')
desktop = importlib.util.module_from_spec(spec)
spec.loader.exec_module(desktop)


class DisplayTest(unittest.TestCase):
    def test_atom_ids_are_reused_only_within_the_same_x_server(self):
        d = desktop.Desktop(lambda *_: None)
        try:
            server = Mock()
            d.display = server
            server.intern_atom.return_value = 14
            self.assertEqual(d._atom('_NET_WM_STATE'), 14)
            self.assertEqual(d._atom('_NET_WM_STATE'), 14)
            server.intern_atom.assert_called_once_with('_NET_WM_STATE')
            d._finish()
            d.display = Mock()
            d.display.intern_atom.return_value = 29
            self.assertEqual(d._atom('_NET_WM_STATE'), 29)
        finally:
            d.close()

    def test_offscreen_damage_is_clipped(self):
        self.assertIsNone(desktop.region([(-80, 2, 12, 72), (1000, 0, 4, 4)], 720, 1024))
        self.assertEqual(desktop.region([(1, 2, 4, 8), (6, 9, 12, 7)], 720, 1024), (1, 2, 17, 14))
        self.assertEqual(desktop.region([(-40, -2, 51, 11), (700, 1000, 50, 60)], 720, 1024),
                         (0, 0, 720, 1024))

    def test_window_labels_do_not_contain_controls(self):
        self.assertEqual(desktop.clean_title('  图片\n\u202e.png\t'), '图片.png')
        self.assertEqual(len(desktop.clean_title('汉字' * 320)), 96)

    def test_invalid_requests_do_not_launch_x(self):
        output = queue.Queue()
        d = desktop.Desktop(lambda tag, data: output.put(tag))
        try:
            self.assertFalse(d.handle(b'OUT', b''))
            for tag, arg in ((b'VIEW', b'8192 8192'), (b'VIEW', b'640'), (b'APP', b'not-an-app')):
                self.assertTrue(d.handle(tag, arg))
                self.assertEqual(output.get(timeout=3), b'DESKERR')
            self.assertIsNone(d.display)
            self.assertFalse(d.processes)
        finally:
            d.close()
        self.assertFalse(d.thread.is_alive())

    def test_desktop_modes_fit_protocol(self):
        self.assertIn((720, 1024), desktop.MODES)
        self.assertIn((1920, 1080), desktop.MODES)
        for w, h in desktop.MODES:
            self.assertLessEqual(w*h, 1920*1080)
            self.assertEqual(desktop.region([(0, 0, w, h)], w, h), (0, 0, w, h))

    def test_shared_file_is_a_single_argument_to_a_fixed_viewer(self):
        path = '笔记/- 今晚 $(date).txt'
        absolute = '/home/cordi/Share/' + path
        resolve = Mock(return_value=absolute)
        d = desktop.Desktop(lambda *_: None, resolve)
        try:
            d.open = Mock()
            d.spawn = Mock()
            for bad in (b'terminal 0 demo', b'apps 0 demo', b'editor -1 example'):
                with self.assertRaises(ValueError):
                    d._dispatch(b'OPENFILE', bad)
            self.assertFalse(d.spawn.called)
            self.assertFalse(resolve.called)
            d._dispatch(b'OPENFILE', b'editor 45 ' + path.encode())
            resolve.assert_called_once_with(path, 45)
            d.spawn.assert_called_once_with('/usr/bin/mousepad', absolute)
            d._dispatch(b'OPENFILE', b'images 45 ' + path.encode())
            d.spawn.assert_called_with('/usr/bin/ristretto', absolute)
        finally:
            d.close()

    def test_launch_ids_exist_in_image(self):
        script = (Path(__file__).parent/'files/cordi-app').read_text()
        for program in desktop.APPS:
            self.assertIn(program+')', script)


class DamageWatchTest(unittest.TestCase):
    def test_input_and_hiding_interrupt_an_idle_watch(self):
        import os
        import threading
        output = queue.Queue()
        d = desktop.Desktop(lambda tag, data: output.put((tag, data)))
        readfd, writefd = os.pipe()
        try:
            d.display = Mock()
            d.display.fileno.return_value = readfd
            d.display.pending_events.return_value = 0
            d.painted = True
            d.open = Mock()
            received = threading.Event()
            def hold(_):
                d.watch_until = desktop.time.monotonic() + 30
                received.set()
            d.frame = hold
            d.input = lambda data: d.emit(b'INPUT', data)
            self.assertTrue(d.handle(b'FRAME', b'watch'))
            self.assertTrue(received.wait(2))
            self.assertTrue(d.handle(b'X', b'key a'))
            self.assertEqual(output.get(timeout=2), (b'INPUT', b'key a'))
            self.assertTrue(d.handle(b'UNWATCH', b''))
            self.assertEqual(output.get(timeout=2), (b'JPEG', b''))
            self.assertIsNone(d.watch_until)
        finally:
            d.close()
            os.close(readfd)
            os.close(writefd)
        self.assertFalse(d.thread.is_alive())

    def test_damage_fd_wakes_without_a_second_frame_request(self):
        import os
        import threading
        output = queue.Queue()
        d = desktop.Desktop(lambda tag, data: output.put((tag, data)))
        readfd, writefd = os.pipe()
        try:
            d.display = Mock()
            d.display.fileno.return_value = readfd
            d.display.pending_events.return_value = 0
            d.painted = True
            d.open = Mock()
            waiting = threading.Event()
            def watch(_):
                if not waiting.is_set():
                    d.watch_until = desktop.time.monotonic() + 30
                    waiting.set()
                else:
                    d.watch_until = None
                    d.emit(b'PATCH', os.read(readfd, 1))
            d.frame = watch
            d.handle(b'FRAME', b'watch')
            self.assertTrue(waiting.wait(2))
            os.write(writefd, b'X')
            self.assertEqual(output.get(timeout=2), (b'PATCH', b'X'))
        finally:
            d.close()
            os.close(readfd)
            os.close(writefd)
        self.assertFalse(d.thread.is_alive())
