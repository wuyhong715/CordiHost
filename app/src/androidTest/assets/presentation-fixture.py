"""Test-only X11 repaint workload. Keep the terminal and window manager out of the timed loop."""
import os
import sys
import time
from Xlib import X, display

index = int(sys.argv[1])
prefix = "/tmp/paint-" + str(index)
scroll = index >= 4
width, height, count = (576, 304, 120) if scroll else (200, 112, 60)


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
area = root.create_window((g.width - width) // 2, (g.height - height) // 2, width, height, 0, X.CopyFromParent,
                          background_pixel=0x172229, override_redirect=1)
try:
    area.map()
    brushes = [area.create_gc(foreground=c) for c in (0x40768F, 0xE99C76, 0x45ECA9)]
    if scroll:
        # Cache text in an X11 pixmap before timing. Blit four pixels
        # further down each tick. No font rendering in the measured loop.
        page = root.create_pixmap(width, 800, g.depth)
        gc = area.create_gc(foreground=0x172229, graphics_exposures=0)
        page.fill_rectangle(gc, 0, 0, width, 800)
        ink = area.create_gc(foreground=0xDEE8EA)
        for row in range(50):
            y = row * 16 + 13
            page.draw_text(brushes[2], 16, y, f"{row+1:03}")
            page.draw_text(ink, 56, y, f"    total += items[{row:02}].duration_ms    # sample {row*17:04}")
            page.draw_text(brushes[1], 448, y, f"{row*19+20:6} ms")
        area.copy_area(gc, page, 0, 0, width, height, 0, 0)
    d.sync()
    mark("-ready")
    await_flag("-go")
    start = time.monotonic()
    for i in range(count):
        if scroll:
            area.copy_area(gc, page, 0, (i + 1) * 4, width, height, 0, 0)
        if i == count - 1:
            area.fill_rectangle(brushes[2], width // 2 - 48, height // 2 - 18, 96, 36)
        elif not scroll:
            area.fill_rectangle(brushes[i % 2], 52, 38, 96, 36)
        d.sync()
        time.sleep(max(0, start + (i + 1) * 6 / count - time.monotonic()))
    mark("-done")
    await_flag("-close")
finally:
    area.destroy()
    d.sync()
    d.close()
    mark("-closed")
