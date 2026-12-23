#!/usr/bin/env python3
"""The launcher icon, drawn once and written both as SVG (store icon, previews) and as Android vector drawables.

  make.py sheet <out.svg>          the old and the new icon side by side, as a launcher shows them
  make.py apply soft <res dir>     ic_launcher_background / _foreground / _monochrome .xml
  make.py png soft <res dir>       mipmap-*dpi/ic_launcher.png and ic_launcher_round.png (needs rsvg-convert)
  make.py store soft <out.svg>     the full square picture (the 512 px store icon is rendered from it)

Everything lives on the 108 x 108 canvas of an adaptive icon; a launcher shows the middle 72 x 72 behind its mask.
The launcher icon itself is the adaptive one (background, foreground and a one-colour layer that Android 13+ tints
with the wallpaper's colours); the PNGs are what is shown where adaptive icons are not understood.
"""
import math
import subprocess
import sys

C = 54.0


def f(x):
    s = ('%.2f' % x).rstrip('0').rstrip('.')
    return '0' if s in ('-0', '') else s


def circ(cx, cy, r):
    return f"M{f(cx - r)},{f(cy)}a{f(r)},{f(r)} 0 1,0 {f(2 * r)},0a{f(r)},{f(r)} 0 1,0 {f(-2 * r)},0z"


def pol(r, deg, cx=C, cy=C):
    """A point r from the centre; 0 degrees is up, clockwise on screen."""
    a = math.radians(deg)
    return cx + r * math.sin(a), cy - r * math.cos(a)


def el(d, fill=None, stroke=None, sw=0.0, cap='butt', join='miter', fa=1.0, sa=1.0):
    return dict(d=d, fill=fill, stroke=stroke, sw=sw, cap=cap, join=join, fa=fa, sa=sa)


def lin(x1, y1, x2, y2, *stops):
    return ('lin', x1, y1, x2, y2, stops)


def rad(cx, cy, r, *stops):
    return ('rad', cx, cy, r, stops)


FULL = "M0,0h108v108h-108z"


def brackets(lo, hi, arm, r):
    return [
        f"M{f(lo)},{f(lo + arm)}V{f(lo + r)}a{f(r)},{f(r)} 0 0,1 {f(r)},{f(-r)}H{f(lo + arm)}",
        f"M{f(hi - arm)},{f(lo)}H{f(hi - r)}a{f(r)},{f(r)} 0 0,1 {f(r)},{f(r)}V{f(lo + arm)}",
        f"M{f(hi)},{f(hi - arm)}V{f(hi - r)}a{f(r)},{f(r)} 0 0,1 {f(-r)},{f(r)}H{f(hi - arm)}",
        f"M{f(lo + arm)},{f(hi)}H{f(lo + r)}a{f(r)},{f(r)} 0 0,1 {f(-r)},{f(-r)}V{f(hi - arm)}",
    ]


def rrect(x, y, w, h, r):
    return (f"M{f(x + r)},{f(y)}h{f(w - 2 * r)}a{f(r)},{f(r)} 0 0,1 {f(r)},{f(r)}v{f(h - 2 * r)}a{f(r)},{f(r)} 0 0,1 {f(-r)},{f(r)}"
            f"h{f(-(w - 2 * r))}a{f(r)},{f(r)} 0 0,1 {f(-r)},{f(-r)}v{f(-(h - 2 * r))}a{f(r)},{f(r)} 0 0,1 {f(r)},{f(-r)}z")


def marks(lo, hi, arm, r, sw, ink):
    return [el(d, stroke=ink, sw=sw, cap='round', join='round') for d in brackets(lo, hi, arm, r)]


def square(size, r):
    return rrect(C - size / 2, C - size / 2, size, size, r)


# Four focus brackets round a square, as the app has had it from the start, with rounded ends and corners.
def soft():
    """White on charcoal."""
    bg = [el(FULL, lin(0, 0, 108, 108, (0, '#2A2A31'), (1, '#141417')))]
    fg = marks(31.5, 76.5, 12.5, 7.0, 5.0, '#FFFFFF') + [el(square(16.5, 4.6), '#FFFFFF')]
    return bg, fg, fg


def current():
    bg = [el(FULL, '#1B1B1F')]
    fg = [el("M30,30h16v5h-11v11h-5zM62,30h16v16h-5v-11h-11zM30,62h5v11h11v5h-16zM73,62h5v16h-16v-5h11z", '#FFFFFF'),
          el("M46,46h16v16h-16z", '#FFFFFF')]
    return bg, fg, fg


ICONS = {'soft': soft}
TITLES = {'soft': 'Rounded'}


