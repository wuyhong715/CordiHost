"""A tiny test-only X11 client. Observe events delivered to its own window."""
from Xlib import X, display
import time
import select
import os

d = display.Display()
root = d.screen().root
area = root.create_window(root.get_geometry().width//2-300, 105, 600, 430, 0, X.CopyFromParent,
    background_pixel=0x234351, override_redirect=1,
    event_mask=X.ButtonPressMask | X.ButtonReleaseMask | X.Button1MotionMask)
area.map()
d.sync()
end = time.monotonic() + 100
try:
    with open('/tmp/pointer-events', 'w', buffering=1) as stream, open('/tmp/pointer-positions', 'w') as pts:
        stream.write('ready\n')
        while time.monotonic() < end and not os.path.exists('/tmp/pointer-done'):
            if not d.pending_events() and not select.select([d.fileno()], [], [], 0.25)[0]:
                continue
            event = d.next_event()
            if event.type in (X.ButtonPress, X.ButtonRelease):
                if event.type == X.ButtonPress:
                    pts.write(f'{event.root_x} {event.root_y}\n')
                mask = ('C' if event.state & X.ControlMask else '') + ('S' if event.state & X.ShiftMask else '')
                stream.write(mask + ('+' if event.type == X.ButtonPress else '-') + str(event.detail) + '\n')
            elif event.type == X.MotionNotify and event.state & X.Button1Mask:
                stream.write('drag\n')
finally:
    area.destroy()
    d.close()
    open('/tmp/pointer-closed', 'w').close()
