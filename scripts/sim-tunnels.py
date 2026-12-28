#!/usr/bin/env python3
"""Real tunnels and bridges for the simulated drives, as a point every 20 m in server/build/sim-data/tunnels.txt.

The planner has to guess them from the terrain. The simulated car must not share that guess.
Data © OpenStreetMap contributors, ODbL. One request per box, from the public Overpass server.
"""
import json, math, pathlib, time, urllib.parse, urllib.request

# South, west, north, east: Oslo to Bergen, and Oslo to Trondheim in parts.
BOXES = [(59.6, 5.2, 61.3, 7.8), (59.6, 7.8, 61.3, 10.9), (59.8, 10.0, 61.3, 11.7), (61.3, 8.8, 62.5, 11.7), (62.5, 8.8, 63.6, 11.7)]
KINDS = '["highway"~"^(motorway|trunk|primary|secondary|tertiary|unclassified)(_link)?$"]'
points = set()
for box in BOXES:
    area = "(%s,%s,%s,%s)" % box
    query = f'[out:json][timeout:120];(way{KINDS}["tunnel"~"yes|avalanche"]{area};way{KINDS}["bridge"]{area};);out geom;'
    request = urllib.request.Request("https://overpass-api.de/api/interpreter", ("data=" + urllib.parse.quote(query)).encode(),
                                     {"User-Agent": "yabrp development (self-hosted route planner)"})
    ways = json.load(urllib.request.urlopen(request, timeout=180))["elements"]
    print(box, len(ways), "ways")
    for way in ways:
        line = [(p["lat"], p["lon"]) for p in way["geometry"]]
        for a, b in zip(line, line[1:]):
            metres = math.hypot((b[0] - a[0]) * 111195, (b[1] - a[1]) * 111195 * math.cos(math.radians(a[0])))
            parts = max(1, int(metres // 20))
            points |= {(round(a[0] + (b[0] - a[0]) * k / parts, 5), round(a[1] + (b[1] - a[1]) * k / parts, 5)) for k in range(parts + 1)}
    time.sleep(5)
file = pathlib.Path(__file__).parent.parent / "server/build/sim-data/tunnels.txt"
file.write_text("\n".join("%s %s" % p for p in sorted(points)))
print(len(points), "points in", file)
