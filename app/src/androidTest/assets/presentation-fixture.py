"""Test-only X11 repaint workload. Keep the terminal and window manager out of the timed loop."""
import os
import sys
import time
from Xlib import X, display

prefix = "/tmp/paint-" + str(int(sys.argv[1]))


def mark(name):
    open(prefix + name, "w").close()


def await_flag(name):
    end = time.monotonic() + 60
    while not os.path.exists(prefix + name):
        if time.monotonic() > end:
            raise TimeoutError(name)
        time.sleep(.02)


d = display.Display()
root = d.screen().root
g = root.get_geometry()
area = root.create_window(g.width // 2 - 100, g.height // 2 - 56, 200, 112, 0, X.CopyFromParent,
                          background_pixel=0x172229, override_redirect=1)
try:
    area.map()
    d.sync()
    brushes = [area.create_gc(foreground=c) for c in (0x40768F, 0xE99C76, 0x45ECA9)]
    mark("-ready")
    await_flag("-go")
    start = time.monotonic()
    for i in range(60):
        area.fill_rectangle(brushes[2 if i == 59 else i % 2], 52, 38, 96, 36)
        d.sync()
        time.sleep(max(0, start + (i + 1) * .1 - time.monotonic()))
    mark("-done")
    await_flag("-close")
finally:
    area.destroy()
    d.sync()
    d.close()
    mark("-closed")
