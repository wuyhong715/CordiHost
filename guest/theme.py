#!/usr/bin/python3
"""Build the Cordi IceWM controls, application icons and the 青岚 wallpaper."""
from pathlib import Path
import random
import sys
from PIL import Image, ImageDraw, ImageFilter


def pixmap(path, img, palette):
    w, h = img.size
    keys = 'abcdefghijk'
    lines = [f'{w} {h} {len(palette)} 1']
    lines += [f'{key} c {color}' for key, color in zip(keys, palette)]
    lines += [''.join(keys[img.getpixel((x, y))] for x in range(w)) for y in range(h)]
    text = ',\n'.join(f'"{line}"' for line in lines)
    path.write_text(f'/* XPM */\nstatic char *art[] = {{\n{text}}};\n')


def controls(theme):
    for state, bg, fg in [('A', '#234351', '#D4EFE9'), ('I', '#26383F', '#A2B6BC'), ('O', '#315961', '#FFFFFF')]:
        for name in ('close', 'minimize', 'maximize', 'restore'):
            pair = Image.new('L', (44, 72))
            draw = ImageDraw.Draw(pair)
            for y in (0, 36):
                if y:
                    draw.rectangle((0, 36, 43, 71), fill=2)
                    y += 1
                if name == 'close':
                    draw.line((16, y + 12, 28, y + 24), 1, 2)
                    draw.line((16, y + 24, 28, y + 12), 1, 2)
                elif name == 'minimize':
                    draw.line((15, y + 22, 29, y + 22), 1, 2)
                elif name == 'maximize':
                    draw.rectangle((15, y + 11, 29, y + 24), outline=1, width=2)
                else:
                    draw.rectangle((18, y + 11, 29, y + 21), outline=1, width=2)
                    draw.rectangle((15, y + 14, 26, y + 24), fill=0, outline=1, width=2)
            pixmap(theme / f'{name}{state}.xpm', pair, [bg, '#FFAD94' if name == 'close' else fg, '#1E313B'])

    logo = Image.new('L', (48, 36))
    draw = ImageDraw.Draw(logo)
    for i in (2, 1, 0):
        mid = 11 + i * 6
        draw.polygon([(10, mid), (24, mid - 7), (38, mid), (24, mid + 7)], 1 + i)
    (theme / 'taskbar').mkdir(exist_ok=True)
    for name in ['icewm', 'start', 'linux']:
        pixmap(theme / 'taskbar' / f'{name}.xpm', logo, ['#102129', '#8BEBCA', '#46B597', '#337F71'])


def icons(folder):
    folder.mkdir(exist_ok=True)
    for name, tint in {
        'files': '#ffbd63', 'share': '#68d5d6', 'editor': '#7ebfff', 'terminal': '#99eed0',
        'images': '#ac9ae8', 'archive': '#ed906d', 'tasks': '#f0b352', 'calculator': '#d7b3ff',
        'apps': '#91d4ea', 'software': '#7fdfac',
    }.items():
        img = Image.new('RGBA', (112, 112))
        draw = ImageDraw.Draw(img)
        ink = '#153544'
        draw.rounded_rectangle((4, 4, 107, 107), 26, tint)
        if name == 'files':
            draw.rounded_rectangle((19, 30, 54, 78), 6, ink)
            draw.rounded_rectangle((19, 38, 93, 84), 7, ink)
            draw.line((20, 48, 92, 48), tint, 6)
        elif name == 'share':
            for y, x1, x2 in [(40, 24, 86), (72, 86, 24)]:
                sign = 1 if x2 > x1 else -1
                draw.line((x1, y, x2, y), ink, 9)
                draw.line((x2 - 15 * sign, y - 15, x2, y, x2 - 15 * sign, y + 15), ink, 9, 'curve')
        elif name == 'editor':
            draw.rounded_rectangle((29, 20, 83, 91), 7, ink)
            for y, width in [(38, 32), (54, 32), (70, 22)]:
                draw.line((40, y, 40 + width, y), tint, 7)
        elif name == 'terminal':
            draw.rounded_rectangle((17, 25, 95, 86), 9, ink)
            draw.line((29, 41, 44, 55, 29, 69), tint, 8, 'curve')
            draw.line((54, 69, 80, 69), tint, 7)
        elif name == 'images':
            draw.ellipse((64, 23, 83, 42), ink)
            draw.polygon([(16, 82), (43, 34), (63, 64), (74, 51), (96, 82)], ink)
        elif name == 'archive':
            draw.rounded_rectangle((21, 25, 91, 87), 7, ink)
            for i in range(6):
                x = 57 if i % 2 else 45
                draw.rectangle((x, 25 + 8 * i, x + 10, 32 + 8 * i), tint)
        elif name == 'tasks':
            for i, level in enumerate([55, 28, 43]):
                draw.rounded_rectangle((23 + i * 25, level, 38 + i * 25, 85), 4, ink)
        elif name == 'calculator':
            draw.rounded_rectangle((25, 16, 87, 96), 8, ink)
            draw.rectangle((36, 29, 76, 43), tint)
            for x in (40, 56, 72):
                for y in (60, 78):
                    draw.ellipse((x - 5, y - 5, x + 5, y + 5), tint)
        elif name == 'apps':
            for x in (24, 62):
                for y in (24, 62):
                    draw.rounded_rectangle((x, y, x + 26, y + 26), 6, ink)
        elif name == 'software':
            draw.rounded_rectangle((35, 17, 77, 59), 16, outline=ink, width=8)
            draw.rounded_rectangle((21, 38, 91, 91), 8, ink)
            draw.line((56, 48, 56, 81), tint, 7)
            draw.line((40, 64, 72, 64), tint, 7)
        for size in (16, 28, 32, 48):
            tile = img.resize((size, size), Image.Resampling.LANCZOS)
            tile.save(folder / f'cordi-{name}_{size}x{size}.png')
            if size == 28:
                tile.save(folder / f'cordi-{name}.png')


