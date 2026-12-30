#!/usr/bin/env python3
"""The contact sheet and the table of one walk, from out/results.json. usage: sheet.py <out folder>"""
import json
import os
import sys

out = sys.argv[1]
try:
    walk = json.load(open(os.path.join(out, "results.json")))
except FileNotFoundError:
    walk = {"job": os.path.basename(out), "seconds": 0, "steps": []}
steps = walk["steps"]

rows = [f"### {walk['job']}: {sum(s['status'] == 'pass' for s in steps)} of {len(steps)} steps passed in {walk['seconds'] // 60} min {walk['seconds'] % 60} s", "",
        "| # | Step | Result | s | Note |", "|---|---|---|---|---|"]
for i, s in enumerate(steps, 1):
    note = s["note"].replace("|", "/").replace("\n", " ")[:300]
    rows.append(f"| {i} | {s['step']} | {'ok' if s['status'] == 'pass' else '**FAIL**'} | {s['seconds']:.0f} | {note} |")
open(os.path.join(out, "table.md"), "w").write("\n".join(rows) + "\n")

try:
    from PIL import Image, ImageDraw
except ImportError:
    sys.exit("no Pillow, no contact sheet")

W, COLS, CAPTION = 240, 6, 34
pictures = []
for i, s in enumerate(steps, 1):
    try:
        image = Image.open(os.path.join(out, s["picture"])).convert("RGB")
    except Exception:  # noqa: BLE001 - a missing picture gets a grey square
        image = Image.new("RGB", (W, W * 2), (90, 90, 90))
    image.thumbnail((W, W * 2))
    pictures.append((i, s, image))
if not pictures:
    sys.exit(0)
high = max(p[2].height for p in pictures) + CAPTION
lines = (len(pictures) + COLS - 1) // COLS
sheet = Image.new("RGB", (COLS * (W + 8) + 8, lines * (high + 8) + 8), (255, 255, 255))
draw = ImageDraw.Draw(sheet)
for n, (i, s, image) in enumerate(pictures):
    x, y = 8 + (n % COLS) * (W + 8), 8 + (n // COLS) * (high + 8)
    sheet.paste(image, (x, y))
    colour = (0, 120, 0) if s["status"] == "pass" else (200, 0, 0)
    draw.rectangle([x, y + image.height, x + W, y + high], fill=colour)
    draw.text((x + 4, y + image.height + 2), f"{i}. {s['step'][:36]}", fill=(255, 255, 255))
    draw.text((x + 4, y + image.height + 17), f"{s['status']} · {s['seconds']:.0f} s", fill=(255, 255, 255))
sheet.save(os.path.join(out, "sheet.png"))
