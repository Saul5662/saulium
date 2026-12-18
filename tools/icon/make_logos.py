#!/usr/bin/env python3
"""Cut the in-app product logos from the launcher mark in make_icon.py.

fre_product_logo   first-run and About logo (square, upstream sizes).
product_logo_name  mark + wordmark, used on the lightweight first-run terms
                   screen and the payment sheet. Upstream bakes the word
                   "Chromium" into this image, so no string pass can fix it.
Sizes match upstream's PNGs per density exactly, so layouts do not shift.
"""
import importlib.util
import os
import subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("mi", os.path.join(HERE, "make_icon.py"))
mi = importlib.util.module_from_spec(spec)
spec.loader.exec_module(mi)

OUT = os.path.join(mi.OUT, "res_chromium_logos", "drawable-{}")
SMALL = {"mdpi": 24, "hdpi": 36, "xhdpi": 48, "xxhdpi": 72, "xxxhdpi": 96}
FRE = {"mdpi": 130, "hdpi": 194, "xhdpi": 260, "xxhdpi": 390, "xxxhdpi": 520}
NAME = {"mdpi": (103, 21), "hdpi": (155, 32), "xhdpi": (206, 42),
        "xxhdpi": (309, 63), "xxxhdpi": (412, 84)}
WORD = "#3C4043"  # upstream's wordmark grey


def render(svg, path, w, h):
    os.makedirs(mi.OUT, exist_ok=True)
    tmp = os.path.join(mi.OUT, "_logo.svg")
    with open(tmp, "w") as fh:
        fh.write(svg)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    subprocess.run(["rsvg-convert", "-w", str(w), "-h", str(h), "-o", path, tmp], check=True)


def wordmark_svg():
    # 103x21 design units = mdpi; the mark is 21 high, the word follows it.
    mark = mi.inner(mi.LEGACY_SVG)
    return f"""<svg xmlns="http://www.w3.org/2000/svg" width="103" height="21" viewBox="0 0 103 21">
  <g transform="scale({21 / 108})">{mark}</g>
  <text x="26" y="15.6" font-family="Roboto, 'Google Sans', sans-serif" font-size="15"
        font-weight="500" fill="{WORD}" letter-spacing="0.2">Saulium</text>
</svg>"""


def main():
    for d, s in FRE.items():
        render(mi.LEGACY_SVG, os.path.join(OUT.format(d), "fre_product_logo.png"), s, s)
    svg = wordmark_svg()
    for d, (w, h) in NAME.items():
        render(svg, os.path.join(OUT.format(d), "product_logo_name.png"), w, h)
    # chrome/android/java/res/drawable-*/chrome_logo_blue.png (24dp; also
    # backs chrome_logo_24dp.xml).
    for d, s in SMALL.items():
        render(mi.LEGACY_SVG, os.path.join(OUT.format(d), "chrome_logo_blue.png"), s, s)
    render(svg.replace('width="103" height="21"', 'width="412" height="84"'),
           os.path.join(mi.OUT, "preview_wordmark.png"), 412, 84)


if __name__ == "__main__":
    main()