def landscape():
    """Layer ridgelines, mist, moonlight and water without an image dependency."""
    width, height = 1600, 1000
    rng = random.Random(42)
    sky = Image.new('RGB', (width, height))
    draw = ImageDraw.Draw(sky)
    moon = (1030, 248)

    def gradient(top, bottom, a, b):
        for y in range(top, bottom):
            t = (y - top) / (bottom - top)
            rgb = tuple(round(lo + (hi - lo) * t) for lo, hi in zip(a, b))
            draw.line((0, y, width, y), rgb)

    def ridge(points, tint, rough, pine=0, shore=None):
        # Midpoint-displaced slopes stay continuous at the chosen peak positions.
        outline = []
        def subdivide(x1, y1, x2, y2):
            if x2 - x1 < 4:
                outline.append((x1, round(y1)))
                return
            x = (x1 + x2) // 2
            y = (y1 + y2) / 2 + rng.uniform(-1, 1) * rough * (x2 - x1) ** .66
            subdivide(x1, y1, x, y)
            subdivide(x, y, x2, y2)
        for left, right in zip(points, points[1:]):
            subdivide(*left, *right)
        outline.append(points[-1])
        bottom = height if shore is None else shore
        draw.polygon([*outline, (outline[-1][0], bottom), (outline[0][0], bottom)], tint)
        if pine:
            for x, y in outline:
                h = int(rng.uniform(.1, 1.) ** 2 * pine)
                if h < 5:
                    continue
                for step in (0, .18, .40, .54):
                    r = int(h * (.10 + .12 * step))
                    bottom = int(y - h * (.34 - step))
                    draw.polygon([(x - r, bottom), (x, int(y - h * (1 - step))), (x + r, bottom)], tint)

    gradient(0, 670, (12, 33, 55), (124, 200, 193))
    mask = Image.new('L', sky.size)
    ImageDraw.Draw(mask).ellipse((770, -70, 1440, 570), 92)
    sky.paste((193, 236, 207), mask=mask.filter(ImageFilter.GaussianBlur(190)))
    draw = ImageDraw.Draw(sky)
    for _ in range(160):
        x, y = rng.randrange(width), rng.randrange(310)
        draw.point((x, y), '#bfddd6')
    draw.ellipse((moon[0]-68, moon[1]-68, moon[0]+68, moon[1]+68), '#f6ecd0')
    for i in range(16):
        x, y = rng.randrange(600, 1550), rng.randrange(214, 350)
        draw.ellipse((x - rng.randrange(30, 185), y, x + rng.randrange(35, 120), y + 2), '#9fc8bf')
    ridge([(0, 288), (288, 421), (528, 270), (840, 514), (1126, 378), (1220, 406),
           (1450, 248), (1600, 396)], '#54989f', .86)
    ridge([(0, 433), (432, 510), (722, 375), (950, 575), (1324, 430), (1600, 564)],
          '#377684', .95)
    ridge([(0, 253), (184, 373), (455, 510), (654, 540), (968, 662), (1380, 515),
           (1600, 405)], '#295c6a', .67, 15)
    gradient(665, height, (108, 180, 177), (20, 68, 87))
    for _ in range(820):
        y = rng.randrange(666, 985)
        x = round(rng.gauss(moon[0], 25 + (y - 655) * .5))
        draw.line((x, y, x + rng.randint(4, 60), y), rng.choice(['#5da3a0', '#87bfaf', '#afd2b9']), 1)
    ridge([(0, 378), (340, 558), (590, 674), (765, 708), (828, 716)], '#18434d', .58, 28, 720)
    ridge([(1190, 695), (1360, 628), (1600, 475)], '#18434d', .42, 30, 699)
    ridge([(0, 516), (388, 760), (807, 862), (1100, 1110), (1600, 1120)], '#103440', .7, 43)
    ridge([(0, 1130), (853, 1080), (1190, 872), (1440, 712), (1600, 585)], '#103039', .64, 45)
    ridge([(0, 688), (339, 852), (760, 1060), (1600, 1120)], '#0b2531', .6, 77)
    ridge([(0, 1110), (1170, 1065), (1432, 870), (1600, 718)], '#0b2531', .5, 85)
    return sky


def prepare_wallpapers(desktop, source, directory):
    """Prepare the exact BGRX pixels the X11 root pixmap will need."""
    import zlib
    key = desktop.wallpaper_key(source)
    if not key:
        raise ValueError('bundled wallpaper exceeds the precomputation limit')
    directory.mkdir(parents=True, exist_ok=True)
    for width, height in desktop.MODES:
        pixels = desktop.fitted_wallpaper(source, width, height)
        asset = directory / f'{key}-{width}x{height}.z'
        asset.write_bytes(zlib.compress(pixels))
        if desktop.wallpaper_pixels(source, width, height, directory) != pixels:
            raise ValueError(f'incorrect wallpaper pixels for {width}x{height}')


if __name__ == '__main__':
    root = Path(sys.argv[1])
    controls(root)
    icons(root.parents[1] / 'icons')
    landscape().save(root / 'wall.png')
    if len(sys.argv) == 3:
        sys.path.insert(0, sys.argv[2])
        import cordi_desktop
        prepare_wallpapers(cordi_desktop, root / 'wall.png', Path(cordi_desktop.WALLPAPERS))
