#!/usr/bin/python3
"""Generate small, legible window controls and the built-in wallpaper."""
from pathlib import Path
import sys
from PIL import Image, ImageDraw, ImageFont

theme = Path(sys.argv[1])
(theme / 'taskbar').mkdir(exist_ok=True)


def pixmap(path, img, palette):
    w, h = img.size
    keys = 'abcdefghijk'
    lines = [f'{w} {h} {len(palette)} 1']
    lines += [f'{key} c {color}' for key, color in zip(keys, palette)]
    lines += [''.join(keys[img.getpixel((x, y))] for x in range(w)) for y in range(h)]
    text = ',\n'.join(f'"{line}"' for line in lines)
    path.write_text(f'/* XPM */\nstatic char *art[] = {{\n{text}}};\n')


for state, bg, fg in [('A', '#234351', '#D4EFE9'), ('I', '#26383F', '#A2B6BC'), ('O', '#315961', '#FFFFFF')]:
    for name in ('close', 'minimize', 'maximize', 'restore'):
        pair = Image.new('L', (36, 62))
        draw = ImageDraw.Draw(pair)
        for y in [0, 31]:
            if y:
                draw.rectangle((0, 31, 35, 61), fill=2)
                y += 1
            if name == 'close':
                draw.line((13, y + 10, 23, y + 20), 1, 2)
                draw.line((13, y + 20, 23, y + 10), 1, 2)
            elif name == 'minimize':
                draw.line((12, y + 19, 24, y + 19), 1, 2)
            elif name == 'maximize':
                draw.rectangle((12, y + 9, 24, y + 21), outline=1, width=2)
            else:
                draw.rectangle((15, y + 9, 24, y + 18), outline=1, width=2)
                draw.rectangle((12, y + 12, 21, y + 21), fill=0, outline=1, width=2)
        pixmap(theme / f'{name}{state}.xpm', pair, [bg, '#FFAD94' if name == 'close' else fg, '#1E313B'])

logo = Image.new('L', (44, 30))
paint = ImageDraw.Draw(logo)
for i in (2, 1, 0):
    mid = 9 + i * 5
    paint.polygon([(10, mid), (22, mid - 6), (34, mid), (22, mid + 6)], 1 + i)
for name in ['icewm', 'start', 'linux']:
    pixmap(theme / 'taskbar' / f'{name}.xpm', logo, ['#102129', '#8BEBCA', '#46B597', '#337F71'])

wall = Image.new('RGB', (1024, 640))
paint = ImageDraw.Draw(wall)
for y in range(640):
    paint.line((0, y, 1024, y), (16 + y // 135, 33 + y // 44, 43 + y // 90))
for i in range(24):
    r = 304 + i * 14
    paint.line([(1000 - r, 565), (1000, 565 - r // 2), (1000 + r, 565),
                (1000, 565 + r // 2), (1000 - r, 565)], (27, 66, 72), 1)
font = ImageFont.truetype('/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf', 14)
paint.text((25, 19), 'CordiHost', fill='#88DCC4', font=font)
wall.save(theme / 'wall.png')
