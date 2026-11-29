"""Export the original FlashTicket geometry to browser/provider assets.

Geometry coordinates are shared by SVG and raster output (Pillow, no font/SDK).
Run from any directory: python -I .github/scripts/build-brand-assets.py
"""
from pathlib import Path
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parents[2]
OUTPUT = ROOT / 'frontend/public/brand'
GOLD = '#cc9900'
CHARCOAL = '#1d1e22'

# Cùng primitives cho vector và raster; không trace lại icon stock.
SHAPES = [
    ('rounded_rect', (20, 48, 236, 208, 24), GOLD),
    ('ellipse', (4, 112, 36, 144), None),
    ('ellipse', (220, 112, 252, 144), None),
    ('polygon', ((70, 145), (74, 73), (111, 103)), CHARCOAL),
    ('polygon', ((145, 103), (182, 73), (186, 145)), CHARCOAL),
    ('ellipse', (66, 99, 190, 185), CHARCOAL),
    ('polygon', ((89, 133), (110, 137), (116, 151), (98, 147)), GOLD),
    ('polygon', ((140, 151), (146, 137), (167, 133), (158, 147)), GOLD),
]


def vector():
    elements = []
    for kind, coordinates, color in SHAPES:
        fill = color or '#000'
        if kind == 'rounded_rect':
            x1, y1, x2, y2, radius = coordinates
            elements.append(f'<rect x="{x1}" y="{y1}" width="{x2-x1}" height="{y2-y1}" rx="{radius}" fill="{fill}"/>')
        elif kind == 'ellipse':
            x1, y1, x2, y2 = coordinates
            elements.append(f'<ellipse cx="{(x1+x2)/2:g}" cy="{(y1+y2)/2:g}" rx="{(x2-x1)/2:g}" ry="{(y2-y1)/2:g}" fill="{fill}"/>')
        else:
            points = ' '.join(f'{x},{y}' for x, y in coordinates)
            elements.append(f'<polygon points="{points}" fill="{fill}"/>')
    # Hai notch là vùng alpha thật: mask chỉ ticket, không tô màu nền giả.
    return ('<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256" role="img" aria-labelledby="brand-title">\n'
            '<title id="brand-title">FlashTicket</title>\n'
            '<defs><mask id="ticket"><rect width="256" height="256" fill="#fff"/>'
            + ''.join(elements[1:3]) + '</mask></defs>\n'
            '<g mask="url(#ticket)">' + elements[0] + ''.join(elements[3:]) + '</g>\n</svg>\n')


def raster(size, opaque=False):
    scale = size * 4 / 256
    image = Image.new('RGBA', (size * 4, size * 4))
    draw = ImageDraw.Draw(image)
    for kind, coordinates, color in SHAPES:
        fill = color or (0, 0, 0, 0)
        if kind == 'polygon':
            draw.polygon([(round(x * scale), round(y * scale)) for x, y in coordinates], fill=fill)
        elif kind == 'rounded_rect':
            draw.rounded_rectangle([round(v * scale) for v in coordinates[:4]],
                                   radius=round(coordinates[4] * scale), fill=fill)
        else:
            draw.ellipse([round(v * scale) for v in coordinates], fill=fill)
    image = image.resize((size, size), Image.Resampling.LANCZOS)
    if opaque:
        background = Image.new('RGBA', image.size, '#ffffff')
        background.alpha_composite(image)
        return background.convert('RGB')
    return image


def build():
    OUTPUT.mkdir(parents=True, exist_ok=True)
    svg = vector()
    for name in ['flash-ticket-mark.svg', 'favicon.svg']:
        (OUTPUT / name).write_text(svg, encoding='utf-8', newline='\n')
    for name, size, opaque in [('flash-ticket-app-1024.png', 1024, False),
                               ('flash-ticket-google-120.png', 120, True),
                               ('favicon-32.png', 32, False), ('apple-touch-icon.png', 180, True)]:
        raster(size, opaque).save(OUTPUT / name, optimize=True)
    raster(256).save(OUTPUT / 'favicon.ico', sizes=[(16, 16), (32, 32), (48, 48)])
    print('FlashTicket: 7 deterministic brand assets exported.')


if __name__ == '__main__':
    build()
