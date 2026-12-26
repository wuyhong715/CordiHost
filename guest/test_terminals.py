import os
import re
import select
import struct
import tempfile
import time
import unittest
from unittest.mock import patch

from files import terminals

ONE, TWO, THREE = [struct.pack('!I', i) for i in (1, 2, 3)]


class TerminalTabsTest(unittest.TestCase):
    def setUp(self):
        home = tempfile.TemporaryDirectory()
        self.addCleanup(home.cleanup)
        env = patch.dict(os.environ, {'HOME': home.name, 'PATH': '/usr/bin:/bin',
                                     'LANG': 'C.UTF-8', 'TERM': 'dumb'}, clear=True)
        env.start()
        self.addCleanup(env.stop)
        self.events = []
        self.output = {ONE: bytearray(), TWO: bytearray(), THREE: bytearray()}
        self.tabs = terminals.Terminals(self.emit)
        self.addCleanup(self.tabs.close)

    def emit(self, kind, payload):
        if kind == b'OUT':
            self.output[ONE].extend(payload)
        elif kind == b'TABOUT':
            self.output[payload[:4]].extend(payload[4:])
        else:
            self.events.append((kind, payload))

    def until(self, condition):
        end = time.monotonic() + 8
        while not condition():
            if time.monotonic() >= end:
                self.fail((self.events, {k: v[-500:] for k, v in self.output.items()}))
            rd, wr, _ = select.select(self.tabs.readers(), self.tabs.writers(), [], .1)
            self.tabs.pump(rd, wr)

    def test_shells_are_isolated_and_resize_independently(self):
        self.assertFalse(self.tabs.handle(b'FRAME', b''))
        self.tabs.handle(b'TABOPEN', TWO)
        self.assertEqual(self.events, [(b'TABOK', TWO)])
        self.tabs.handle(b'SIZE', b'98 32')
        self.tabs.handle(b'TABSIZE', TWO + b'99 40')
        self.tabs.handle(b'TABSIZE', TWO + b'0 80')
        self.tabs.handle(b'IN', b"token=a; stty size; tty; echo first-''ok\r")
        self.tabs.handle(b'TABIN', TWO + b"token=b; stty size; tty; echo second-''ok\r")
        self.until(lambda: b'first-ok' in self.output[ONE] and b'second-ok' in self.output[TWO])
        a, b = self.output[ONE], self.output[TWO]
        self.assertIn(b'32 98', a)
        self.assertIn(b'40 99', b)
        self.assertNotEqual(re.search(rb'/dev/pts/\d+', a)[0], re.search(rb'/dev/pts/\d+', b)[0])
        self.assertNotIn(b'first-ok', b)
        self.assertNotIn(b'second-ok', a)
        self.tabs.handle(b'IN', b'exit\r')
        self.until(lambda: (b'TABEND', ONE) in self.events)
        self.tabs.handle(b'IN', b"echo stale-''input\r")
        self.tabs.handle(b'TABIN', TWO + b'echo still-$token\r')
        self.until(lambda: b'still-b' in b)
        self.assertNotIn(b'stale', b)

    def test_last_exit_leaves_bridge_ready_for_new_terminal(self):
        self.tabs.handle(b'IN', b'exit\r')
        self.until(lambda: (b'TABEND', ONE) in self.events)
        self.assertEqual(self.tabs.readers(), [])
        self.tabs.handle(b'TABOPEN', TWO)
        self.tabs.handle(b'TABIN', TWO + b"echo reopened-''ok\r")
        self.until(lambda: b'reopened-ok' in self.output[TWO])
        self.tabs.handle(b'TABCLOSE', TWO)
        self.assertIn((b'TABEND', TWO), self.events)
        self.tabs.handle(b'TABOPEN', TWO)
        self.assertIn((b'TABFAIL', TWO), self.events)
        self.tabs.handle(b'TABOPEN', THREE)
        self.tabs.handle(b'TABIN', TWO + b'echo stale\r')
        self.tabs.handle(b'TABIN', THREE + b"echo fresh-''ok\r")
        self.until(lambda: b'fresh-ok' in self.output[THREE])
        self.assertNotIn(b'stale', self.output[THREE])

    def test_interrupt_targets_only_the_foreground_job_of_its_tab(self):
        self.tabs.handle(b'TABOPEN', TWO)
        second = self.tabs.shells[TWO]
        self.tabs.handle(b'TABIN', TWO + b"echo cat-''ready; cat\r")
        self.until(lambda: b'cat-ready' in self.output[TWO] and
                   os.tcgetpgrp(second.master) not in (0, second.process.pid))
        self.tabs.handle(b'IN', b"echo busy-''neighbor\r")
        self.until(lambda: b'busy-neighbor' in self.output[ONE])
        self.tabs.handle(b'TABIN', TWO + b'\x03')
        self.until(lambda: os.tcgetpgrp(second.master) == second.process.pid)
        self.tabs.handle(b'TABIN', TWO + b"echo shell-''recovered\r")
        self.until(lambda: b'shell-recovered' in self.output[TWO])
        self.assertNotIn(b'^C', self.output[ONE])
        self.assertEqual(set(self.tabs.shells), {ONE, TWO})

    def test_bounds_and_close_of_busy_shell(self):
        self.tabs.handle(b'TABOPEN', b'')
        self.tabs.handle(b'TABOPEN', TWO + b'extra')
        self.assertEqual(self.events, [(b'TABFAIL', TWO)])
        with patch.object(terminals, 'MAX_TABS', 2):
            self.tabs.handle(b'TABOPEN', TWO)
            self.tabs.handle(b'TABOPEN', THREE)
            self.assertIn((b'TABFAIL', THREE), self.events)
        for _ in range(terminals.MAX_PENDING // 4096 + 1):
            self.tabs.handle(b'TABIN', TWO + bytes(4096))
        self.assertEqual(self.events.count((b'TABWARN', TWO)), 1)
        self.tabs.handle(b'TABCLOSE', TWO)
        self.assertFalse(self.tabs.writers())
        self.tabs.handle(b'IN', b"echo first-''alive\r")
        self.until(lambda: b'first-alive' in self.output[ONE])
        self.tabs.close()
        self.assertEqual(self.tabs.readers(), [])
        self.assertFalse(self.tabs.retired)