# ------------------------------------------------------------------ SVG
def svg_parts(els, prefix, tint=None):
    defs, body = [], []
    for n, e in enumerate(els):
        def paint(p, kind):
            if p is None:
                return 'none'
            if tint is not None:
                return tint
            if isinstance(p, str):
                return p
            gid = f"{prefix}{kind}{n}"
            stops = ''.join(f'<stop offset="{f(o)}" stop-color="{c}"/>' for o, c in p[-1])
            if p[0] == 'lin':
                defs.append(f'<linearGradient id="{gid}" gradientUnits="userSpaceOnUse" x1="{f(p[1])}" y1="{f(p[2])}" x2="{f(p[3])}" y2="{f(p[4])}">{stops}</linearGradient>')
            else:
                defs.append(f'<radialGradient id="{gid}" gradientUnits="userSpaceOnUse" cx="{f(p[1])}" cy="{f(p[2])}" r="{f(p[3])}">{stops}</radialGradient>')
            return f"url(#{gid})"
        a = f'<path d="{e["d"]}" fill="{paint(e["fill"], "f")}"'
        if e['fill'] is not None and e['fa'] != 1.0:
            a += f' fill-opacity="{f(e["fa"])}"'
        if e['stroke'] is not None:
            a += f' stroke="{paint(e["stroke"], "s")}" stroke-width="{f(e["sw"])}" stroke-linecap="{e["cap"]}" stroke-linejoin="{e["join"]}"'
            if e['sa'] != 1.0:
                a += f' stroke-opacity="{f(e["sa"])}"'
        body.append(a + '/>')
    return ''.join(defs), ''.join(body)


def store_svg(name):
    bg, fg, _ = ICONS[name]()
    d1, b1 = svg_parts(bg, 'b')
    d2, b2 = svg_parts(fg, 'f')
    # The store picture is the square a launcher would mask: the middle 72 of the 108.
    return f'<svg xmlns="http://www.w3.org/2000/svg" width="512" height="512" viewBox="18 18 72 72"><defs>{d1}{d2}</defs>{b1}{b2}</svg>\n'


DENSITIES = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}


def legacy_svg(name, round_):
    """The icon with its shape baked in, on the 48 x 48 of a classic launcher icon (2 of margin on every side)."""
    bg, fg, _ = ICONS[name]()
    d1, b1 = svg_parts(bg, 'b')
    d2, b2 = svg_parts(fg, 'f')
    clip = '<circle cx="54" cy="54" r="36"/>' if round_ else '<rect x="18" y="18" width="72" height="72" rx="17" ry="17"/>'
    return (f'<svg xmlns="http://www.w3.org/2000/svg" width="48" height="48" viewBox="0 0 48 48"><defs>{d1}{d2}<clipPath id="shape">{clip}</clipPath></defs>'
            f'<g transform="translate(2 2) scale({f(44 / 72)}) translate(-18 -18)"><g clip-path="url(#shape)">{b1}{b2}</g></g></svg>\n')


def write_pngs(name, res):
    for density, px in DENSITIES.items():
        for file, round_ in (('ic_launcher.png', False), ('ic_launcher_round.png', True)):
            subprocess.run(['rsvg-convert', '-w', str(px), '-h', str(px), '-o', f"{res}/mipmap-{density}/{file}"],
                           input=legacy_svg(name, round_).encode(), check=True)


def sheet_svg():
    names = ['now'] + list(ICONS)
    col, left, top = 232, 40, 70
    W, Hh = left * 2 + col * len(names), 1010
    defs = ['<clipPath id="round"><circle cx="54" cy="54" r="36"/></clipPath>',
            '<clipPath id="soft"><rect x="18" y="18" width="72" height="72" rx="17" ry="17"/></clipPath>',
            '<linearGradient id="wall" x1="0" y1="0" x2="1" y2="1"><stop offset="0" stop-color="#3C5A78"/><stop offset="0.5" stop-color="#7A5C86"/><stop offset="1" stop-color="#D98F6A"/></linearGradient>']
    out = []
    out.append(f'<rect width="{W}" height="{Hh}" fill="#15171C"/>')
    rows = [(top + 40, 200, 'round', 'Round'), (top + 280, 200, 'soft', 'Rounded square')]
    for i, nm in enumerate(names):
        bg, fg, mono = current() if nm == 'now' else ICONS[nm]()
        x = left + col * i
        title = 'Now' if nm == 'now' else TITLES[nm]
        out.append(f'<text x="{x + col / 2}" y="{top}" font-family="DejaVu Sans, sans-serif" font-size="22" font-weight="bold" fill="#FFFFFF" text-anchor="middle">{title}</text>')
        d1, b1 = svg_parts(bg, f'{nm}b')
        d2, b2 = svg_parts(fg, f'{nm}f')
        defs += [d1, d2]
        for y, size, clip, _ in rows:
            out.append(f'<svg x="{x + (col - size) / 2}" y="{y}" width="{size}" height="{size}" viewBox="18 18 72 72"><g clip-path="url(#{clip})">{b1}{b2}</g></svg>')
        # Themed (one colour, as Android 13+ tints it): light and dark.
        y = top + 520
        for k, (back, ink) in enumerate((('#D3E4FF', '#0B1D36'), ('#2A3442', '#D3E4FF'))):
            _, bm = svg_parts(mono, f'{nm}m{k}', tint=ink)
            sx = x + col / 2 - 105 + k * 110
            out.append(f'<svg x="{sx}" y="{y}" width="100" height="100" viewBox="18 18 72 72"><g clip-path="url(#round)"><rect x="18" y="18" width="72" height="72" fill="{back}"/>{bm}</g></svg>')
        # Small, on a wallpaper: the size it has on a home screen.
        y = top + 660
        out.append(f'<rect x="{x + 15}" y="{y}" width="{col - 30}" height="230" rx="18" fill="url(#wall)"/>')
        for k, size in enumerate((96, 56)):
            sx = x + col / 2 - 90 + k * 115
            out.append(f'<svg x="{sx}" y="{y + 115 - size / 2}" width="{size}" height="{size}" viewBox="18 18 72 72"><g clip-path="url(#round)">{b1}{b2}</g></svg>')
    for yy, label in ((top + 30, 'Round mask'), (top + 270, 'Rounded square mask'), (top + 510, 'Themed (Android 13+), light and dark'), (top + 650, 'On a home screen')):
        out.append(f'<text x="{left}" y="{yy}" font-family="DejaVu Sans, sans-serif" font-size="14" fill="#9AA3B2">{label}</text>')
    return f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{Hh}" viewBox="0 0 {W} {Hh}"><defs>{"".join(defs)}</defs>{"".join(out)}</svg>\n'


