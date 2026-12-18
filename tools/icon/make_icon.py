#!/usr/bin/env python3
"""Cut the chosen icon to Android launcher assets.

The mark: a browser globe sitting where a tie knot would, under a shirt collar,
with the tie blade hanging below it. Reads as a browser first - the globe with
its meridians is the oldest sign there is for one - and as the suit second.

Android composites an adaptive icon from a 108dp background and a 108dp
foreground, then lets the launcher mask the result to any shape, down to a 66dp
circle. So: globe, knot and blade all sit inside that circle (r=33 about the
centre); only the collar runs off the top, where losing corners costs nothing.

Writes a mirror of the Chromium res tree under ./out (or $ICON_OUT) to copy into
chrome/android/java/; touches nothing in the Chromium tree. Needs rsvg-convert.
make_logos.py cuts the in-app logos from the same art.
"""
import os
import subprocess

OUT = os.environ.get("ICON_OUT", os.path.join(os.path.dirname(os.path.abspath(__file__)), "out"))

NAVY = "#243049"
STRIPE = "#38466B"
CREAM = "#F2E7CE"
RED = "#8E2F26"
GOLD = "#E3B23C"

ADAPTIVE = {"mdpi": 108, "hdpi": 162, "xhdpi": 216, "xxhdpi": 324, "xxxhdpi": 432}
LEGACY = {"mdpi": 48, "hdpi": 72, "xhdpi": 96, "xxhdpi": 144, "xxxhdpi": 192}

GX, GY, GR = 54.0, 47.0, 15.0  # globe centre and radius


def globe(stroke_w=1.7):
    """A globe: meridians as nested ellipses, one equator. Cream on navy."""
    parts = [f'<circle cx="{GX}" cy="{GY}" r="{GR}" fill="{CREAM}"/>']
    for rx in (GR * 0.36, GR * 0.72):
        parts.append(
            f'<ellipse cx="{GX}" cy="{GY}" rx="{rx:.2f}" ry="{GR}" fill="none" '
            f'stroke="{NAVY}" stroke-width="{stroke_w}"/>'
        )
    parts.append(
        f'<line x1="{GX - GR}" y1="{GY}" x2="{GX + GR}" y2="{GY}" '
        f'stroke="{NAVY}" stroke-width="{stroke_w}"/>'
    )
    parts.append(
        f'<line x1="{GX - GR * 0.93}" y1="{GY - GR * 0.5}" x2="{GX + GR * 0.93}" '
        f'y2="{GY - GR * 0.5}" stroke="{NAVY}" stroke-width="{stroke_w * 0.8}"/>'
    )
    parts.append(
        f'<line x1="{GX - GR * 0.93}" y1="{GY + GR * 0.5}" x2="{GX + GR * 0.93}" '
        f'y2="{GY + GR * 0.5}" stroke="{NAVY}" stroke-width="{stroke_w * 0.8}"/>'
    )
    return "\n  ".join(parts)


# Collar runs off the top; its apex stops short of the globe so the two cream
# shapes stay separate.
COLLAR = "M22,0 L54,34 L86,0 Z"
# The blade starts under the globe and tapers to a point.
BLADE = "M46.5,59 L61.5,59 L62.5,76 L54,86 L45.5,76 Z"
# A sliver of tie between collar and globe, so the globe reads as the knot.
NECK = "M47,30 L61,30 L60,36 L48,36 Z"


def stripes(width=108, step=13.5, w=2.4):
    out, x = [], step / 2
    while x < width:
        if not 36 < x < 72:  # leave the middle clear for the mark
            out.append(
                f'<rect x="{x - w / 2:.2f}" y="0" width="{w}" height="{width}" fill="{STRIPE}"/>'
            )
        x += step
    return "\n  ".join(out)


BACKGROUND = f"""<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="0 0 108 108">
  <rect width="108" height="108" fill="{NAVY}"/>
  {stripes()}
</svg>
"""

FOREGROUND = f"""<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="0 0 108 108">
  <path d="{COLLAR}" fill="{CREAM}"/>
  <path d="{NECK}" fill="{RED}"/>
  <path d="{BLADE}" fill="{GOLD}"/>
  {globe()}
</svg>
"""

