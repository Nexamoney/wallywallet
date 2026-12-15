"""Recolor the purple parts of Wally's launcher icon to another hue, keeping the gold mark.
usage: tint.py <src res dir> <dst res dir> <target hue degrees>

How purple a pixel is: how much its blue exceeds its green (the gold, beige and cream parts have less blue than green).  Each pixel is
blended toward the same pixel with the target hue by that amount, so the purple-to-gold gradient fades smoothly instead of passing
through other hues."""
import sys, os, colorsys
from PIL import Image
src, dst, target = sys.argv[1], sys.argv[2], float(sys.argv[3]) / 360.0
FULL = 30  # blue exceeding green by this much (of 255) is fully recolored

def tint(im):
    im = im.convert("RGBA")
    px = im.load()
    for y in range(im.height):
        for x in range(im.width):
            r, g, b, a = px[x, y]
            w = min(1.0, max(0.0, (b - g) / FULL))
            if w == 0: continue
            h, s, v = colorsys.rgb_to_hsv(r / 255, g / 255, b / 255)
            nr, ng, nb = colorsys.hsv_to_rgb(target, s, v)
            px[x, y] = (round(r + (nr * 255 - r) * w), round(g + (ng * 255 - g) * w), round(b + (nb * 255 - b) * w), a)
    return im

for d in sorted(os.listdir(src)):
    if not d.startswith("mipmap-") or "anydpi" in d: continue
    for f in sorted(os.listdir(os.path.join(src, d))):
        if not f.startswith("icon2024a"): continue
        os.makedirs(os.path.join(dst, d), exist_ok=True)
        tint(Image.open(os.path.join(src, d, f))).save(os.path.join(dst, d, f), "WEBP", lossless=True)
