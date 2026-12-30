"""Bytes of what the light and the night map of the app ask for, with gzip as the phone asks. Public map data only. usage: map-bytes.py"""
import json, urllib.request, gzip

V = "https://tiles.openfreemap.org/planet/20261227_080001_pt"
R = "https://tiles.openfreemap.org/natural_earth/ne2sr"
F = "https://tiles.openfreemap.org/fonts"


def size(url):
    req = urllib.request.Request(url, headers={"Accept-Encoding": "gzip", "User-Agent": "yabrp-measure"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return len(r.read())


def tiles(base, z, xs, ys, ext):
    return sum(size(f"{base}/{z}/{x}/{y}.{ext}") for x in xs for y in ys)


out = {}
out["light style"] = size("https://tiles.openfreemap.org/styles/liberty")
out["tilejson"] = size("https://tiles.openfreemap.org/planet")
out["sprite png @2x"] = size("https://tiles.openfreemap.org/sprites/ofm_f384/ofm@2x.png")
out["sprite json @2x"] = size("https://tiles.openfreemap.org/sprites/ofm_f384/ofm@2x.json")
# The home screen shows the world, about zoom 1.5: the tiles of zoom 1 and those of zoom 2 that it covers.
out["world vector z1 (4)"] = tiles(V, 1, range(2), range(2), "pbf")
out["world vector z2 (16)"] = tiles(V, 2, range(4), range(4), "pbf")
out["world raster z1 (4)"] = tiles(R, 1, range(2), range(2), "png")
out["world raster z2 (16)"] = tiles(R, 2, range(4), range(4), "png")
# The plan Oslo to Lillehammer, about zoom 7.7: vector tiles of zoom 7 around it. The raster layer ends at zoom 7.
out["plan vector z7 (12)"] = tiles(V, 7, range(66, 69), range(34, 38), "pbf")
for font in ["Noto Sans Regular", "Noto Sans Bold", "Noto Sans Italic"]:
    q = font.replace(" ", "%20")
    out[f"{font} 0-255"] = size(f"{F}/{q}/0-255.pbf")
    out[f"{font} 256-511"] = size(f"{F}/{q}/256-511.pbf")
# Scripts that the world labels of the light style ask for (seen in logcat on the phone): Ethiopic, Canadian syllabics, Cyrillic.
for rng in ["4608-4863", "5120-5375", "1024-1279"]:
    out[f"Noto Sans Regular {rng}"] = size(f"{F}/Noto%20Sans%20Regular/{rng}.pbf")
for k, v in out.items():
    print(f"{k:32} {v / 1024:8.1f} KB")

import math
def xy(lat, lon, z):
    n = 2 ** z
    return int((lon + 180) / 360 * n), int((1 - math.log(math.tan(math.radians(lat)) + 1 / math.cos(math.radians(lat))) / math.pi) / 2 * n)
for name, (lat, lon) in {"Oslo centre": (59.9139, 10.7522), "E6 at km 40": (60.25, 11.12)}.items():
    x, y = xy(lat, lon, 14)
    print(f"{name:32} z14 2x2 tiles {tiles(V, 14, range(x, x + 2), range(y, y + 2), 'pbf') / 1024:8.1f} KB")