# ------------------------------------------------------------------ Android vector drawable
def argb(c, alpha=1.0):
    c = c.lstrip('#')
    return '#%02X%s' % (round(alpha * 255), c.upper())


def vector_xml(els, note):
    out = ['<?xml version="1.0" encoding="utf-8"?>', f'<!-- {note}. Written by tools/icon/make.py: change it there. -->',
           '<vector xmlns:android="http://schemas.android.com/apk/res/android"', '    xmlns:aapt="http://schemas.android.com/aapt"',
           '    android:width="108dp"', '    android:height="108dp"', '    android:viewportWidth="108"', '    android:viewportHeight="108">']
    for e in els:
        attrs = [f'android:pathData="{e["d"]}"']
        inner = []

        def paint(p, attr, alpha):
            if p is None:
                return
            if isinstance(p, str):
                attrs.append(f'android:{attr}="{argb(p, alpha)}"')
                return
            items = ''.join(f'\n                <item android:offset="{f(o)}" android:color="{argb(c, alpha)}" />' for o, c in p[-1])
            if p[0] == 'lin':
                g = f'android:type="linear" android:startX="{f(p[1])}" android:startY="{f(p[2])}" android:endX="{f(p[3])}" android:endY="{f(p[4])}"'
            else:
                g = f'android:type="radial" android:centerX="{f(p[1])}" android:centerY="{f(p[2])}" android:gradientRadius="{f(p[3])}"'
            inner.append(f'        <aapt:attr name="android:{attr}">\n            <gradient {g}>{items}\n            </gradient>\n        </aapt:attr>')
        paint(e['fill'], 'fillColor', e['fa'])
        if e['stroke'] is not None:
            paint(e['stroke'], 'strokeColor', e['sa'])
            attrs.append(f'android:strokeWidth="{f(e["sw"])}"')
            if e['cap'] != 'butt':
                attrs.append(f'android:strokeLineCap="{e["cap"]}"')
            if e['join'] != 'miter':
                attrs.append(f'android:strokeLineJoin="{e["join"]}"')
        head = '    <path\n        ' + '\n        '.join(attrs)
        out.append(head + ((' >\n' + '\n'.join(inner) + '\n    </path>') if inner else ' />'))
    out.append('</vector>')
    return '\n'.join(out) + '\n'


def main(argv):
    if len(argv) == 3 and argv[1] == 'sheet':
        open(argv[2], 'w').write(sheet_svg())
    elif len(argv) == 4 and argv[1] == 'store' and argv[2] in ICONS:
        open(argv[3], 'w').write(store_svg(argv[2]))
    elif len(argv) == 4 and argv[1] == 'png' and argv[2] in ICONS:
        write_pngs(argv[2], argv[3])
    elif len(argv) == 4 and argv[1] == 'apply' and argv[2] in ICONS:
        bg, fg, mono = ICONS[argv[2]]()
        for name, els in (('background', bg), ('foreground', fg), ('monochrome', mono)):
            open(f"{argv[3]}/drawable/ic_launcher_{name}.xml", 'w').write(vector_xml(els, f"Launcher icon, {name} ({argv[2]})"))
    else:
        sys.exit(__doc__)


if __name__ == '__main__':
    main(sys.argv)
