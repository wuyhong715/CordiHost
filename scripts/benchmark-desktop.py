#!/usr/bin/env python3
"""Measure local Xvfb, excluding Android, VM execution and transport.

Pass a trusted 0.3.0 desktop.py and the built 0.4.0 cordi_capture.so. Needs
python3-xlib, python3-pil and Xvfb. Timings are observations, not test limits.
"""
import argparse
from contextlib import closing, contextmanager
import importlib.util
import io
import json
import math
from pathlib import Path
import platform
import queue
import random
import statistics
import struct
import subprocess
import tempfile
import time
from unittest.mock import patch

from PIL import Image
from Xlib import display, X
from Xlib.ext import damage


def load(path):
    spec = importlib.util.spec_from_file_location('desktop', path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@contextmanager
def screen(width, height):
    server = subprocess.Popen([
        'Xvfb', '-displayfd', '1', '-screen', '0', f'{width}x{height}x24',
        '-noreset', '-nolisten', 'tcp'
    ], stdout=subprocess.PIPE)
    try:
        address = ':' + str(int(server.stdout.readline()))
        with closing(display.Display(address)) as writer:
            yield address, writer
    finally:
        server.stdout.close()
        server.terminate()
        server.wait(timeout=5)


def samples(times):
    return dict(ms=times, p50Ms=round(statistics.median(times), 4),
                p95Ms=sorted(times)[math.ceil(len(times)*.95)-1])


def wallpapers(current):
    """Compare the shipped source PNG fit with its lossless prepared pixels."""
    theme = load(Path(__file__).resolve().parents[1]/'guest/theme.py')
    rows = []
    with tempfile.TemporaryDirectory() as folder:
        cache = Path(folder)
        source = cache/'wall.png'
        theme.landscape().save(source)
        theme.prepare_wallpapers(current, source, cache)
        fit = current.fitted_wallpaper
        key = current.wallpaper_key(source)
        with patch.object(current, 'fitted_wallpaper', side_effect=AssertionError('unexpected fallback')):
            for w, h in current.MODES:
                expected = fit(source, w, h)
                fit_times, load_times = [], []
                for i in range(12):
                    for prepared in ((True, False) if i % 2 else (False, True)):
                        start = time.monotonic_ns()
                        data = current.wallpaper_pixels(source, w, h, cache) if prepared else fit(source, w, h)
                        elapsed = (time.monotonic_ns()-start)/1e6
                        assert data == expected
                        (load_times if prepared else fit_times).append(round(elapsed, 4))
                rows.append(dict(width=w, height=h, samePixels=True, fit=samples(fit_times),
                                 prepared=samples(load_times), bytes=(cache/f'{key}-{w}x{h}.z').stat().st_size))
        Image.new('RGB', (160, 100), (50, 80, 100)).save(source)
        assert current.wallpaper_pixels(source, 720, 1200, cache) == fit(source, 720, 1200)
    return rows


def capture(old, current, library):
    """Alternate implementations on the identical X screen and color bars."""
    rows = []
    with screen(1920, 1200) as (address, writer):
        root = writer.screen().root
        for i in range(110):
            ink = root.create_gc(foreground=(i*771831) % 0x1000000)
            root.fill_rectangle(ink, i*17, 0, 17, 1200)
            ink.free()
        writer.sync()
        with closing(current.SharedCapture(address, root.id, library)) as reader:
            for w, h in ((720, 1200), (1920, 1080)):
                def legacy():
                    pixels = root.get_image(0, 0, w, h, X.ZPixmap, 0xffffffff).data
                    return old.encode(Image.frombytes('RGB', (w, h), pixels, 'raw', 'BGRX'), False)

                def shared():
                    return reader.read((0, 0, w, h), True)[1]

                reference = legacy()
                trial = shared()
                for data in (reference, trial):
                    image = Image.open(io.BytesIO(data))
                    image.load()
                    assert image.size == (w, h) and image.format == 'JPEG'
                times = {'legacy': [], 'shared': []}
                for i in range(24):
                    for method in ((legacy, shared) if i % 2 else (shared, legacy)):
                        start = time.monotonic_ns()
                        result = method()
                        elapsed = (time.monotonic_ns()-start)/1e6
                        assert result == (reference if method == legacy else trial)
                        times[method.__name__].append(round(elapsed, 4))
                rows.append(dict(width=w, height=h, sameBytes=reference == trial,
                                 legacy=samples(times['legacy']), shared=samples(times['shared'])))
    return rows


def verify_crops(current, library):
    """Compare each cropped update to a second, independent Xlib read."""
    cases = 0
    rng = random.Random(679)
    with screen(720, 1200) as (address, writer):
        root = writer.screen().root
        with closing(current.SharedCapture(address, root.id, library)) as reader:
            for w, h in ((720, 1200), (640, 480), (720, 1200)):
                _, initial = reader.read((0, 0, w, h), False)
                reference = Image.frombytes('RGB', (w, h), initial, 'raw', 'BGRX')
                for i in range(72):
                    box_w = rng.randrange(4, w // 2)
                    box_h = rng.randrange(4, h // 2)
                    x = rng.randint(0, w-box_w)
                    y = rng.randint(0, h-box_h)
                    region = (x, y, box_w, box_h)
                    assert reader.read(region, False, True) == (None, None)
                    ink = root.create_gc(foreground=rng.randrange(1, 1 << 24))
                    if i < 4:
                        root.fill_rectangle(ink, x+(box_w-1)*(i % 2), y+(box_h-1)*(i // 2), 1, 1)
                    else:
                        for _ in range(1+i % 6):
                            a, b = rng.randrange(box_w), rng.randrange(box_h)
                            root.fill_rectangle(ink, x+a, y+b, rng.randint(1, box_w-a), rng.randint(1, box_h-b))
                    ink.free()
                    writer.sync()
                    area, data = reader.read(region, False, True)
                    if area:
                        left, top, cw, ch = area
                        assert x <= left < left+cw <= x+box_w and y <= top < top+ch <= y+box_h
                        reference.paste(Image.frombytes('RGB', (cw, ch), data, 'raw', 'BGRX'), (left, top))
                    pixels = root.get_image(*region, X.ZPixmap, 0xffffffff).data
                    actual = Image.frombytes('RGB', (box_w, box_h), pixels, 'raw', 'BGRX')
                    assert reference.crop((x, y, x+box_w, y+box_h)) == actual
                    assert reader.read(region, False, True) == (None, None)
                    cases += 1
    return cases


def changes(module, library):
    """Exercise one outstanding frame and check every changed pixel."""
    watch = library is not None
    output = queue.Queue()
    with screen(720, 1200) as (address, writer), closing(module.Desktop(
            lambda tag, data: output.put((time.monotonic(), tag, data)))) as desktop:
        desktop.display = display.Display(address)
        desktop.root = desktop.display.screen().root
        desktop.capture = (module.SharedCapture(address, desktop.root.id, library)
                           if watch else display.Display(address))
        desktop.mode = (720, 1200)
        desktop.waiting = time.monotonic()
        desktop.display.damage_query_version()
        desktop.damage = desktop.root.damage_create(damage.DamageReportBoundingBox)
        root = writer.screen().root
        ink = root.create_gc(foreground=0x2288cc)
        root.fill_rectangle(ink, 0, 0, 720, 400)
        writer.sync()
        desktop.handle(b'FRAME', b'force')
        _, kind, body = output.get(timeout=5)
        assert kind == b'JPEG' and body
        desktop.handle(b'FRAME', b'diff')
        _, kind, body = output.get(timeout=5)
        assert kind == b'JPEG' and not body

        start = next_request = time.monotonic()
        unchanged = idle = 0
        pending = False
        latencies, sizes = [], []
        for i in range(40):
            change = start + 5 + i*.171
            x = 40 + i*13
            while not pending and next_request < change:
                time.sleep(max(0, next_request - time.monotonic()))
                issued = time.monotonic()
                desktop.handle(b'FRAME', b'watch' if watch else b'diff')
                pending = True
                if i == 0:
                    idle += 1
                try:
                    _, kind, body = output.get(timeout=max(0, change-time.monotonic()))
                except queue.Empty:
                    break
                pending = False
                assert kind == b'JPEG' and not body
                unchanged += 1
                interval = .320 if unchanged >= 30 else .145 if unchanged >= 10 else .078
                next_request = issued + (.066 if watch else interval)

            time.sleep(max(0, change-time.monotonic()))
            painted = time.monotonic()
            root.fill_rectangle(ink, x, 504, 12, 24)
            writer.flush()
            for attempt in range(3):
                if not pending:
                    time.sleep(max(0, next_request-time.monotonic()))
                    issued = time.monotonic()
                    desktop.handle(b'FRAME', b'watch' if watch else b'diff')
                t, kind, body = output.get(timeout=5)
                pending = False
                next_request = max(t, issued + (.066 if watch else .078))
                if body:
                    break
            assert kind == b'PATCH' and body
            w, h, left, top = struct.unpack('!4H', body[:8])
            picture = Image.open(io.BytesIO(body[8:]))
            assert (w, h) == (720, 1200) and picture.format == 'PNG'
            changed = picture.crop((x-left, 504-top, x-left+12, 528-top))
            assert changed.getcolors() == [(12*24, (34, 136, 204))]
            latencies.append(round(1000*(t-painted), 4))
            sizes.append(len(body))
            unchanged = 0
        if watch:
            assert isinstance(desktop.capture, module.SharedCapture)
        return dict(mode='watch' if watch else 'diff', idleRequestsIn5s=idle, patches=len(sizes),
                    patchMin=min(sizes), patchMax=max(sizes), **samples(latencies))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--baseline', type=Path, required=True)
    parser.add_argument('--library', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    old = load(args.baseline)
    current = load(Path(__file__).resolve().parents[1]/'guest/files/desktop.py')
    library = str(args.library.resolve())
    report = dict(architecture=platform.machine(), python=platform.python_version(),
                  workload='Local Xvfb color bars and 12x24 edits every 171ms after 5s idle. '
                  'No VM, Android, transport or screen presentation.',
                  capture=capture(old, current, library), verifiedCrops=verify_crops(current, library),
                  wallpapers=wallpapers(current),
                  changes=[])
    for module, lib in ((current, library), (old, None), (old, None), (current, library)):
        trial = changes(module, lib)
        report['changes'].append(trial)
        print(trial['mode'], trial['idleRequestsIn5s'], trial['p50Ms'], trial['p95Ms'], flush=True)
    args.output.write_text(json.dumps(report, indent=2)+'\n')


if __name__ == '__main__':
    main()