LEGACY_SVG = f"""<svg xmlns="http://www.w3.org/2000/svg" width="108" height="108" viewBox="0 0 108 108">
  <defs><clipPath id="r"><rect x="6" y="6" width="96" height="96" rx="21"/></clipPath></defs>
  <g clip-path="url(#r)">
    <rect x="6" y="6" width="96" height="96" fill="{NAVY}"/>
    {stripes()}
    <path d="M26,6 L54,34 L82,6 Z" fill="{CREAM}"/>
    <path d="{NECK}" fill="{RED}"/>
    <path d="{BLADE}" fill="{GOLD}"/>
    {globe()}
  </g>
</svg>
"""

# Themed icon: one colour, so the globe is drawn as an outline and the blade
# solid - a tinted silhouette of a filled globe would read as a blob.
THEMED = """<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="90dp"
    android:height="90dp"
    android:viewportWidth="90"
    android:viewportHeight="90">
    <group>
        <clip-path android:pathData="M27,27h36v36h-36z"/>
        <path
            android:pathData="M45,29m-10,0a10,10 0 1,0 20,0a10,10 0 1,0 -20,0M45,19L45,39M35,29L55,29"
            android:strokeColor="#000000"
            android:strokeWidth="2.6"
            android:fillColor="#00000000"/>
        <path
            android:pathData="M39.5,41L50.5,41L51.5,54L45,62L38.5,54Z"
            android:fillColor="#000000"/>
    </group>
</vector>
"""

IC_LAUNCHER = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android" >
    <background android:drawable="@mipmap/layered_app_icon_background"/>
    <foreground android:drawable="@mipmap/layered_app_icon"/>
    <monochrome android:drawable="@drawable/themed_app_icon"/>
</adaptive-icon>
"""


def inner(svg):
    return svg.split(">", 1)[1].rsplit("</svg>", 1)[0]


def render(svg_text, path, size):
    os.makedirs(OUT, exist_ok=True)
    src = os.path.join(OUT, "_tmp.svg")
    with open(src, "w") as fh:
        fh.write(svg_text)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    subprocess.run(
        ["rsvg-convert", "-w", str(size), "-h", str(size), "-o", path, src], check=True
    )


def main():
    base = os.path.join(OUT, "res_chromium_base")
    for d, size in ADAPTIVE.items():
        render(FOREGROUND, f"{base}/mipmap-{d}/layered_app_icon.png", size)
        render(BACKGROUND, f"{base}/mipmap-{d}/layered_app_icon_background.png", size)
    for d, size in LEGACY.items():
        render(LEGACY_SVG, f"{base}/mipmap-{d}/app_icon.png", size)

    os.makedirs(f"{base}/drawable", exist_ok=True)
    with open(f"{base}/drawable/themed_app_icon.xml", "w") as fh:
        fh.write(THEMED)
    d = os.path.join(OUT, "res_base", "drawable")
    os.makedirs(d, exist_ok=True)
    with open(os.path.join(d, "ic_launcher.xml"), "w") as fh:
        fh.write(IC_LAUNCHER)

    art = inner(BACKGROUND) + inner(FOREGROUND)
    preview = f"""<svg xmlns="http://www.w3.org/2000/svg" width="460" height="170" viewBox="0 0 460 170">
  <rect width="460" height="170" fill="#0A0A0B"/>
  <defs>
    <clipPath id="sq"><rect x="24" y="31" width="108" height="108" rx="24"/></clipPath>
    <clipPath id="ci"><circle cx="230" cy="85" r="36"/></clipPath>
    <clipPath id="sm"><circle cx="372" cy="85" r="24"/></clipPath>
  </defs>
  <g clip-path="url(#sq)"><g transform="translate(24,31)">{art}</g></g>
  <g clip-path="url(#ci)"><g transform="translate(176,31)">{art}</g></g>
  <g clip-path="url(#sm)"><g transform="translate(348,61)"><g transform="scale(0.444)">{art}</g></g></g>
</svg>"""
    src = os.path.join(OUT, "_prev.svg")
    with open(src, "w") as fh:
        fh.write(preview)
    subprocess.run(
        ["rsvg-convert", "-w", "920", "-o", os.path.join(OUT, "preview.png"), src],
        check=True,
    )
    print("assets under", base)


if __name__ == "__main__":
    main()
