#!/usr/bin/env python3
"""Generate store artwork (original TV + cast-wave glyph) into docs/store/. Requires Pillow."""
from pathlib import Path
from PIL import Image, ImageDraw

BG, ACC = (18, 18, 18), (38, 166, 154)
OUT = Path(__file__).resolve().parent.parent / "docs" / "store"


def glyph(size, w, h, ox=0, oy=0):
    """TV outline with a stand and a signal wedge, drawn in a w x h box scaled to size."""
    img = Image.new("RGB", size, BG)
    d = ImageDraw.Draw(img)
    u = min(w, h) / 100.0
    cx, cy = ox + w / 2, oy + h / 2

    def r(x0, y0, x1, y1):
        return [cx + x0 * u, cy + y0 * u, cx + x1 * u, cy + y1 * u]

    d.rectangle(r(-38, -26, 38, 22), fill=ACC)
    d.rectangle(r(-33, -21, 33, 17), fill=BG)
    d.rectangle(r(-12, 28, 12, 31), fill=ACC)
    # cast waves, bottom-left corner of the screen
    for i, rad in enumerate((8, 16, 24)):
        box = r(-33 - rad + 0, 17 - rad, -33 + rad, 17 + rad)
        d.pieslice(box, 270, 360, fill=ACC if i == 0 else None, outline=ACC, width=max(1, int(2.2 * u)))
    d.polygon([(cx - 33 * u, cy + 17 * u), (cx - 33 * u, cy + 7 * u), (cx - 23 * u, cy + 17 * u)], fill=ACC)
    return img


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    glyph((512, 512), 512, 512).save(OUT / "icon-512.png")
    glyph((114, 114), 114, 114).save(OUT / "icon-114.png")
    glyph((320, 180), 320, 180).save(OUT / "banner-320x180.png")


if __name__ == "__main__":
    main()
