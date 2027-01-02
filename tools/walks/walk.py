#!/usr/bin/env python3
"""One walk of the app on an emulator, driven from outside with adb and UiAutomator. See tools/walks/README.md.

usage: walk.py <job> <out folder>
Environment: WALK_NEW_APK, WALK_OLD_APK, WALK_SERVER_DIST. adb must reach exactly one emulator.

Each step checks what can fail and keeps a picture. out/results.json, out/table.md and out/sheet.png sum it up.
"""
import json
import math
import os
import random
import re
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
import traceback
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
PACKAGE = "com.example.evplanner.temporary"
ACTIVITY = PACKAGE + "/yabrp.android.MainActivity"
PORT, LINE_PORT = 8099, 8098
CODE = "made-up-code-for-tests"
# Where the trip starts: 1.7 km south of the made-up charger at 63.4 N 10.5 E, on the way to Trondheim (fake).
START = (63.385, 10.50)
START_BATTERY = 12
# Words that may never show while the car stands at a planned charger without values.
FALSE_PAGES = ["Not enough battery", "Arrive with only", "Did you charge", "Find a charger before"]


class Failed(Exception):
    pass


def run(*args, timeout=60, check=False):
    done = subprocess.run(args, capture_output=True, text=True, timeout=timeout, stdin=subprocess.DEVNULL)
    if check and done.returncode:
        raise Failed(f"{' '.join(args[:4])}: {(done.stderr or done.stdout).strip()[:300]}")
    return done.stdout


def adb(*args, timeout=60, check=False):
    return run("adb", *args, timeout=timeout, check=check)


def sh(*args, timeout=60):
    return adb("shell", *args, timeout=timeout)


# ---- The screen


class Node:
    def __init__(self, attrs, box=None, row=None):
        # The nearest list around it that scrolls up and down, and the one that scrolls to the side.
        self.box, self.row = box, row
        self.text = attrs.get("text", "")
        self.desc = attrs.get("content-desc", "")
        self.kind = attrs.get("class", "").split(".")[-1]
        b = list(map(int, re.findall(r"\d+", attrs.get("bounds", "[0,0][0,0]"))))
        self.bounds = b if len(b) == 4 else [0, 0, 0, 0]
        self.scrollable = attrs.get("scrollable") == "true"
        self.checked = attrs.get("checked") == "true"
        self.selected = attrs.get("selected") == "true"
        self.clickable = attrs.get("clickable") == "true"

    @property
    def words(self):
        return self.text or self.desc

    @property
    def centre(self):
        return (self.bounds[0] + self.bounds[2]) // 2, (self.bounds[1] + self.bounds[3]) // 2


class Screen:
    def __init__(self, xml):
        self.xml = xml
        self.nodes = []
        try:
            root = ET.fromstring(xml)
        except ET.ParseError:
            return

        def walk(element, box, row):
            for child in element:
                if child.tag != "node":
                    continue
                node = Node(child.attrib, box, row)
                self.nodes.append(node)
                if node.scrollable:
                    if node.kind == "HorizontalScrollView":
                        walk(child, box, node.bounds)
                    else:
                        walk(child, node.bounds, row)
                else:
                    walk(child, box, row)

        walk(root, None, None)

    def all_words(self):
        return [n.words for n in self.nodes if n.words]

    def find(self, text, exact=False):
        for n in self.nodes:
            for w in (n.text, n.desc):
                if w and (w == text if exact else text.lower() in w.lower()):
                    return n
        return None

    def has(self, *texts):
        return any(self.find(t) for t in texts)

    def fields(self):
        return [n for n in self.nodes if n.kind == "EditText"]


def dump():
    for _ in range(4):
        xml = adb("exec-out", "sh", "-c", "uiautomator dump /sdcard/w.xml >/dev/null 2>&1; cat /sdcard/w.xml; rm -f /sdcard/w.xml", timeout=40)
        if "<hierarchy" in xml:
            screen = Screen(xml)
            global _size
            # The size as the app sees it, also in landscape.
            if screen.nodes and screen.nodes[0].bounds[2] > 0:
                _size = (screen.nodes[0].bounds[2], screen.nodes[0].bounds[3])
            return screen
        time.sleep(1)
    return Screen("")


def slider(screen):
    """The slider below the words "Battery now"."""
    label = screen.find("Battery now", exact=True)
    if not label:
        return None
    below = [n for n in screen.nodes if n.bounds[1] >= label.bounds[3] - 2 and n.kind == "SeekBar" and 50 < n.bounds[3] - n.bounds[1] < 200]
    return min(below, key=lambda n: n.bounds[1]) if below else None


TRACE = []


def trace(name, screen=None):
    """A picture between steps, to see what a step did."""
    if TRACE:
        path = os.path.join(TRACE[0], f"{len(os.listdir(TRACE[0])):03d}-{name}")
        with open(path + ".png", "wb") as f:
            f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout)
        if screen:
            with open(path + ".xml", "w") as f:
                f.write(screen.xml)


def tap_xy(x, y):
    sh("input", "tap", str(x), str(y))


def tap(text, exact=False, screen=None):
    node = (screen or dump()).find(text, exact)
    if node:
        tap_xy(*node.centre)
    return node is not None


def wait_for(text, seconds=30, *also):
    end = time.time() + seconds
    while True:
        screen = dump()
        if screen.has(text, *also):
            return screen
        if time.time() > end:
            raise Failed(f"not on the screen after {seconds} s: {' or '.join((text,) + also)}")
        time.sleep(1)


def need_tap(text, seconds=30, exact=False):
    screen = wait_for(text, seconds)
    tap(text, exact, screen)
    return screen


def type_text(text):
    sh("input", "text", text.replace(" ", "%s"))


def scroll_to(text, seconds=40, up=True, find=None):
    """Swipes the sheet, its list and the rows in it until the text shows: down the list, then back. [find] can pick another node."""
    end = time.time() + seconds
    last, rows_tried, raised, stuck = None, set(), None, 0
    find = find or (lambda screen: screen.find(text))
    while time.time() < end:
        screen = dump()
        size = screen_size()
        node = find(screen)
        trace("scroll", screen)
        if node:
            x, y = node.centre
            box = node.box or [0, 0, size[0], size[1] - 40]
            row = node.row or [0, 0, size[0], size[1]]
            # Well inside its list, or the tap goes to what lies over the edge.
            down_ok = box[1] + 10 < y < box[3] - 10 and node.bounds[3] <= box[3] + 2
            side_ok = row[0] < x < row[2] and node.bounds[2] <= row[2] + 2 and node.bounds[2] > node.bounds[0]
            if down_ok and side_ok:
                return screen
            if down_ok:
                swipe_row(row)
                continue
            if node.box and node.box[3] - node.box[1] > 60:
                # In sight but over the edge of a small list: just as far as it needs to the middle, slowly.
                middle = (box[1] + box[3]) // 2
                # A drag moves the list only after the touch slop of 8 dp, so the finger goes that much farther.
                slop = 8 * int(os.environ.get("WALK_DENSITY", "320")) // 160
                need = y - middle + (slop if y > middle else -slop)
                need = max(-(box[3] - box[1] - 20), min(box[3] - box[1] - 20, need))
                start = box[3] - 10 if need > 0 else box[1] + 10
                sh("input", "swipe", str(x), str(start), str(x), str(start - need), "1000")
                time.sleep(1)
                continue
        # A row that scrolls to the side shows only what fits. Once each.
        rows = [n for n in screen.nodes if n.kind == "HorizontalScrollView" and n.box and n.box[1] <= n.bounds[1] and n.bounds[3] <= n.box[3]]
        fresh = [r for r in rows if tuple(m.words for m in screen.nodes if m.row == r.bounds) not in rows_tried]
        if fresh and not node:
            r = fresh[0]
            rows_tried.add(tuple(m.words for m in screen.nodes if m.row == r.bounds))
            swipe_row(r.bounds)
            continue
        handle = screen.find("Height of the panel", exact=True)
        lists = sorted((n for n in screen.nodes if n.scrollable and n.kind != "HorizontalScrollView"), key=lambda n: (n.bounds[3] - n.bounds[1]) * (n.bounds[2] - n.bounds[0]))
        # Beside the map in landscape the sheet stops below the turn card, so once it stayed put the list scrolls.
        if handle and handle.centre[1] > size[1] * 0.3 and handle.centre != raised:
            # The sheet first goes up to its full height, slowly, so that it stays there.
            x, y = raised = handle.centre
            sh("input", "swipe", str(x), str(y), str(x), str(int(size[1] * 0.08)), "900")
        else:
            b = (node.box if node and node.box else None) or (lists[-1].bounds if lists else [0, int(size[1] * 0.2), size[0], int(size[1] * 0.9)])
            # The end of the list: what it shows stays the same. Once can be a swipe that did not take, so twice.
            seen = tuple(n.words for n in screen.nodes if n.words and b[1] <= n.bounds[1] and n.bounds[3] <= b[3])
            stuck = stuck + 1 if seen == last else 0
            if stuck >= 2:
                up, stuck = not up, 0
            last = seen
            x = (b[0] + b[2]) // 2
            # Most of the list in one swipe, slowly, so that it does not fling. The finger may go on past a small list in landscape,
            # which then still moves a third of the screen.
            top, bottom = b[1] + (b[3] - b[1]) // 8, b[3] - (b[3] - b[1]) // 8
            far = max(bottom - top, size[1] // 3)
            if up:
                sh("input", "swipe", str(x), str(bottom), str(x), str(max(10, bottom - far)), "1000")
            else:
                sh("input", "swipe", str(x), str(top), str(x), str(min(size[1] - 10, top + far)), "1000")
        time.sleep(1)
    raise Failed(f"not found by scrolling: {text}")


def swipe_row(row):
    y = (row[1] + row[3]) // 2
    sh("input", "swipe", str(row[0] + (row[2] - row[0]) * 4 // 5), str(y), str(row[0] + (row[2] - row[0]) // 5), str(y), "500")
    time.sleep(1)


_size = None


def screen_size():
    global _size
    if _size is None:
        found = re.findall(r"(\d+)x(\d+)", sh("wm", "size"))
        _size = tuple(map(int, found[-1])) if found else (720, 1600)
    return _size


def unstick(screen=None):
    """Android's own dialogs that a person would wave away."""
    screen = screen or dump()
    if screen.has("isn't responding"):
        tap("Wait", True, screen)
        time.sleep(1)


# ---- The phone's position


def fix(lat, lon, kmh=0.0):
    adb("emu", "geo", "fix", f"{lon:.6f}", f"{lat:.6f}", "50", "8", f"{kmh / 1.852:.2f}", timeout=10)


def metres(a, b):
    k = 111_320.0
    return math.hypot((a[0] - b[0]) * k, (a[1] - b[1]) * k * math.cos(math.radians(a[0])))


def decode(text):
    points, index, lat, lon = [], 0, 0, 0
    while index < len(text):
        for axis in range(2):
            shift = value = 0
            while True:
                b = ord(text[index]) - 63
                index += 1
                value |= (b & 0x1F) << shift
                shift += 5
                if b < 0x20:
                    break
            delta = ~(value >> 1) if value & 1 else value >> 1
            if axis == 0:
                lat += delta
            else:
                lon += delta
        points.append((lat / 1e5, lon / 1e5))
    return points


class Drive:
    """Positions along a plan, in the irregular rhythm of a phone: one every 1 to 5 seconds. Rows: t, lat, lon, km/h, tag."""

    def __init__(self, seed=7):
        self.rng = random.Random(seed)
        self.rows = []
        self.t = 0.0
        self.at = None

    def gap(self):
        return self.rng.uniform(1.0, 5.0)

    def put(self, point, kmh, tag=""):
        self.rows.append((round(self.t, 1), round(point[0], 6), round(point[1], 6), round(kmh, 1), tag))
        self.at = point

    def along(self, line, kmh, slow_end_m=0.0, tag=""):
        """Drives a line at [kmh], slower for the last [slow_end_m]."""
        total = sum(metres(a, b) for a, b in zip(line, line[1:]))
        done, i, part = 0.0, 0, 0.0
        first = True
        while True:
            speed = kmh if total - done > slow_end_m else max(20.0, kmh * 0.4)
            step = speed / 3.6 * self.gap()
            dt = step / (speed / 3.6)
            # Walk the line by [step] metres.
            left = step
            while i < len(line) - 1:
                seg = metres(line[i], line[i + 1])
                rest = seg * (1 - part)
                if left < rest:
                    part += left / seg if seg else 1
                    break
                left -= rest
                i, part = i + 1, 0.0
            done += step
            self.t += dt
            if i >= len(line) - 1:
                self.put(line[-1], speed * 0.3, tag if first else "")
                return
            a, b = line[i], line[i + 1]
            self.put((a[0] + (b[0] - a[0]) * part, a[1] + (b[1] - a[1]) * part), speed + self.rng.uniform(-4, 4), tag if first else "")
            first = False

    def stand(self, seconds, tag=""):
        end = self.t + seconds
        centre = self.at
        first = True
        while self.t < end:
            self.t += self.gap()
            # A few metres of GPS noise.
            noise = (self.rng.uniform(-4e-5, 4e-5), self.rng.uniform(-8e-5, 8e-5))
            self.put((centre[0] + noise[0], centre[1] + noise[1]), 0.0, tag if first else "")
            first = False
        self.at = centre

    def save(self, path):
        with open(path, "w") as f:
            f.write("t,lat,lon,kmh,tag\n")
            for row in self.rows:
                f.write(",".join(map(str, row)) + "\n")


class Parked(threading.Thread):
    """The phone in a parked car: a position now and then, because Android gives one only while an app asks."""

    def __init__(self, point):
        super().__init__(daemon=True)
        self.point = point
        self.stopped = False

    def run(self):
        rng = random.Random(3)
        while not self.stopped:
            try:
                fix(*self.point)
            except subprocess.TimeoutExpired:
                pass
            time.sleep(rng.uniform(1.0, 5.0))


class Player(threading.Thread):
    """Plays the rows of a drive at their times, and tells which tags have passed."""

    def __init__(self, rows, cars=None):
        super().__init__(daemon=True)
        self.rows = rows
        # What the fake dongle tells at each row, see FileDongle.kt. Written after the position.
        self.cars = cars
        self.passed = {}
        self.where = None
        self.history = []
        self.lock = threading.Condition()
        self.stopped = False
        self.released = set()

    def release(self, name):
        """Lets a drive that stands at the row "hold:<name>" go on."""
        with self.lock:
            self.released.add(name)
            self.lock.notify_all()

    def run(self):
        start = time.time()
        for t, lat, lon, kmh, tag in self.rows:
            while time.time() < start + t:
                if self.stopped:
                    return
                time.sleep(0.05)
            if tag.startswith("hold:"):
                # The car stands here, with a position every 1 to 5 s as a phone gives it, until the walk lets it go.
                held = time.time()
                with self.lock:
                    self.passed[tag] = held
                    self.lock.notify_all()
                rng = random.Random(len(self.history))
                while tag[5:] not in self.released and not self.stopped:
                    try:
                        fix(lat, lon, 0.0)
                    except subprocess.TimeoutExpired:
                        pass
                    with self.lock:
                        self.where = (lat, lon)
                        self.history.append((time.time(), lat, lon))
                        self.lock.wait_for(lambda: tag[5:] in self.released or self.stopped, rng.uniform(1.0, 5.0))
                start += time.time() - held
            try:
                fix(lat, lon, kmh)
                if self.cars:
                    fake_car(self.cars[len(self.history)])
            except subprocess.TimeoutExpired:
                pass
            with self.lock:
                self.where = (lat, lon)
                self.history.append((time.time(), lat, lon))
                if tag:
                    self.passed[tag] = time.time()
                self.lock.notify_all()
        with self.lock:
            self.passed["end"] = time.time()
            self.lock.notify_all()

    def wait(self, tag, seconds=1200):
        with self.lock:
            if not self.lock.wait_for(lambda: tag in self.passed, seconds):
                raise Failed(f"the drive did not reach {tag}")
            return self.passed[tag]


def fake_car(line):
    """What the fake dongle of a debug build tells from now on (android/src/debug/.../obd/FileDongle.kt)."""
    sh("run-as", PACKAGE, "sh", "-c", f"'mkdir -p files && echo {line} > files/fake-dongle.txt'", timeout=15)


# ---- The server and the slow line


class Server:
    def __init__(self, out):
        self.data = os.path.join(out, "server-data")
        self.log = os.path.join(out, "server.log")
        self.process = None
        self.seen_errors = 0

    def start(self):
        dist = os.environ.get("WALK_SERVER_DIST", os.path.join(ROOT, "server/build/install/server"))
        self.process = subprocess.Popen(["node", os.path.join(HERE, "server.js"), dist, str(PORT), self.data, self.log], stdout=subprocess.PIPE, text=True)
        line = self.process.stdout.readline()
        if "server on" not in line:
            raise Failed("the server did not start: " + line)

    def call(self, path):
        request = urllib.request.Request(f"http://127.0.0.1:{PORT}/api/v1{path}", headers={"Authorization": f"Bearer {CODE}"})
        return json.load(urllib.request.urlopen(request, timeout=30))

    def plan_ids(self):
        db = sqlite3.connect(os.path.join(self.data, "yabrp.db"), timeout=10)
        try:
            return [row[0] for row in db.execute("SELECT id FROM plan ORDER BY rowid")]
        finally:
            db.close()

    def errors(self):
        """New lines at the level ERROR since the last call."""
        try:
            lines = [line.rstrip() for line in open(self.log, errors="replace") if " ERROR " in line[:40]]
        except FileNotFoundError:
            return []
        new = lines[self.seen_errors:]
        self.seen_errors = len(lines)
        return new

    def stop(self):
        if self.process:
            self.process.terminate()


class Line:
    """tools/emulator/slow-line.py in front of the server and the map. Only this machine may pass, so the map stays blank."""

    def __init__(self, out):
        self.control = os.path.join(out, "line-control.txt")
        self.log = os.path.join(out, "line.jsonl")
        open(self.control, "w").close()
        self.process = subprocess.Popen([sys.executable, os.path.join(ROOT, "tools/emulator/slow-line.py"), str(LINE_PORT), self.control, self.log, "127.0.0.1"])
        time.sleep(1)

    def say(self, line):
        with open(self.control, "a") as f:
            f.write(line + "\n")

    def refused(self):
        """Hosts that the app asked for and the line refused: the real map and anything else outside."""
        hosts = set()
        try:
            for line in open(self.log):
                entry = json.loads(line)
                req = entry.get("req", "")
                if entry.get("kind") == "open" and "10.0.2.2" not in req and "127.0.0.1" not in req:
                    hosts.add(req.split(" ")[1].split("/")[2] if "://" in req else req.split(" ")[1])
        except FileNotFoundError:
            pass
        return sorted(hosts)

    def stop(self):
        self.process.terminate()


# ---- One walk


class Walk:
    def __init__(self, job, out):
        self.job, self.out = job, out
        self.results = []
        self.started = time.time()
        self.crash_lines = 0
        os.makedirs(os.path.join(out, "steps"), exist_ok=True)
        os.makedirs(os.path.join(out, "trace"), exist_ok=True)
        TRACE.append(os.path.join(out, "trace"))
        self.server = Server(out)
        self.gaps_until = 0
        self.line = None
        self.soft = []

    def check(self, ok, text):
        """A check that does not stop the walk."""
        if not ok:
            self.soft.append(text)
        return ok

    def crashes(self):
        # Only the app's own: uiautomator crashes now and then too.
        lines = [line for line in adb("logcat", "-b", "crash", "-d", timeout=30).splitlines() if PACKAGE in line]
        anr = [line for line in adb("logcat", "-d", "-s", "ActivityManager:E", timeout=30).splitlines() if "ANR in " + PACKAGE in line]
        # The watchdog of the map (9.1), and the fault of MapLibre that makes it stand still (maplibre-native#4968).
        stuck = [line for line in adb("logcat", "-d", timeout=60).splitlines() if "The map drew nothing for" in line or "out of range destination coordinates" in line]
        found = lines + anr + stuck
        new = found[self.crash_lines:]
        self.crash_lines = len(found)
        return new

    def map_gaps(self):
        """New stretches of 5 s or more without a frame of the map while the car moved and the map was seen. Times are the phone's uptime."""
        log = arrow_path(adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=60))
        frames = sorted(p[1] for p in log if p[0] == "frame")
        seen, moving = True, []
        fixes = []
        for p in log:
            if p[0] == "seen":
                seen = p[2]
            elif p[0] == "fix":
                fixes.append((p[1], p[2], p[3], seen, p[4] if len(p) > 4 else None))
        # Moving: the speed that the phone tells, because a car that stands has a few metres of GPS noise.
        for (t0, la0, lo0, s0, v0), (t1, la1, lo1, s1, v1) in zip(fixes, fixes[1:]):
            if s0 and s1 and t1 - t0 <= 6_000 and (v1 or 0) > 2 and metres((la0, lo0), (la1, lo1)) > 5:
                if moving and t0 - moving[-1][1] <= 1_000:
                    moving[-1][1] = t1
                else:
                    moving.append([t0, t1])
        gaps = []
        for a, b in moving:
            inside = [a] + [f for f in frames if a < f < b] + [b]
            gaps += [(x, y) for x, y in zip(inside, inside[1:]) if y - x >= 5_000]
        new = [g for g in gaps if g[0] >= self.gaps_until]
        if gaps:
            self.gaps_until = max(self.gaps_until, max(y for _, y in gaps))
        if new:
            with open(os.path.join(self.out, "map-gaps.txt"), "a") as f:
                f.write("".join(f"{a} {b} {(b - a) / 1000:.1f} s\n" for a, b in new))
        return new

    def shot(self, name):
        path = os.path.join(self.out, "steps", name + ".png")
        with open(path, "wb") as f:
            f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=30).stdout)
        return path

    def step(self, name, action, stop_on_fail=True):
        number = len(self.results) + 1
        label = f"{number:02d}-{re.sub(r'[^a-z0-9]+', '-', name.lower()).strip('-')}"
        print(f"{time.strftime('%H:%M:%S')} step {number}: {name}", flush=True)
        began = time.time()
        self.soft = []
        status, note = "pass", ""
        try:
            note = action() or ""
        except Failed as e:
            status, note = "fail", str(e)
        except Exception as e:  # noqa: BLE001 - a step reports any error and the walk goes on to its summary
            status, note = "fail", f"{type(e).__name__}: {e}"
            traceback.print_exc()
        if self.soft:
            status = "fail"
            note = "; ".join([note] + self.soft if note else self.soft)
        crashed = self.crashes()
        if crashed:
            status, note = "fail", f"{note}; crash: {crashed[0][:200]}"
        gaps = self.map_gaps()
        if gaps:
            status, note = "fail", f"{note}; the map drew no frame for {max(b - a for a, b in gaps) / 1000:.1f} s while the car moved ({len(gaps)} times)"
        errors = self.server.errors()
        if errors:
            status, note = "fail", f"{note}; server error: {errors[0][:200]}"
        try:
            picture = self.shot(label)
            screen = dump()
            with open(os.path.join(self.out, "steps", label + ".xml"), "w") as f:
                f.write(screen.xml)
        except Exception as e:  # noqa: BLE001
            picture = None
            note += f"; no picture: {e}"
        self.results.append({"step": name, "status": status, "seconds": round(time.time() - began, 1), "note": note.strip("; "), "picture": picture and os.path.relpath(picture, self.out)})
        print(f"    {status} {note}", flush=True)
        self.save()
        if status == "fail" and stop_on_fail:
            raise Failed(f"step {number} failed")

    def save(self):
        with open(os.path.join(self.out, "results.json"), "w") as f:
            json.dump({"job": self.job, "seconds": round(time.time() - self.started), "steps": self.results}, f, indent=1)

    # ---- Pieces of the walks

    def prepare_phone(self):
        # The size comes from the skin of the emulator, the density from here: together they make the phone's width in dp.
        if os.environ.get("WALK_DENSITY"):
            sh("wm", "density", os.environ["WALK_DENSITY"])
        sh("settings", "put", "system", "screen_off_timeout", "1800000")
        sh("svc", "power", "stayon", "true")
        sh("input", "keyevent", "KEYCODE_WAKEUP")
        sh("wm", "dismiss-keyguard")
        sh("settings", "put", "global", "http_proxy", f"10.0.2.2:{LINE_PORT}")
        # Android checks each network with these. Over plain HTTP the line answers them itself, so no request leaves the runner.
        for name in ("captive_portal_https_url", "captive_portal_http_url", "captive_portal_fallback_url"):
            sh("settings", "put", "global", name, "http://connectivitycheck.gstatic.com/generate_204")
        # The emulator's network can come some time after the boot. The walk starts when the runner answers.
        for attempt in range(120):
            if " 0% packet loss" in sh("ping", "-c", "1", "-W", "2", "10.0.2.2", timeout=10):
                break
            if attempt == 60:
                # A Wi-Fi of the emulator that never came up: off and on, as a person would.
                sh("svc", "wifi", "disable")
                time.sleep(3)
                sh("svc", "wifi", "enable")
            time.sleep(2)
        else:
            raise Failed("the emulator does not reach the runner (10.0.2.2) in 4 minutes")
        # The map logs its frames, the arrow, the positions and when it is seen (LibreMap.kt). That needs room in the log.
        sh("setprop", "log.tag.yabrpArrow", "VERBOSE")
        adb("logcat", "-G", "32M")
        adb("logcat", "-c")
        adb("logcat", "-b", "crash", "-c")
        self.parked = Parked(START)
        self.parked.start()

    def install(self, apk, fresh=True):
        if fresh:
            adb("uninstall", PACKAGE)
        adb("install", "-r", "-g", apk, timeout=300, check=True)

    def open_app(self):
        sh("am", "start", "-n", ACTIVITY)
        time.sleep(2)
        if getattr(self, "landscape", False):
            self.check(landscape(), "the phone did not turn to landscape")

    def setup(self):
        """Server, code, car and the yes to the location, as a person does it the first time."""
        self.open_app()
        screen = wait_for("Server address", 90)
        unstick(screen)
        tap_xy(*screen.fields()[0].centre)
        type_text(f"10.0.2.2:{PORT}")
        # The keyboard covers the second field.
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
        fields = scroll_to("Access code", 10).fields()
        if len(fields) < 2:
            raise Failed(f"expected two fields, found {len(fields)}")
        tap_xy(*fields[-1].centre)
        type_text(CODE)
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
        need_tap("Connect", 20, exact=True)
        # A network that came late: a person taps Connect again.
        for _ in range(3):
            time.sleep(5)
            screen = dump()
            if not screen.has("Cannot reach your server"):
                break
            tap("Connect", True, screen)
        self.home(90)
        return "connected, e-Golf chosen"

    def home(self, seconds=60):
        """Waits for the home screen and answers the questions on the way."""
        end = time.time() + seconds
        while time.time() < end:
            screen = dump()
            unstick(screen)
            if screen.has("Your trip starts where you are", "For plans from where you are"):
                tap("Continue", True, screen) or tap("Allow", True, screen)
            elif screen.has("Choose your car"):
                # Older versions have one long list, newer ones a search.
                if tap("Search a car", screen=screen):
                    sh("input", "text", "e-golf")
                    time.sleep(1)
                    trace("car-search", dump())
                    # In landscape the keyboard covers the whole list. A person closes it, then scrolls.
                    if "mInputShown=true" in sh("dumpsys", "input_method"):
                        sh("input", "keyevent", "KEYCODE_BACK")
                        time.sleep(1)
                    screen = scroll_to("Volkswagen e-Golf", 30)
                    trace("car-found", screen)
                    tap("Volkswagen e-Golf", screen=screen)
                    time.sleep(2)
                    trace("car-tapped", dump())
                else:
                    scroll_to("Volkswagen e-Golf 2019", 60)
                    tap("Volkswagen e-Golf 2019")
            elif screen.find("Allow", exact=True):
                tap("Allow", True, screen)
            elif screen.has("Where to?"):
                return screen
            time.sleep(1.5)
        raise Failed("the home screen did not come")

    def search(self, words, pick):
        screen = wait_for("Close the search", 10)
        if screen.fields():
            tap_xy(*screen.fields()[0].centre)
        time.sleep(0.5)
        type_text(words)
        sh("input", "keyevent", "KEYCODE_ENTER")
        if not wait_quietly(pick, 5) and "mInputShown=true" in sh("dumpsys", "input_method"):
            # In landscape the keyboard can take the Enter key for itself. Then the button Search does it.
            sh("input", "keyevent", "KEYCODE_BACK")
            time.sleep(1)
            need_tap("Search", 10, exact=True)
        screen = wait_for(pick, 30)
        node = screen.find(pick)
        tap_xy(*node.centre)
        time.sleep(1)

    def set_battery(self, percent):
        """The slider "Battery now" of the car card: a tap at its place, then the keys for the rest."""
        screen = scroll_to("Battery now", 60, find=slider)
        trace("battery-found")
        b = slider(screen).bounds
        x = b[0] + (b[2] - b[0]) * percent / 100
        shown = None
        # The thumb does not reach the ends of the bar, so a second or third tap corrects the first.
        for _ in range(4):
            tap_xy(int(x), (b[1] + b[3]) // 2)
            time.sleep(0.7)
            shown = self.battery_shown()
            trace(f"battery-{shown}")
            if shown is None or shown == percent:
                break
            x += (percent - shown) * (b[2] - b[0]) / 100
        return shown

    def battery_now(self, screen):
        """The battery % of the drive, from "Battery now 11%, ..."."""
        words = screen.all_words()
        for word in words:
            hit = re.match(r"Battery now (\d+)%", word)
            if hit:
                return int(hit[1])
        # Without the battery row, the first number with % of the drive is the battery.
        return next((int(w[:-1]) for w in words if re.fullmatch(r"\d+%", w)), None)

    def battery_shown(self):
        words = dump().all_words()
        for i, w in enumerate(words):
            if w == "Battery now" and i + 1 < len(words) and re.fullmatch(r"\d+%", words[i + 1]):
                return int(words[i + 1][:-1])
        return None

    def plan(self, seconds=180):
        need_tap("Plan", 20, exact=True)
        end = time.time() + seconds
        while time.time() < end:
            screen = dump()
            if screen.has("Your trip starts where you are"):
                tap("Continue", True, screen)
            if screen.has("Best plan", "Does not work"):
                return screen
            time.sleep(2)
        raise Failed("no plan")

    def finish(self):
        self.save()
        adb("logcat", "-d", timeout=60)
        with open(os.path.join(self.out, "logcat.txt"), "w") as f:
            f.write(adb("logcat", "-d", "-v", "threadtime", timeout=60))
        if self.line:
            refused = self.line.refused()
            with open(os.path.join(self.out, "refused-hosts.txt"), "w") as f:
                f.write("\n".join(refused) + "\n")
        failed = [r for r in self.results if r["status"] != "pass"]
        return 1 if failed or not self.results else 0


# ---- Job 1: the update from the last release


def job_update(w):
    old = os.environ["WALK_OLD_APK"]
    new = os.environ["WALK_NEW_APK"]
    # With the fake dongle of debug builds, so that the choices on the dongle's card are there to keep.
    w.step("install the last version given to users", lambda: (w.install(old), fake_car(car_line(1, START_BATTERY, 20)), "installed " + version())[2])
    w.step("set up the server and the car", w.setup)

    def look():
        need_tap("Settings", 10, exact=True)
        need_tap("Appearance", 10)
        need_tap("Light", 10, exact=True)
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
        screen = wait_for("Appearance", 10)
        node = screen.find("Light", exact=True)
        w.check(node is not None, "Appearance does not say Light")
        sh("input", "keyevent", "KEYCODE_BACK")
        return "Appearance: Light"

    w.step("choose the light look", look)

    def save_home():
        """Home is a made-up place: Oslo (fake), saved from its page as a person does."""
        screen = w.home(20)
        tap("Where to?", screen=screen)
        screen = wait_for("Close the search", 10)
        if screen.fields():
            tap_xy(*screen.fields()[0].centre)
        type_text("Oslo")
        sh("input", "keyevent", "KEYCODE_ENTER")
        need_tap("More about Oslo (fake)", 30, exact=True)
        screen = scroll_to("Home", 30, find=lambda screen: screen.find("Home", exact=True))
        tap("Home", True, screen)
        time.sleep(1)
        need_tap("Close this place", 10, exact=True)
        time.sleep(1)
        sh("input", "keyevent", "KEYCODE_BACK")
        screen = w.home(20)
        w.check(screen.find("Home", exact=True) is not None, "no Home on the first screen after saving it")
        return "Oslo (fake) saved as Home"

    w.step("save Home", save_home)

    def read_while_charging():
        need_tap("Settings", 10, exact=True)
        need_tap("Vehicle", 10)
        # Up to v0.10.0 the switch is on Vehicle, from v0.11.0 on the page behind the row Dongle.
        screen = scroll_to("Dongle", 30, find=lambda screen: screen.find("Read battery while charging") or screen.find("Dongle", exact=True))
        w.check(screen.has(FAKE_DONGLE), f"{FAKE_DONGLE} is not the dongle on Vehicle")
        page = not screen.find("Read battery while charging")
        if page:
            tap("Dongle", True, screen)
        screen = scroll_to("Read battery while charging", 30)
        tap("Read battery while charging", screen=screen)
        time.sleep(1)
        w.check(switched(dump(), "Read battery while charging"), "the switch Read battery while charging did not turn on")
        for _ in range(3 if page else 2):
            sh("input", "keyevent", "KEYCODE_BACK")
            time.sleep(0.5)
        return f"{FAKE_DONGLE}, Read battery while charging on"

    w.step("the fake dongle: Read battery while charging on", read_while_charging)
    old_trip = {}

    def save_trip():
        # The battery is the one that the fake dongle tells.
        text = plan_step(w, old_trip, battery=None)()
        stay = next((s.get("stayMinutes") for s in old_trip["plan"]["stops"] if "Shopping" in s["name"]), None)
        w.check(stay, "the plan has no stay at the shops")
        old_trip["stay"] = stay
        scroll_to("Save", 90, find=lambda screen: screen.find("Save", exact=True))
        tap("Save", True)
        time.sleep(2)
        return f"saved with a stay of {stay} min at the shops; {text}"

    w.step("plan a trip with a stay and save it", save_trip)

    def exclude():
        name = next(s["name"] for s in old_trip["plan"]["stops"] if s["kind"] == "charger").split(",")[0]
        tap(name, False, scroll_to(name, 40))
        screen = scroll_to("Never use this charger", 30, find=lambda screen: screen.find("Never use this charger", exact=True))
        tap("Never use this charger", True, screen)
        time.sleep(2)
        old_trip["excluded"] = name
        return f"{name}: Never use this charger"

    w.step("exclude the charger of the plan", exclude)
    for _ in range(3):
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(0.5)
    w.step("update to this build", lambda: (w.install(new, fresh=False), w.open_app(), "now " + version())[2])

    def kept():
        screen = w.home(60)
        w.check(screen.has("Volkswagen e-Golf"), "the car is gone")
        w.check(screen.find("Home", exact=True) is not None, "Home is gone")
        w.check(screen.has("Saved trips"), "no saved trips")
        tap("Saved trips", screen=screen)
        screen = wait_for("Trondheim", 10)
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
        need_tap("Settings", 10, exact=True)
        screen = wait_for("Appearance", 10)
        w.check(screen.find("Light", exact=True) is not None, "the look is not Light any more")
        screen = scroll_to("Server", 30, find=lambda screen: screen.find("Server", exact=True))
        w.check(screen.has(f"10.0.2.2:{PORT}"), "the server address is gone")
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
        need_tap("Settings", 10, exact=True)
        tap("Charging", True, scroll_to("Charging", 30, find=lambda screen: screen.find("Charging", exact=True)))
        tap("Excluded chargers", True, scroll_to("Excluded chargers", 30, find=lambda screen: screen.find("Excluded chargers", exact=True)))
        time.sleep(1)
        screen = dump()
        name = old_trip.get("excluded")
        w.check(name and screen.find(name), f"{name} is not among the excluded chargers: {', '.join(screen.all_words()[:12])}")
        sh("input", "keyevent", "KEYCODE_BACK")
        sh("input", "keyevent", "KEYCODE_BACK")
        time.sleep(1)
        need_tap("Vehicle", 10)
        # The dongle has a page of its own now, behind the row Dongle.
        screen = scroll_to("Dongle", 30)
        w.check(screen.has(FAKE_DONGLE), f"{FAKE_DONGLE} is not the dongle any more")
        tap("Dongle", False, screen)
        screen = scroll_to("Read battery while charging", 30)
        w.check(switched(screen, "Read battery while charging"), "Read battery while charging is off after the update")
        for _ in range(3):
            sh("input", "keyevent", "KEYCODE_BACK")
            time.sleep(0.5)
        return f"car, Home, saved trip, look, server, excluded {name}, {FAKE_DONGLE} with Read battery while charging kept"

    w.step("server, car, settings, Home, saved trip, excluded charger and dongle are kept", kept)

    def plans_again():
        screen = w.home(20)
        tap("Saved trips", screen=screen)
        need_tap("Trondheim", 10)
        before = w.server.plan_ids()
        w.plan()
        new = [i for i in w.server.plan_ids() if i not in before]
        stops = w.server.call(f"/plans/{new[-1]}")["plan"]["stops"] if new else []
        stay = next((s.get("stayMinutes") for s in stops if "Shopping" in s["name"]), None)
        w.check(stay == old_trip.get("stay"), f"the stay at the shops is {stay} min, it was {old_trip.get('stay')} min")
        name = old_trip.get("excluded")
        w.check(not any(s["kind"] == "charger" and s["name"].split(",")[0] == name for s in stops), f"the plan uses {name}, which was excluded")
        return f"the saved trip plans with the new app: {', '.join(s['name'] for s in stops)}; stay {stay} min"

    w.step("the saved trip plans again", plans_again)

    def to_home():
        for _ in range(4):
            screen = dump()
            if screen.has("Where to?"):
                return screen
            sh("input", "keyevent", "KEYCODE_BACK")
            time.sleep(1)
        return w.home(20)

    def new_trip():
        """Where to? on the first screen begins a new trip from here: nothing of the trip with the stop at the shops is left."""
        screen = to_home()
        tap("Where to?", screen=screen)
        w.search("Bergen", "Bergen (fake)")
        time.sleep(2)
        screen = dump()
        w.shot("new-trip")
        w.check(screen.has("Bergen (fake)"), "the new trip does not go to Bergen (fake)")
        w.check(screen.has("Current position"), "the new trip does not start at the current position")
        left = [t for t in ("Shopping", "Trondheim", "More for stop 1") if screen.has(t)]
        w.check(not left, f"the new trip still has {left}")
        return "Where to? Bergen (fake): Current position to Bergen (fake), nothing of the trip before"

    w.step("Where to? another place: a new trip without the stop", new_trip, stop_on_fail=False)

    def trip_before():
        """The trip before is on the first screen with its stop, and one tap brings it back whole: the stop with its stay, and its plan."""
        to_home()
        # The saved trip of the old app names its places short: "Shopping", "Trondheim". The rows are below the car, lower in the sheet.
        try:
            screen = scroll_to("to Trondheim", 40)
        except Failed:
            raise Failed(f"no trip to Trondheim on the first screen: {', '.join(dump().all_words()[:30])}")
        w.shot("trip-before-on-home")
        row = screen.find("to Trondheim")
        w.check(screen.has("via Shopping"), "the trip before does not say via Shopping")
        tap_xy(*row.centre)
        time.sleep(3)
        screen = dump()
        w.check(not screen.has("Bergen (fake)"), "Bergen (fake) is still in the trip")
        # Its plan, as it was: with the charger excluded and the battery of the fake dongle it does not work, and says so.
        w.check(screen.has("Back to the trip") and screen.has("Best plan", "This plan does not work"), "the trip before comes back without its plan")
        tap("Shopping", False, scroll_to("Shopping", 40))
        screen = scroll_to("Stay for", 30, find=lambda screen: screen.find("Stay for", exact=True))
        stay = duration_text(old_trip.get("stay") or 0)
        w.shot("trip-before-stop")
        w.check(screen.has(stay), f"the stop at the shops has no stay of {stay} any more: {', '.join(screen.all_words()[:25])}")
        sh("input", "keyevent", "KEYCODE_BACK")
        return f"one tap on the trip to Trondheim via Shopping: its plan, and the stay of {stay} at the shops"

    w.step("the trip before comes back whole with one tap", trip_before, stop_on_fail=False)


def switched(screen, label):
    """Whether the switch in the row with [label] is on."""
    text = screen.find(label)
    return text is not None and any(n.checked and n.bounds[1] <= text.bounds[1] and text.bounds[3] <= n.bounds[3] for n in screen.nodes)


def version():
    out = sh("dumpsys", "package", PACKAGE)
    name = re.search(r"versionName=(\S+)", out)
    code = re.search(r"versionCode=(\d+)", out)
    return f"{name and name[1]} ({code and code[1]})"


# ---- Job 2: a drive with search, a charge stop and a stop at the shops


def plan_step(w, state, shops=True, battery=START_BATTERY, to="Trondheim"):
    """Plans from here to [to] (fake) with search, with a stay at the shops on the way when [shops]."""
    def plan():
        screen = w.home(20)
        tap("Where to?", screen=screen)
        w.search(to, f"{to} (fake)")
        linked = False
        if shops:
            try:
                screen = scroll_to("Add stop", 15, find=lambda screen: screen.find("Add stop", exact=True))
            except Failed:
                screen = None
            if w.check(screen is not None, "Add stop is not on the screen; the trip came from a link"):
                tap("Add stop", True, screen)
                w.search("Shopping", "Shopping centre (fake)")
                need_tap("More for stop 1", 10)
                scroll_to("Stay for", 30, find=lambda screen: screen.find("Stay for", exact=True))
                tap("Stay for", True)
                time.sleep(1)
                sh("input", "keyevent", "KEYCODE_BACK")
                time.sleep(1)
            else:
                trip_link(battery)
                wait_for("A trip from a link", 20)
                linked = True
        shown = w.set_battery(battery) if battery and not linked else battery
        screen = w.plan(240)
        w.check(screen.has("Best plan"), "the plan does not work")
        ids = w.server.plan_ids()
        plan = w.server.call(f"/plans/{ids[-1]}")["plan"]
        state["plan"], state["ids"] = plan, ids
        kinds = [s["kind"] for s in plan["stops"]]
        if shops:
            w.check("charger" in kinds, f"no charge stop: {kinds}")
            w.check(any(s["kind"] == "stop" and "Shopping" in s["name"] for s in plan["stops"]), "no stop at the shops")
        with open(os.path.join(w.out, "plan.json"), "w") as f:
            json.dump(plan, f, indent=1)
        return f"battery {shown}%, stops: " + ", ".join(f"{s['name']} ({s['kind']}, {s.get('chargeMinutes', 0):.0f} min)" for s in plan["stops"])
    return plan


def trip_link(battery):
    """The trip of plan_step as a link of a yabrp page (TripLink.kt): from here to the shops with a stay, then Trondheim (fake)."""
    import base64
    trip = {"stops": [{"label": "Here", "lat": START[0], "lon": START[1]},
                      {"label": "Shopping centre (fake)", "lat": 63.415, "lon": 10.45, "stay": 45},
                      {"label": "Trondheim (fake)", "lat": 63.4305, "lon": 10.3951}], "battery": battery}
    code = base64.urlsafe_b64encode(json.dumps(trip).encode()).decode().rstrip("=")
    sh("am", "start", "-a", "android.intent.action.VIEW", "-d", f"'yabrp://trip#trip={code}'", PACKAGE)


def start_step(w, state, drive):
    def start():
        need_tap("Start drive", 20, exact=True)
        time.sleep(2)
        screen = dump()
        if screen.has("Your trip starts where you are"):
            tap("Continue", True, screen)
        w.parked.stopped = True
        state["player"] = player = Player(drive.rows)
        player.start()
        wait_driving(30)
        return "driving"
    return start


def job_drive(w):
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan with search, a charge stop and a stop at the shops", plan_step(w, state))
    drive, events = make_drive(state["plan"])
    drive.save(os.path.join(w.out, "positions.csv"))
    print(f"    drive of {drive.t / 60:.1f} min, {len(drive.rows)} positions", flush=True)
    w.step("start the drive", start_step(w, state, drive))
    walk_drive(w, state["player"], events, state)


def job_big(w):
    """The drive of job_drive in landscape, with the largest letters of Android's settings."""
    sh("settings", "put", "system", "font_scale", "2.0")
    w.landscape = True
    job_drive(w)


def landscape():
    """Turns the phone to landscape and says whether Android did it."""
    sh("settings", "put", "system", "accelerometer_rotation", "0")
    sh("settings", "put", "system", "user_rotation", "1")
    out = sh("wm", "user-rotation", "lock", "1") + sh("cmd", "window", "user-rotation", "lock", "1")
    for _ in range(10):
        time.sleep(1)
        if re.search(r"mCurrentRotation=(ROTATION_90|1)\b", sh("dumpsys", "window", "displays")):
            return True
    print("    landscape did not come: " + out.strip()[:200], flush=True)
    return False


def make_drive(plan, past=False):
    """The positions of the walk: to the charger with a missed exit and back, a charge longer than planned, the shops, the destination.
    With [past] the car drives past the charger beside the road, without a stop."""
    line = decode(plan["polyline"])
    stops = plan["stops"]
    # The index of each stop on the line, in order.
    marks, i = [], 0
    for stop in stops[1:]:
        best = min(range(i, len(line)), key=lambda j: metres(line[j], (stop["lat"], stop["lon"])))
        marks.append(best)
        i = best
    d = Drive()
    d.put(line[0], 0.0, "start")
    d.stand(4)
    events = {}
    begin = 0
    for n, (stop, mark) in enumerate(zip(stops[1:], marks)):
        leg = line[begin:mark + 1]
        if n == 0 and len(leg) > 4:
            # The missed exit: 800 m before the first stop the car leaves the road for 1.8 km, turns and comes back.
            back = 0
            acc = 0.0
            for j in range(len(leg) - 1, 0, -1):
                acc += metres(leg[j], leg[j - 1])
                if acc > 800:
                    back = j
                    break
            d.along(leg[:back + 1], 100)
            a, b = leg[back - 1], leg[back]
            k = metres(a, b) or 1
            north, east = (b[0] - a[0]) / k, (b[1] - a[1]) / k
            # Sideways from the road, to the right.
            side = (-east * math.cos(math.radians(b[0])), north / math.cos(math.radians(b[0])))
            out = [(b[0] + side[0] * s, b[1] + side[1] * s) for s in range(0, 1801, 100)]
            d.along(out, 80, tag="missed")
            d.stand(3)
            d.rows[-1] = d.rows[-1][:4] + ("off",)
            d.along(list(reversed(out)), 80, tag="turned")
            d.along(leg[back:], 100, slow_end_m=0 if past else 300, tag="back")
        else:
            d.along(leg, 100, slow_end_m=300, tag=f"leg{n}")
        kind = "arrive" if n == len(marks) - 1 else stop["kind"]
        if kind == "charger" and past:
            d.rows[-1] = d.rows[-1][:4] + ("charger",)
        elif kind == "charger":
            planned = stop.get("chargeMinutes", 0) * 60
            d.stand(4, "charger")
            # Without values for a minute longer than planned, then with values.
            d.stand(max(planned, 60) + 60, "")
            d.stand(60, "values")
            events["charge_s"] = planned
        elif kind == "stop":
            d.stand(30, "shops")
        else:
            d.stand(30, "destination")
        begin = mark
    return d, events


def walk_drive(w, player, events, state):
    def missed():
        """Off the road the app either says so, or has already asked for a new road from where the car is."""
        player.wait("missed")
        seen = []
        while "back" not in player.passed:
            screen = dump()
            seen = [t for t in ("Off the planned road", "Off the road of the plan", "Drive to the road", "Way back", "turn back", "Looking for a new road") if screen.has(t)]
            new = [i for i in w.server.plan_ids() if i not in state["ids"]]
            if seen or new:
                break
            time.sleep(1)
        if not seen and not new:
            raise Failed("no sign of the missed exit, and no new road: " + ", ".join(screen.all_words()[:12]))
        if seen:
            return "the app sees the car off the road: " + seen[0]
        replan = w.server.call(f"/plans/{new[-1]}")["plan"]
        first = decode(replan["polyline"])[0]
        with player.lock:
            near = min(metres(first, (lat, lon)) for _, lat, lon in player.history[-30:])
            off = min(metres(player.where, q) for q in decode(state["plan"]["polyline"]))
        w.check(near < 300, f"the new road begins {near:.0f} m from the car")
        return f"a new road {off:.0f} m off the old one, beginning {near:.0f} m from the car"

    w.step("missed exit", missed, stop_on_fail=False)

    def back():
        player.wait("back")
        end = time.time() + 60
        while time.time() < end:
            screen = dump()
            if not screen.has("Off the planned road", "Off the road of the plan"):
                break
            time.sleep(2)
        else:
            raise Failed("still off the road 60 s after the car came back")
        new = [i for i in w.server.plan_ids() if i not in state["ids"]]
        if not new:
            return "back on the road, without a new plan"
        replan = w.server.call(f"/plans/{new[-1]}")["plan"]
        first = decode(replan["polyline"])[0]
        with player.lock:
            near = min(metres(first, (lat, lon)) for _, lat, lon in player.history[-200:])
        w.check(near < 300, f"the new road begins {near:.0f} m from the car")
        state["ids"] = w.server.plan_ids()
        return f"back on the road; {len(new)} new plan(s), the newest begins {near:.0f} m from a position of the car"

    w.step("back on the road", back, stop_on_fail=False)

    def charger():
        player.wait("charger")
        screen = wait_for("Charge to", 40, "Charging", "The car charges here")
        return "at the charger: " + ", ".join(t for t in screen.all_words() if "Charge" in t or "%" in t)[:200]

    w.step("arrival at the charger with a low battery", charger, stop_on_fail=False)

    def no_values():
        planned = events.get("charge_s", 0)
        seen = 0
        while "values" not in player.passed:
            screen = dump()
            seen += 1
            bad = [t for t in FALSE_PAGES if screen.has(t)]
            if bad:
                raise Failed(f"a false page while charging without values: {bad[0]}")
            time.sleep(8)
        return f"no false page in {seen} looks, {planned / 60:.0f} min planned and a minute more"

    w.step("charge without values, longer than planned", no_values, stop_on_fail=False)

    def values():
        player.wait("values")
        # The battery row is in the sheet of the drive, below the facts. A person taps quickly, so it is one value.
        screen = scroll_to("Battery one higher", 60)
        before = w.battery_now(screen)
        x, y = screen.find("Battery one higher").centre
        for _ in range(8):
            tap_xy(x, y)
        time.sleep(4)
        screen = dump()
        after = w.battery_now(screen)
        w.check(before is not None and after == min(100, before + 8), f"the battery went from {before}% to {after}%, not 8 more")
        w.check(screen.has("typed by you", "You"), "the battery does not say that it is typed")
        state["typed"] = after
        return f"typed {before}% + 8 = {after}%"

    w.step("charge with values typed by the driver (no fake dongle)", values, stop_on_fail=False)

    def shops():
        typed = state.get("typed")
        lowest = None
        # On the way the battery may only go down by what the road needs, not back to the estimate from before the charge.
        while "shops" not in player.passed:
            screen = dump()
            state.setdefault("turns", set()).update(turn_words(screen))
            charged_question(state, screen)
            now = w.battery_now(screen)
            lowest = now if lowest is None or (now is not None and now < lowest) else lowest
            time.sleep(6)
        time.sleep(10)
        screen = dump()
        charged_question(state, screen)
        asked = question(screen)
        w.check(not screen.has("Off the planned road"), "off the road at the shops")
        # The typed value at the charger is the driver saying that the car charged (F6).
        w.check(typed is None or not state.get("charged_asked"), f"typed {typed}% at the charger, and still asked: {state.get('charged_asked')}")
        w.check(typed is None or lowest is None or lowest >= typed - 4, f"typed {typed}% at the charger, then {lowest}% on the 4 km to the shops")
        turns = sorted(state.get("turns", ()))
        w.check(any(t.startswith(("Turn", "At the roundabout")) for t in turns), f"no turn card on the way to the shops: {turns}")
        return f"at the shops; battery on the way down to {lowest}% from {typed}%; turn cards: {', '.join(turns)}" + (f"; question: {asked}" if asked else "")

    w.step("drive on to the shops", shops, stop_on_fail=False)

    def destination():
        state["turns"] = set()
        while "destination" not in player.passed:
            screen = dump()
            state["turns"].update(turn_words(screen))
            charged_question(state, screen)
            time.sleep(3)
        w.check(state.get("typed") is None or not state.get("charged_asked"), f"typed {state.get('typed')}% at the charger, and still asked: {state.get('charged_asked')}")
        w.check(any(t.startswith("Arrive at") for t in state["turns"]), f"the line did not end with Arrive at: {sorted(state['turns'])}")
        asked = []
        end = time.time() + 40
        while time.time() < end:
            screen = dump()
            q = question(screen)
            if q:
                asked.append(q)
            elif screen.has("You have arrived", "Arrived"):
                return "arrived" + (f"; answered Ignore to: {'; '.join(asked)}" if asked else "")
            time.sleep(2)
        raise Failed("not on the screen after 40 s: You have arrived" + (f"; questions: {'; '.join(asked)}" if asked else ""))

    w.step("destination", destination, stop_on_fail=False)

    def end():
        player.wait("end")
        if not tap("End drive", True):
            sh("am", "start", "-a", "android.intent.action.VIEW", "-d", "'geo.action:?act=exit_navigation'", PACKAGE)
        time.sleep(3)
        screen = dump()
        w.check(not driving(screen), "the drive did not end")
        return "drive ended"

    w.step("end the drive", end)


# ---- Job 4: a slow line, and a change of network with a gap in the middle of an answer


def job_blind(w):
    """job_slow on a network that Android never calls validated, so the app hears of no new network. Here the driver types 40% at the
    start, so the charge stop is not needed, and nothing may lead back to it once the car has passed it."""
    job_slow(w, validated=False, full=True)


def job_slow(w, validated=True, full=False):
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    if not validated:
        w.line.say("check 403")
    state = {}
    w.line.say("net N3")
    w.step("plan on a weak line (100 kbit/s, 500 ms)", plan_step(w, state))
    drive, events = make_drive(state["plan"], past=True)
    drive.save(os.path.join(w.out, "positions.csv"))
    w.step("start the drive", start_step(w, state, drive))
    player = state["player"]
    charger = next(s for s in state["plan"]["stops"] if s["kind"] == "charger")

    def typed():
        """The driver knows better than the plan: one quick row of taps, so it is one value."""
        screen = scroll_to("Battery one higher", 60)
        before = w.battery_now(screen)
        x, y = screen.find("Battery one higher").centre
        for _ in range(40 - (before or 12)):
            tap_xy(x, y)
        time.sleep(4)
        after = w.battery_now(dump())
        w.check(after is not None and after >= 38, f"the battery shows {after}% after typing 40%")
        with player.lock:
            state["typed_at"] = (after, player.where)
        return f"typed {before}% up to {after}%"

    if full:
        w.step("the driver types 40%", typed, stop_on_fail=False)

    def cut():
        """The line cuts the first answer to a new road after its first segment, and nothing passes for 25 s. Then the phone changes network."""
        w.line.say("cut /replan 25")
        player.wait("missed")
        began = time.time()
        found = None
        while time.time() < began + 150 and found is None:
            found = next((json.loads(line) for line in open(w.line.log) if '"kind": "cut"' in line), None)
            time.sleep(0.5)
        if found is None:
            raise Failed("the app asked for no new road within 150 s off the road")
        state["cut"], state["cut_plan"] = found["t"], re.search(r"/plans/([^/]+)/", found["req"])[1]
        # Wi-Fi off and on: Android gives the phone a new network. The emulator has no mobile data to fall back on.
        sh("svc", "wifi", "disable")
        time.sleep(10)
        sh("svc", "wifi", "enable")
        time.sleep(2)
        words = dump().all_words()
        return "cut " + found["req"].split("?")[0] + " after its first segment; on the screen: " + ", ".join(t for t in words if any(k in t for k in ("Offline", "network", "road", "connection")))[:200]

    w.step("change of network with a gap in the middle of an answer", cut, stop_on_fail=False)

    def recovered():
        cut_at, old = state.get("cut", time.time()), state.get("cut_plan")
        end = cut_at + 150
        while time.time() < end:
            later = [json.loads(line) for line in open(w.line.log)]
            later = [e for e in later if e["t"] > cut_at + 1 and e.get("kind") == "asked"]
            again = [e for e in later if "/replan" in e["req"]]
            new = [e for e in later if "/plans/" in e["req"] and old and f"/plans/{old}/" not in e["req"]]
            if new:
                return f"asked again {len(again)} time(s); {new[0]['t'] - cut_at:.0f} s after the cut the app uses its new plan"
            time.sleep(2)
        raise Failed("no new plan in use 150 s after the cut")

    w.step("the drive gets its new road after the gap", recovered, stop_on_fail=False)

    def back():
        player.wait("back")
        end = time.time() + 90
        while time.time() < end:
            if not dump().has("Off the planned road", "Off the road of the plan"):
                return "back on the road"
            time.sleep(3)
        raise Failed("still off the road 90 s after the car came back")

    w.step("back on the road", back, stop_on_fail=False)
    w.line.say("net N0")
    # The tracker of 0.9.1 takes the way back to a passed charger and out again at once when it has no battery value
    # (docs/development.md, known limits). So a drop may be as large as that in the plan, and 1 point more.
    detour = detour_points(state["plan"], charger)
    line = decode(state["plan"]["polyline"])

    def good(shown, where):
        """Not better than the typed battery minus what the plan's road needs since then, without the charge."""
        if "typed_at" not in state:
            return True, ""
        typed, at = state["typed_at"]
        use = plan_use(state["plan"], line, at, where)
        return shown <= typed - use + 2, f"the screen shows {shown}%, the typed {typed}% minus the plan's {use:.1f} points since then is {typed - use:.1f}%"

    w.step("drive past the charger beside the road", past_step(w, player, state, charger, "charger", "leg2", low_ok=not full, drop_ok=max(2.0, detour + 1), good=good if full else None), stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


# yabrp counts a charger as skipped when the car is this far on the road out (docs/development.md, Skipped).
GONE_M = 2_000


def detour_points(plan, charger):
    """The battery points of the way back to [charger] and out again from where it counts as skipped, at the plan's use on the road
    after it. The tracker of 0.9.1 takes them at once from a car without a battery value that drives past (docs/development.md)."""
    stops = plan["stops"]
    i = next(n for n, s in enumerate(stops) if (s["lat"], s["lon"]) == (charger["lat"], charger["lon"]))
    after = stops[i + 1]
    per_m = ((charger.get("departurePercent") or 0) - (after.get("arrivalPercent") or 0)) / max(1.0, after["distanceM"])
    return 2 * GONE_M * max(0.0, per_m)


def plan_use(plan, line, a, b):
    """The battery points that the plan's road needs from place [a] to place [b], without the charges on it."""
    along = [0.0]
    for p, q in zip(line, line[1:]):
        along.append(along[-1] + metres(p, q))
    def m(place):
        return along[min(range(len(line)), key=lambda j: metres(line[j], place))]
    battery = plan["battery"]

    def used(to):
        down, last = 0.0, None
        for point in battery:
            if point["distanceM"] > to:
                break
            if last is not None and point["percent"] < last:
                down += last - point["percent"]
            last = point["percent"]
        return down
    return used(m(b)) - used(m(a))


def no_way_back(w, state, charger, since):
    """The new plans since [since] (plan ids before), and the ones of them that lead back to [charger], each as "id why"."""
    new = [i for i in w.server.plan_ids() if i not in since]
    why = dict(re.findall(r"plan (\S+) \w+ - .*why=(\w+)", open(w.server.log, errors="replace").read()))
    back = []
    for i in new:
        plan = w.server.call(f"/plans/{i}")["plan"]
        if any(metres((s["lat"], s["lon"]), (charger["lat"], charger["lon"])) < 300 for s in plan["stops"][1:]):
            back.append(f"{i[-6:]} {why.get(i, '?')}")
    return new, back


BACK_WORDS = ("turn back", "Way back", "You passed the charger")


def past_step(w, player, state, charger, at, after, from_m=2_200, low_ok=False, drop_ok=2.0, good=None):
    """The car passes [charger] at [at] and drives on to [after]. The battery may not jump down. Within 2 km of the charger the app may
    look for it (docs/development.md, Skipped), so from [from_m] on no new plan and no text may lead back to it. With [low_ok] a low
    battery may lead back, when no other charger is in reach, but then the screen must say that the battery is low. [drop_ok] is the
    largest drop between two looks; [good] says whether the last battery and place are not better than the plan allows."""
    def past():
        player.wait(at)
        shown, said, since, far_at, low = [], set(), None, None, None
        end_tag = None
        timeline = open(os.path.join(w.out, f"past-{at}.txt"), "a")
        while True:
            screen = dump()
            question(screen)
            now = w.battery_now(screen)
            if now is not None:
                shown.append(now)
            with player.lock:
                away = metres(player.where, (charger["lat"], charger["lon"]))
            # Each look, so that a red step can say when and where a text stood (UTC, straight metres from the charger).
            timeline.write(f"{time.strftime('%H:%M:%S', time.gmtime())} {away:.0f} m {now}% {' | '.join(t for t in BACK_WORDS if screen.has(t))}\n")
            timeline.flush()
            if since is None and away > from_m:
                since, far_at = w.server.plan_ids(), time.time()
            if since is not None:
                said |= {t for t in BACK_WORDS if screen.has(t)}
                low = low or next((n.words for n in screen.nodes if re.match(r"(Arrive with only|Not enough battery|Down to)", n.words)), None)
            if after in player.passed:
                end_tag = end_tag or time.time()
                if time.time() - end_tag > 60 or "end" in player.passed:
                    break
            time.sleep(3)
        drops = [a - b for a, b in zip(shown, shown[1:])]
        w.check(not drops or max(drops) <= drop_ok, f"the battery jumped down by {max(drops, default=0)} points, at most {drop_ok:.1f} allowed: {shown}")
        if good and shown:
            with player.lock:
                where = player.where
            ok, why = good(shown[-1], where)
            w.check(ok, why)
        if since is None:
            raise Failed(f"the car never got {from_m} m away from {charger['name']}")
        new, back = no_way_back(w, state, charger, since)
        if not (low_ok and low):
            w.check(not back, f"{len(back)} of {len(new)} new plan(s) from {from_m} m after {charger['name']} on lead back to it ({', '.join(back)})" + ("" if low_ok else ", with enough battery"))
            w.check(not said, f"from {from_m} m after the charger on the screen leads back: {', '.join(sorted(said))}" + (", and no low battery is said" if low_ok else ""))
        return f"battery {shown[0] if shown else None}% to {shown[-1] if shown else None}%, largest drop {max(drops, default=0)} of {drop_ok:.1f} allowed; from {from_m} m on {len(new)} new plan(s), {len(back)} back to {charger['name']}" + (f", the screen says why: {low}" if back and low else "")
    return past


def end_drive_step(w):
    def end():
        if not tap("End drive", True):
            sh("am", "start", "-a", "android.intent.action.VIEW", "-d", "'geo.action:?act=exit_navigation'", PACKAGE)
        time.sleep(3)
        w.check(not driving(dump()), "the drive did not end")
        return "drive ended"
    w.step("end the drive", end)


# ---- Job 5: the demo at each pace, frames 100 ms apart


PACES = ["1x", "5x", "20x", "100x"]


# 60 km before Trondheim (fake), so that even the demo at 100x drives for the whole recording.
DEMO_START = (62.9, 10.5)


def fake_road(a, b, share):
    """The place on the made-up road from [a] to [b] at [share] of it (FakeRoutes.between in FakeSources.kt)."""
    side = 0.1 * math.sin(math.pi * share) + 0.01 * math.sin(20 * math.pi * share)
    narrow = math.cos(math.radians(a[0]))
    north, east = b[0] - a[0], b[1] - a[1]
    return a[0] + north * share - east * narrow * side, a[1] + east * share + north / narrow * side


def cluster():
    """14 chargers close together beside the road of the walk demo, at 40% of it, with powers that differ, and two farther away."""
    lat, lon = fake_road(DEMO_START, (63.4305, 10.3951), 0.4)
    rng = random.Random(5)
    powers = [350, 150, 50, 22, 150, 75, 11, 300, 50, 100, 22, 150, 50, 200]
    close = [f"{lat + rng.uniform(-0.004, 0.004):.6f},{lon + rng.uniform(-0.008, 0.008):.6f},{kw}" for kw in powers]
    # And one charger 12 km before and one 12 km after them, so that Alternatives has ways with room for their labels on the map.
    apart = [f"{a:.6f},{b:.6f},{kw}" for (a, b), kw in ((fake_road(DEMO_START, (63.4305, 10.3951), 0.2), 150), (fake_road(DEMO_START, (63.4305, 10.3951), 0.6), 100))]
    return ";".join(close + apart)


def pins_now(since=0):
    """The last log of the pins of a list after uptime [since]: {"pins": {i: (x, y)}, "dots": {...}, "chosen": (i, name), "zoom": z}."""
    out = {}
    for line in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines():
        hit = re.search(r"yabrpArrow\s*:\s*(pins|dots|chosen|labels|roads) (\d+) ?(.*)", line)
        if not hit or int(hit[2]) < since:
            continue
        if hit[1] == "chosen":
            m = re.match(r"(-?\d+) zoom ([\d.]+) ?(.*)", hit[3])
            out["chosen"], out["zoom"], out["at"] = (int(m[1]), m[3]), float(m[2]), int(hit[2])
        elif hit[1] in ("labels", "roads"):
            # Each with the plan that a tap on it shows: {i: (x, y, plan)}.
            out[hit[1]] = {int(i): (int(x), int(y), int(p)) for i, x, y, p in re.findall(r"(\d+):(-?\d+):(-?\d+):(\d+)", hit[3])}
        else:
            out[hit[1]] = {int(i): (int(x), int(y)) for i, x, y in re.findall(r"(\d+):(-?\d+):(-?\d+)", hit[3])}
    return out


def uptime():
    return int(float(sh("cat", "/proc/uptime").split()[0]) * 1000)


def double_tap(x, y):
    """Two taps within the time of a double tap: two input processes that start together, the second a little later."""
    sh("sh", "-c", f"'input tap {x} {y} & sleep 0.12; input tap {x} {y}; wait'")


def sheet_top():
    """Where the sheet begins on the screen now. The map is free above it."""
    handle = dump().find("Height of the panel", exact=True)
    return handle.bounds[1] if handle else screen_size()[1]


def lower_sheet():
    """The sheet down as far as it goes, so that the map shows: its handle pulled down slowly, as a finger does."""
    for _ in range(2):
        handle = dump().find("Height of the panel", exact=True)
        if not handle or handle.bounds[1] > screen_size()[1] * 0.55:
            break
        x, y = handle.centre
        sh("input", "swipe", str(x), str(y), str(x), str(int(screen_size()[1] * 0.95)), "900")
        time.sleep(1.5)
    return sheet_top()


def duration_text(minutes):
    """As duration() of PlanText.kt."""
    m = round(minutes)
    return f"{m} min" if m < 60 else f"{m // 60} h" if m % 60 == 0 else f"{m // 60} h {m % 60} min"


def isolated(points, others, room):
    """The points of [points] without another of [others] nearer than [room] pixels."""
    return [(i, p) for i, p in points if all(j == i or abs(p[0] - q[0]) > room or abs(p[1] - q[1]) > room for j, q in others)]


def list_pins_step(w):
    """The chargers of a list are pins on the map: the strongest of close ones a pin, the others dots, and a tap chooses the right card."""
    def pins():
        screen = scroll_to("Chargers on the way", 40, find=lambda screen: screen.find("Chargers on the way", exact=True))
        tap("Chargers on the way", True, screen)
        wait_for("kW", 60)
        time.sleep(4)
        seen = first = pins_now()
        w.shot("list-pins")
        w.check(len(seen.get("dots", {})) >= 10, f"only {len(seen.get('dots', {}))} dots of the list on the map")
        w.check(seen.get("pins"), "no charger of the list is a pin")
        # Close together, the strongest wins: fewer pins than dots.
        w.check(len(seen.get("pins", {})) < len(seen.get("dots", {})), f"{len(seen.get('pins', {}))} pins for {len(seen.get('dots', {}))} dots: none gives way")
        size = screen_size()
        frames_before = len([l for l in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines() if "frame " in l])
        # Zoom in on the cluster: the dots there, with a little room so that the taps do not hit one.
        top = lower_sheet()
        seen = pins_now() or seen
        dots = [d for d in seen.get("dots", {}).values() if 0 < d[1] < top] or list(seen["dots"].values())
        cx, cy = sorted(d[0] for d in dots)[len(dots) // 2], sorted(d[1] for d in dots)[len(dots) // 2]
        taps = 0
        # The 14 chargers lie within about 800 m: close to zoom 15 they come apart.
        def apart(seen):
            room = 40 * int(os.environ.get("WALK_DENSITY", "320")) // 160
            every = list(seen.get("pins", {}).items()) + list(seen.get("dots", {}).items())
            return isolated([(i, p) for i, p in seen.get("pins", {}).items() if 150 < p[1] < top - 20], every, room)
        while taps < 9 and seen.get("zoom", 0) < 15.5 and (len(seen.get("pins", {})) < 4 or not apart(seen) or seen.get("zoom", 0) < 12.5):
            mark = uptime()
            # At the middle of the dots, a little below it: the pictures of pins stand above their places. The middle stays where it is.
            double_tap(cx, min(cy + 30, top - 40))
            taps += 1
            time.sleep(3)
            seen = pins_now(mark) or seen
            dots = [d for d in seen.get("dots", {}).values() if 0 < d[0] < size[0] and 0 < d[1] < top]
            state.setdefault("taps", []).append(f"({cx},{cy}) zoom {seen.get('zoom')} {len(seen.get('pins', {}))} pins {len(dots)} dots in sight")
            if not dots:
                break
            cx, cy = sorted(d[0] for d in dots)[len(dots) // 2], sorted(d[1] for d in dots)[len(dots) // 2]
        near = pins_now()
        w.shot("list-pins-near")
        with open(os.path.join(w.out, "list-taps.txt"), "w") as f:
            f.write(f"sheet top {top}\n" + "\n".join(state.get("taps", [])) + "\n")
        frames = len([l for l in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines() if "frame " in l]) - frames_before
        w.check(frames > 10, f"only {frames} frames while the map zoomed in")
        w.check(near.get("zoom", 0) > first.get("zoom", 99) + 1, f"the zoom went from {first.get('zoom')} to {near.get('zoom')} after {taps} double taps")
        w.check(len(near.get("pins", {})) > len(first.get("pins", {})), f"zoomed in, {len(near.get('pins', {}))} pins against {len(first.get('pins', {}))} before: close ones did not come apart")
        state["near"] = near
        return f"{len(first.get('pins', {}))} pins for {len(first.get('dots', {}))} dots at zoom {first.get('zoom')}; after {taps} double taps {len(near.get('pins', {}))} pins at zoom {near.get('zoom')}, {frames} frames while zooming"

    state = {}

    def tap_pin():
        # The map logs where the pins are when it stops moving, so the last log is where they are now.
        top = lower_sheet()
        time.sleep(2)
        near = pins_now() or state["near"]
        room = 40 * int(os.environ.get("WALK_DENSITY", "320")) // 160
        every = list(near.get("pins", {}).items()) + list(near.get("dots", {}).items())
        pins = isolated([(i, p) for i, p in near.get("pins", {}).items() if 0 < p[0] < screen_size()[0] and 150 < p[1] < top - 20], every, room)
        if not pins:
            raise Failed("no pin of the list to tap in the free part of the map")
        i, (x, y) = pins[len(pins) // 2]
        mark = uptime()
        # The icon stands on its place, so the tap goes a little above it.
        tap_xy(x, y - int(14 * int(os.environ.get("WALK_DENSITY", "320")) / 160))
        time.sleep(3)
        after = pins_now(mark)
        chosen = after.get("chosen", (None, ""))
        w.shot("list-pin-tapped")
        # The card comes into sight, but the sheet may not climb over the map with the pin that was tapped.
        climbed = sheet_top()
        sheet_lines = [l.split("yabrpArrow", 1)[1] for l in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines() if "yabrpArrow: sheet" in l and int(re.search(r"sheet (\d+)", l)[1]) >= mark]
        with open(os.path.join(w.out, "sheet-after-pin.txt"), "w") as f:
            f.write("\n".join(sheet_lines) + "\n")
        w.check(climbed >= top - 60, f"after the tap on a pin the sheet climbed from {top} to {climbed} px; the sheet log: {'; '.join(sheet_lines[:4])}")
        w.check(chosen[0] == i, f"the tap on pin {i} chose {chosen[0]}")
        screen = dump()
        w.check(chosen[1] and screen.has(chosen[1]), f"the card of {chosen[1]} is not in sight")
        state["after"] = after
        return f"pin {i} chosen, its card {chosen[1]} in sight; the sheet top {top} px before the tap, {climbed} px after"

    def tap_dot():
        # A chosen card goes into sight with a higher sheet, which covers the map.
        top = lower_sheet()
        # The log right after a choice can come before all dots are drawn. A small pan, and the log when the map stops has them all.
        mark = uptime()
        sh("input", "swipe", str(screen_size()[0] // 2), str(top // 3), str(screen_size()[0] // 2), str(top // 3 + 60), "600")
        time.sleep(3)
        after = pins_now(mark) or pins_now() or state.get("after") or state["near"]
        size = screen_size()
        icon = 32 * int(os.environ.get("WALK_DENSITY", "320")) // 160
        drawn = after.get("pins", {})
        chosen = after.get("chosen", (None,))[0]

        def covered(p):
            # A pin's picture stands above its place, so a dot just below or beside it is free.
            return any(abs(p[0] - q[0]) < icon and q[1] - 2 * icon < p[1] < q[1] + 8 for q in drawn.values())
        every = list(after.get("dots", {}).items())
        dots = isolated([(i, p) for i, p in after.get("dots", {}).items() if i not in drawn and i != chosen and not covered(p) and 0 < p[0] < size[0] and 150 < p[1] < top - 20], every, icon // 2)
        if not dots:
            return "every charger near is a pin at this zoom, no dot to tap"
        i, (x, y) = dots[0]
        mark = uptime()
        tap_xy(x, y)
        time.sleep(3)
        chosen = pins_now(mark).get("chosen", (None, ""))
        w.shot("list-dot-tapped")
        w.check(chosen[0] == i, f"the tap on dot {i} at ({x},{y}) chose {chosen[0]}; the dots then: {after.get('dots')}, the pins: {drawn}")
        w.check(chosen[1] and dump().has(chosen[1]), f"the card of {chosen[1]} is not in sight")
        return f"dot {i} chosen, its card {chosen[1]} in sight"

    def zoom_out():
        try:
            return zoom_out_inside()
        finally:
            # The demo empties the log, so the lines of the list go into a file first.
            with open(os.path.join(w.out, "list-log.txt"), "w") as f:
                f.write(adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=60))
            # Back to the plan for the demo, also when a check failed.
            for _ in range(3):
                if dump().find("Demo", exact=True):
                    break
                sh("input", "keyevent", "KEYCODE_BACK")
                time.sleep(1.5)

    def zoom_out_inside():
        lower_sheet()
        screen = dump()
        node = screen.find("Show the whole trip", exact=True)
        if not node:
            raise Failed("no Show the whole trip after zooming in")
        mark = uptime()
        tap_xy(*node.centre)
        time.sleep(4)
        far = pins_now(mark)
        w.shot("list-pins-far")
        w.check(far.get("zoom", 99) < state["near"].get("zoom", 0), f"the zoom did not go out: {far.get('zoom')} after {state['near'].get('zoom')}")
        return f"zoom {far.get('zoom')}, {len(far.get('pins', {}))} pins, {len(far.get('dots', {}))} dots"

    return [("Chargers on the way: pins and dots, zoom in", pins), ("tap a pin: its card", tap_pin), ("tap a dot: its card", tap_dot), ("zoom out", zoom_out)]


def cards(screen):
    """The cards of the page of Alternatives, in their order: wide clickable boxes in the sheet."""
    width = screen_size()[0]
    return sorted((n for n in screen.nodes if n.clickable and n.bounds[2] - n.bounds[0] > width * 0.75 and n.bounds[3] - n.bounds[1] > 150 and n.bounds[1] > sheet_top_of(screen)), key=lambda n: n.bounds[1])


def sheet_top_of(screen):
    handle = screen.find("Height of the panel", exact=True)
    return handle.bounds[1] if handle else 0


def shown_card(screen, plan=None):
    """The plan whose card has the border, which alone has Use: 0 for the best, k for alternative k, known by the time on the card. The
    sheet goes up and the list scrolls until Use is in sight."""
    try:
        screen = scroll_to("Use this way", 30, find=lambda screen: screen.find("Use this way", exact=True))
    except Failed:
        return None
    use = screen.find("Use this way", exact=True)
    card = next((n for n in cards(screen) if n.bounds[1] <= use.bounds[1] and use.bounds[3] <= n.bounds[3]), None)
    if card is None or plan is None:
        return None
    inside = [n.words for n in screen.nodes if n.words and card.bounds[1] <= n.bounds[1] and n.bounds[3] <= card.bounds[3]]
    times = [duration_text(t["totals"]["totalMinutes"]) for t in [plan] + plan.get("alternatives", [])]
    first = next((w.lstrip("~") for w in inside if re.fullmatch(r"~?(\d+ h )?\d+ (min|h)|~?\d+ h", w)), None)
    hits = [k for k, t in enumerate(times) if t == first]
    if len(hits) > 1:
        # The same time: the name on the card tells them apart, Best plan or that of the alternative.
        names = ["Best plan"] + [a.get("name") for a in plan.get("alternatives", [])]
        named = [k for k in hits if names[k] and names[k] in inside]
        hits = named or hits
    return hits[0] if len(hits) == 1 else (tuple(hits) if hits else None)


def alternatives_steps(w, state):
    """Alternatives on the real map: the pale road of another plan and its label show it, the right card gets the border, Back leaves the
    plan as it was, and Use takes the way that is shown. One way takes the made-up ferry and one goes round it."""
    def open_them():
        screen = dump()
        if not screen.has("Back to the trip"):
            sh("input", "keyevent", "KEYCODE_BACK")
            time.sleep(1)
        need_tap("Back to the trip", 20)
        time.sleep(1)
        # Little battery, so that the plan needs a charge and the chargers beside the road give other ways.
        state["battery"] = w.set_battery(25)
        w.plan()
        state["best"] = w.server.call(f"/plans/{w.server.plan_ids()[-1]}")["plan"]
        screen = scroll_to("Alternatives", 40, find=lambda screen: screen.find("Alternatives", exact=True))
        tap("Alternatives", True, screen)
        screen = wait_for("Back to the plan", 20)
        time.sleep(3)
        w.shot("alternatives")
        found = cards(screen)
        w.check(len(found) >= 2, f"{len(found)} cards on the page of Alternatives")
        first = shown_card(screen, state["best"])
        w.check(first == 0 or isinstance(first, tuple) and 0 in first, f"the card with the border is {first}, not the best plan")
        ways = [state["best"]] + state["best"].get("alternatives", [])
        ferry = [any(s.get("ferries") for s in way["stops"]) for way in ways]
        w.check(any(ferry) and not all(ferry), f"no pair of ways with and without the ferry: {ferry}")
        w.check(sum(1 for way in ways if way.get("polyline")) >= 2, "fewer than two ways with a road of their own")
        return f"{len(found)} ways in sight; the best plan has the border; ferry on each way: {ferry}; names: {[way.get('name', 'best') for way in ways]}"

    def tap_map(kind):
        def do():
            top = lower_sheet()
            mark = uptime()
            time.sleep(2)
            seen = pins_now(mark) or pins_now()
            shown = state.get("shown", 0)
            places = [(i, p) for i, p in seen.get(kind, {}).items() if p[2] != shown and 0 < p[0] < screen_size()[0] and 150 < p[1] < top - 20]
            if not places:
                raise Failed(f"no {kind[:-1]} of another plan in the free part of the map: {seen.get(kind)}")
            i, (x, y, plan) = places[0]
            # A label stands above its place, a road is where it is.
            tap_xy(x, y - (14 * int(os.environ.get("WALK_DENSITY", "320")) // 160 if kind == "labels" else 0))
            time.sleep(3)
            w.shot(f"alternatives-{kind}")
            now = shown_card(dump(), state["best"])
            w.check(now == plan or isinstance(now, tuple) and plan in now, f"the tap on the {kind[:-1]} of plan {plan} gave the border to card {now}")
            lower_sheet()
            state["shown"] = plan
            return f"the {kind[:-1]} of plan {plan} tapped, card {now} has the border"
        return do

    def back():
        state["shown"] = 0
        need_tap("Back to the plan", 10)
        time.sleep(2)
        screen = dump()
        names = [s["name"] for s in state["best"]["stops"] if s.get("charger")]
        w.check(all(screen.has(n.split(",")[0]) for n in names[:1]) or screen.has("Best plan"), f"after Back the plan is not the best one with {names}")
        w.check(screen.has("Best plan"), "after Back the plan page does not show Best plan")
        return "Back: the plan is as before (" + ", ".join(names) + ")"

    def use():
        state["shown"] = 0
        screen = scroll_to("Alternatives", 40, find=lambda screen: screen.find("Alternatives", exact=True))
        tap("Alternatives", True, screen)
        wait_for("Back to the plan", 20)
        tap_map("labels")()
        k = state.get("shown")
        screen = scroll_to("Use this way", 30, find=lambda screen: screen.find("Use this way", exact=True))
        tap_desc(screen, "Use this way")
        screen = wait_for("Start drive", 40)
        w.shot("alternative-used")
        alt = state["best"]["alternatives"][k - 1] if k else None
        names = [s["name"].split(",")[0] for s in (alt or state["best"])["stops"] if s.get("charger")]
        w.check(names and all(scroll_to(n, 20, find=lambda screen, n=n: screen.find(n)) for n in names[:1]), f"the plan does not have the chargers of way {k}: {names}")
        return f"Use took way {k} with {', '.join(names)}"

    # The label of another way shows it. While a way that nobody has checked is shown, the road of the best plan is pale below it.
    return [("Alternatives: the best plan has the border", open_them), ("tap the label of another way", tap_map("labels")),
            ("tap the pale road of the best plan", tap_map("roads")), ("Back: the plan as before", back), ("Use the way that is shown", use)]


def job_demo(w):
    w.parked.point = DEMO_START
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan 60 km", plan_step(w, state, shops=False, battery=None))
    for name, step in list_pins_step(w):
        w.step(name, step, stop_on_fail=False)
    for pace in PACES:
        w.step(f"demo at {pace}", demo_step(w, pace), stop_on_fail=False)
    for name, step in alternatives_steps(w, state):
        w.step(name, step, stop_on_fail=False)


def demo_step(w, pace):
    def demo():
        screen = dump()
        if not screen.has("Demo"):
            # Back to the plan after the demo before.
            sh("input", "keyevent", "KEYCODE_BACK")
            time.sleep(1)
        need_tap("Demo", 15, exact=True)
        need_tap(pace, 10, exact=True)
        need_tap("Start demo", 10, exact=True)
        adb("logcat", "-c")
        time.sleep(1)
        name = re.sub(r"[^0-9a-z]+", "", pace.split(",")[0])
        frames = os.path.join(w.out, "frames", name)
        os.makedirs(frames, exist_ok=True)
        # screenrecord writes a frame only when the screen changes, so a still end makes the video shorter.
        sh("screenrecord", "--time-limit", "6", "--bit-rate", "4000000", f"/sdcard/{name}.mp4", timeout=30)
        adb("pull", f"/sdcard/{name}.mp4", os.path.join(frames, "demo.mp4"), timeout=60)
        import imageio_ffmpeg
        run(imageio_ffmpeg.get_ffmpeg_exe(), "-loglevel", "error", "-i", os.path.join(frames, "demo.mp4"), "-vf", "fps=10,scale=240:-2", os.path.join(frames, "f%03d.png"), timeout=120)
        moving, still, count = frame_motion(frames)
        arrow = arrow_path(adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30))
        with open(os.path.join(frames, "arrow.txt"), "w") as f:
            f.write("\n".join(" ".join(map(str, p)) for p in arrow) + "\n")
        back, uneven, ratios = arrow_faults(arrow, int(re.match(r"\d+", pace)[0]))
        w.check(len(ratios) >= 4, f"the arrow and the car drove together in only {len(ratios)} half seconds")
        w.check(not back, f"the arrow went backwards {len(back)} times, up to {max(back, default=0):.0f} m")
        w.check(len(uneven) <= 1, f"the arrow did not keep up with the car: {len(uneven)} of {len(ratios)} half seconds off 0.75 to 1.33 times its speed, {[round(r, 2) for r in ratios]}")
        if not tap("End drive", True):
            sh("am", "start", "-a", "android.intent.action.VIEW", "-d", "'geo.action:?act=exit_navigation'", PACKAGE)
        time.sleep(2)
        return f"{count} frames 100 ms apart, {moving} changed, longest still {still * 100} ms; arrow with the car in {len(ratios) - len(uneven)} of {len(ratios)} half seconds ({min(ratios, default=0):.2f} to {max(ratios, default=0):.2f} of its speed), {len(back)} steps back"
    return demo


def arrow_path(log):
    """What LibreMap logs: each frame's arrow and each position of the car, as (kind, ms, lat, lon)."""
    out = []
    for line in log.splitlines():
        other = re.search(r"yabrpArrow\s*:\s*(frame|seen) (\d+)(?: (true|false))?", line)
        if other:
            out.append((other[1], int(other[2])) + ((other[3] == "true",) if other[1] == "seen" else ()))
            continue
        hit = re.search(r"yabrpArrow\s*:\s*(arrow|fix) (\d+) (-?[\d.]+) (-?[\d.]+)(?: (\S+))?", line)
        if hit:
            speed = float(hit[5]) if hit[5] and hit[5] != "null" else None
            out.append((hit[1], int(hit[2]), float(hit[3]), float(hit[4])) + ((speed,) if hit[1] == "fix" else ()))
    return out


def arrow_faults(path, pace):
    """Steps of the arrow back by over 3 m, and its speed in each half second against that of the car times the pace of the demo.
    The car tells its speed with each position. A gliding arrow keeps up with it, also where the planned speed changes."""
    arrow = [p[1:4] for p in path if p[0] == "arrow"]
    fixes = [p[1:] for p in path if p[0] == "fix" and len(p) > 4 and p[4] is not None]
    steps = [(metres(a[1:], b[1:]), (b[1] - a[1], b[2] - a[2])) for a, b in zip(arrow, arrow[1:])]
    back = []
    for (m0, d0), (m1, d1) in zip(steps, steps[1:]):
        if m0 > 0.3 and m1 > 3 and d0[0] * d1[0] + d0[1] * d1[1] * math.cos(math.radians(arrow[0][1])) ** 2 < 0:
            back.append(m1)
    # Half seconds by the clock of the frames, each with its own first and last frame, so that a late frame does not count as slow.
    halves = {}
    for a, b in zip(arrow, arrow[1:]):
        halves.setdefault((b[0] - arrow[0][0]) // 500, []).append((a, b))
    ratios = []
    # Not the first and the last half second: the demo starts there, or the recording ends in the middle.
    for key in sorted(halves)[1:-1]:
        pairs = halves[key]
        seconds = (pairs[-1][1][0] - pairs[0][0][0]) / 1000
        start, end = pairs[0][0][0], pairs[-1][1][0]
        # The speed that the car told before the half second and during it: the planned speed can change in the middle.
        told = [f[3] for f in fixes if start <= f[0] <= end] + [next((f[3] for f in reversed(fixes) if f[0] < start), None)]
        told = [v for v in told if v]
        if seconds > 0.2 and told and max(told) * pace > 1:
            v = sum(metres(a[1:], b[1:]) for a, b in pairs) / seconds / pace
            # 1 within the speeds told, else how far outside them.
            ratios.append(v / min(told) if v < min(told) else v / max(told) if v > max(told) else 1.0)
    uneven = [r for r in ratios if not 0.75 <= r <= 1.33]
    return back, uneven, ratios


def frame_motion(folder):
    """Frames that differ from the one before, the longest run of equal frames, and the number of frames. Writes strip.png."""
    from PIL import Image, ImageChops
    names = sorted(f for f in os.listdir(folder) if f.startswith("f") and f.endswith(".png"))
    moving, still, run_now, before = 0, 0, 0, None
    images = []
    for name in names:
        image = Image.open(os.path.join(folder, name)).convert("L")
        images.append(image)
        if before is not None:
            diff = ImageChops.difference(image, before).getbbox()
            if diff:
                moving += 1
                run_now = 0
            else:
                run_now += 1
                still = max(still, run_now)
        before = image
    if images:
        w, h = images[0].size
        cols = 10
        strip = Image.new("L", (cols * w, ((len(images) + cols - 1) // cols) * h), 255)
        for i, image in enumerate(images):
            strip.paste(image, ((i % cols) * w, (i // cols) * h))
        strip.save(os.path.join(folder, "strip.png"))
    return moving, still, len(names)


# ---- Job 6: screen off, another app in front, the app killed during a drive


def job_interrupt(w):
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan with a charge stop", plan_step(w, state))
    plan = state["plan"]
    charger = next(s for s in plan["stops"] if s["kind"] == "charger")
    line = decode(plan["polyline"])
    mark = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"])))
    # Slowly to the charger, so that the screen, the other app and the kill all come before it.
    drive = Drive(seed=13)
    drive.put(line[0], 0.0, "start")
    drive.stand(4)
    drive.along(line[:mark + 1], 25, slow_end_m=200, tag="road")
    drive.stand(4, "charger")
    drive.stand(60)
    # Early, before the planned end of the charge, the car drives on without a dongle that could tell what it charged.
    # 3.5 km on the road out, past the 2 km within which the app may still look for the charger.
    after, gone = mark, 0.0
    while after < len(line) - 1 and gone < 3_500:
        gone += metres(line[after], line[after + 1])
        after += 1
    drive.along(line[mark:after + 1], 60, tag="left")
    drive.stand(20, "away")
    drive.save(os.path.join(w.out, "positions.csv"))
    w.step("start the drive", start_step(w, state, drive))
    player = state["player"]

    def left():
        """The battery % of the drive."""
        return w.battery_now(dump())

    def ongoing():
        out = sh("dumpsys", "notification", "--noredact")
        return any(PACKAGE in line for line in out.splitlines() if "pkg=" in line)

    def screen_off():
        sh("input", "keyevent", "KEYCODE_SLEEP")
        time.sleep(35)
        w.check(ongoing(), "no notification of the drive while the screen is off")
        sh("input", "keyevent", "KEYCODE_WAKEUP")
        sh("wm", "dismiss-keyguard")
        time.sleep(3)
        screen = wait_driving(20)
        return f"screen off 35 s, the drive is in front again, battery {w.battery_now(screen)}%"

    w.step("screen off during the drive", screen_off, stop_on_fail=False)

    def other_app():
        sh("am", "start", "-a", "android.settings.SETTINGS")
        time.sleep(35)
        w.check(ongoing(), "no notification of the drive while Settings is in front")
        sh("am", "start", "-n", ACTIVITY)
        screen = wait_driving(20)
        return f"Settings in front 35 s, back in the drive, battery {w.battery_now(screen)}%"

    w.step("another app in front during the drive", other_app, stop_on_fail=False)

    def killed():
        before = left()
        pid = sh("pidof", PACKAGE).strip()
        if not pid:
            raise Failed("the app does not run")
        # What Android does to an app when it needs the memory: no warning, no callback.
        sh("run-as", PACKAGE, "kill", "-9", pid)
        time.sleep(10)
        sh("am", "start", "-n", ACTIVITY)
        time.sleep(4)
        screen = dump()
        unstick(screen)
        resumed = driving(screen) or wait_driving(15, quiet=True)
        if w.check(resumed, "the drive is gone after the restart (F2)"):
            screen = dump()
        else:
            # As a person would: the trip is still there, so start it again.
            tap("to Trondheim") or tap("Trondheim")
            need_tap("Start drive", 20, exact=True)
            screen = wait_driving(30)
        end = time.time() + 30
        while screen.has("Waiting for GPS") and time.time() < end:
            time.sleep(2)
            screen = dump()
        w.check(not screen.has("Waiting for GPS"), "still waiting for GPS 30 s after the restart")
        after = w.battery_now(screen)
        w.check(after is not None, "no battery after the restart")
        w.check(screen.has(charger["name"]) or screen.has("Charge here"), f"the next stop is not {charger['name']}")
        w.check(turn_words(screen) or screen.has("Charge here"), "no turn card after the restart")
        return f"battery {before}% before, {after}% after; next stop {charger['name']}" + ("" if resumed else "; Start drive by hand")

    w.step("the app killed during the drive", killed, stop_on_fail=False)

    def at_charger():
        player.wait("charger")
        screen = wait_for("Charge to", 40, "The car charges here")
        w.check(not screen.has("You passed the charger", "Did you charge"), "the charge stop counts as done or passed")
        return "at the charger, the charge stop is still open"

    w.step("the charge stop is not taken as done", at_charger, stop_on_fail=False)
    def go_on():
        """Within 2 km yabrp looks for the charger. One tap on Skip ends that at once, and no new plan leads back."""
        player.wait("left")
        end, node, seen = time.time() + 180, None, set()
        while time.time() < end and "away" not in player.passed:
            screen = dump()
            question(screen)
            seen |= {t for t in BACK_WORDS if screen.has(t)}
            node = screen.find("Skip this charger and go on without it", exact=True) or screen.find("Skip this stop and leave without a charge", exact=True)
            if node:
                break
            time.sleep(2)
        else:
            w.shot("no-skip")
            raise Failed(f"no Skip (go on without the charger) after the car left it; the screen showed: {', '.join(sorted(seen)) or 'nothing that leads back'}")
        notes = []
        for _ in range(3):
            mark = uptime()
            tap_xy(*node.centre)
            time.sleep(2)
            # A question that opened just before the finger takes the tap in its first half second, on purpose: Skip was never pressed.
            taken = [l for l in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines()
                     if "taken by a sheet that has just opened" in l and int(re.search(r"finger (\d+)", l)[1]) >= mark - 100]
            if not taken:
                break
            screen = dump()
            notes.append(f"the tap on Skip was taken by a question that had just opened ({question(screen) or 'gone'}), so Skip again")
            screen = dump()
            node = screen.find("Skip this charger and go on without it", exact=True) or screen.find("Skip this stop and leave without a charge", exact=True)
            if not node:
                break
        tapped, since = time.time(), w.server.plan_ids()
        time.sleep(3)
        still = [t for t in BACK_WORDS if dump().has(t)]
        w.check(not still, f"5 s after Skip the screen still leads back: {', '.join(still)}")
        said = set()
        while "away" not in player.passed:
            screen = dump()
            question(screen)
            said |= {t for t in BACK_WORDS if screen.has(t)}
            time.sleep(3)
        new, back = no_way_back(w, state, charger, since)
        # A plan for a low battery may lead back when no other charger is in reach ahead. Looking for the passed charger may not.
        wrong = [b for b in back if not b.endswith(" low")]
        w.check(not said, f"after Skip the screen led back again: {', '.join(sorted(said))}")
        w.check(not wrong, f"{len(wrong)} of {len(new)} new plan(s) after Skip lead back to {charger['name']} without a low battery: {', '.join(wrong)}")
        return f"Skip ended Way back; {len(new)} new plan(s) after it" + (f", {len(back)} back to {charger['name']} for a low battery" if back else "") + (f"; {'; '.join(notes)}" if notes else "")

    w.step("leave the charger early, then Skip on Way back", go_on, stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


def driving(screen):
    """The screen of a drive: the battery pill ("Battery now 12%, ...") or the sound button, which hides when there is no room."""
    return any(re.match(r"Battery now \d+%", n.words) or n.words.startswith("Sound:") for n in screen.nodes)


def wait_driving(seconds, quiet=False):
    end = time.time() + seconds
    while True:
        screen = dump()
        if driving(screen):
            return screen
        if time.time() > end:
            if quiet:
                return None
            raise Failed(f"no drive on the screen after {seconds} s")
        time.sleep(1)


# ---- Job: the fake dongle of debug builds


def car_line(mode, soc, current, volts=13.5):
    return f"volts={volts} mode={mode} soc={soc:.1f} voltage=360 current={current} tmax=18 tmin=16"


def job_dongle(w):
    """A drive with the car's own values: from the battery at home to a low arrival, a fast charge with Read and Always, and its end."""
    def setup():
        w.install(os.environ["WALK_NEW_APK"])
        fake_car(car_line(1, START_BATTERY, 20))
        return w.setup()

    w.step("install, a fake dongle, set up", setup)

    def at_home():
        need_tap("Settings", 10, exact=True)
        need_tap("Vehicle", 10)
        screen = scroll_to(FAKE_DONGLE, 30)
        screen = wait_for("Reads the battery", 30)
        sh("input", "keyevent", "KEYCODE_BACK")
        sh("input", "keyevent", "KEYCODE_BACK")
        return f"{FAKE_DONGLE}: reads the battery"

    w.step("the dongle reads the car at home", at_home)
    state = {}
    # The battery of the plan is the one that the car tells.
    w.step("plan with a charge stop", plan_step(w, state, shops=False, battery=None))
    plan = state["plan"]
    charger = next(s for s in plan["stops"] if s["kind"] == "charger")
    line = decode(plan["polyline"])
    mark = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"])))

    # The positions, and what the car tells at each of them.
    d, cars = Drive(seed=17), []
    def put_rows(make, car):
        before = len(d.rows)
        make()
        cars.extend(car(i, len(d.rows) - before) for i in range(len(d.rows) - before))
    put_rows(lambda: (d.put(line[0], 0.0, "start"), d.stand(4)), lambda i, n: car_line(1, START_BATTERY, 20))
    # Faster empty than planned: down to 6% 600 m before the charger, so the arrival is too low.
    put_rows(lambda: d.along(line[:mark + 1], 50, slow_end_m=200, tag="road"), lambda i, n: car_line(1, max(6.0, START_BATTERY - 6.0 * i / max(1, n * 0.7)), 60))
    put_rows(lambda: d.stand(4, "charger"), lambda i, n: car_line(1, 6.0, 0))
    # A DC charge of 38 kW for 4 minutes, so that Read comes in time also after the warning for the charger has ended (2 minutes).
    put_rows(lambda: d.stand(240, "charging"), lambda i, n: car_line(6, 6.0 + 25.0 * i / max(1, n), -105))
    put_rows(lambda: d.stand(20, "unplugged"), lambda i, n: car_line(1, 31.0, 0))
    put_rows(lambda: d.along(line[mark:], 90, slow_end_m=300, tag="on"), lambda i, n: car_line(1, 31.0 - 3.0 * i / max(1, n), 50))
    put_rows(lambda: d.stand(30, "destination"), lambda i, n: car_line(1, 28.0, 0))
    d.save(os.path.join(w.out, "positions.csv"))
    with open(os.path.join(w.out, "car.txt"), "w") as f:
        f.write("\n".join(cars) + "\n")

    def start():
        w.check(round(plan["stops"][0]["departurePercent"]) == START_BATTERY, f"the plan starts with {plan['stops'][0]['departurePercent']}%, the car tells {START_BATTERY}%")
        need_tap("Start drive", 20, exact=True)
        time.sleep(2)
        if dump().has("Your trip starts where you are"):
            tap("Continue", True)
        w.parked.stopped = True
        state["player"] = Player(d.rows, cars)
        state["player"].start()
        wait_driving(30)
        return "driving"

    w.step("start the drive", start)
    player = state["player"]

    def from_car():
        player.wait("road")
        time.sleep(20)
        screen = dump()
        said = next((n.words for n in screen.nodes if n.words.startswith("Battery now")), "")
        w.check("car" in said.lower(), f"the battery is not from the car: {said}")
        return said

    w.step("the battery comes from the car", from_car, stop_on_fail=False)

    def low():
        seen, kept, shown = None, False, []
        while "charger" not in player.passed and not seen:
            screen = dump()
            seen = next((n.words for n in screen.nodes if re.match(r"(Arrive with only|Not enough battery|Down to)", n.words)), None)
            now = w.battery_now(screen)
            with player.lock:
                told = player.cars[len(player.history) - 1].split("soc=")[1].split()[0]
            # The battery on the screen against what the car told last, for the note of the step.
            shown.append(f"{now}/{float(told):.0f}")
            if not seen and not kept and now is not None and now <= 8:
                # The screen when the car is clearly too low, for the report of a missing warning.
                w.shot("low-without-warning")
                kept = True
            time.sleep(2)
        if not seen:
            raise Failed(f"no low warning before the charger, though the car told 6%; shown/told: {' '.join(shown)}")
        question(dump())
        return f"warned: {seen}; shown/told: {' '.join(shown)}"

    w.step("low arrival from the car's values", low, stop_on_fail=False)

    def read():
        arrived = player.wait("charger")
        player.wait("charging")
        # At the charger the warning for it ends by itself within about 2 minutes, and none for a stop after it may start.
        later, stayed, end = [], None, time.time() + 180
        while time.time() < end:
            screen = dump()
            title = next((n.words for n in screen.nodes if re.match(r"(Arrive with only|Not enough battery|Down to)", n.words)), None)
            if title and charger["name"] not in title:
                later.append(title)
                question(screen)
                continue
            if title and time.time() - arrived > 130:
                stayed = title
                question(screen)
                continue
            # The card of Read: its words are one description for TalkBack.
            if not title and screen.has("Fast charging") and screen.find("Read", exact=True):
                break
            time.sleep(2)
        else:
            raise Failed("no card with Read at the DC charge in 3 minutes" + (f"; warnings for later stops: {'; '.join(later)}" if later else ""))
        w.check(not later, f"a warning for a stop after the charger while the car stands there: {'; '.join(later)}")
        w.check(stayed is None, f"the warning for the charger stayed over 2 minutes after the arrival: {stayed}")
        asked = later + ([stayed] if stayed else [])
        w.check(not any(re.fullmatch(r"\d+ kW", n.words) for n in screen.nodes), "a kW before Read")
        tap("Read", True, screen)
        return "a DC charge asks for Read, and Read was tapped" + (f" after Ignore to: {'; '.join(asked)}" if asked else "")

    w.step("a fast charge waits for Read", read, stop_on_fail=False)

    def kw():
        end = time.time() + 60
        while time.time() < end:
            screen = dump()
            power = next((n.words for n in screen.nodes if re.fullmatch(r"\d+ kW", n.words)), None)
            if power:
                break
            time.sleep(2)
        else:
            raise Failed("no kW within 60 s of Read")
        w.check(power == "38 kW", f"the charge shows {power}, the car charges with 37.8 kW")
        always = tap("Always", True, screen)
        w.check(always, "no offer Always after Read")
        return f"{power}; Always tapped" if always else power

    w.step("the charge shows its kW, and Always", kw, stop_on_fail=False)

    def rising():
        player.wait("unplugged")
        screen = dump()
        now = w.battery_now(screen)
        w.check(now is not None and now >= 25, f"the battery shows {now}% at the end of a charge to 31%")
        return f"battery {now}% at the end of the charge"

    w.step("the battery rises while it charges", rising, stop_on_fail=False)

    def charge_end():
        asked = None
        while "destination" not in player.passed:
            screen = dump()
            asked = asked or next((n.words for n in screen.nodes if re.match(r"(Did you charge|Charged at)", n.words)), None)
            question(screen)
            time.sleep(3)
        screen = dump()
        now = w.battery_now(screen)
        w.check(asked is None, f"the car told the charge, and still asked: {asked}")
        w.check(now is not None and now >= 26, f"the battery shows {now}% at the destination, the car tells 28%")
        return f"no question about the charge; battery {now}% at the destination"

    w.step("the end of the charge is known without a question", charge_end, stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)

    def switch_on():
        need_tap("Settings", 10, exact=True)
        need_tap("Vehicle", 10)
        # The dongle has a page of its own, behind the row Dongle.
        tap("Dongle", False, scroll_to("Dongle", 30))
        screen = scroll_to("Read battery while charging", 30)
        label = screen.find("Read battery while charging")
        row = next((n for n in screen.nodes if n.checked and n.bounds[1] <= label.bounds[1] and label.bounds[3] <= n.bounds[3]), None)
        w.check(row is not None, "the switch Read battery while charging is off after Always")
        return "Read battery while charging is on"

    w.step("Always turned on Read battery while charging", switch_on, stop_on_fail=False)


# 21 km south of Trondheim (fake). Chargers stand every 15 to 22 km, so a plan with a charge stop could not have a long leg. With
# 26% the plan reaches Trondheim without one, with a little more than the minimum of 10%.
FAR_START = (63.24, 10.5)
FAR_BATTERY = 26
FAR_MORE = 1.4


def job_dongle_far(w):
    """At a real car's rate: over 20 km to Trondheim, the car uses 40% more than planned, and the warning must come km before."""
    w.parked.point = FAR_START

    def setup():
        w.install(os.environ["WALK_NEW_APK"])
        fake_car(car_line(1, FAR_BATTERY, 20))
        return w.setup()

    w.step("install, a fake dongle, set up", setup)
    state = {}
    w.step("plan over 20 km", plan_step(w, state, shops=False, battery=None))
    plan = state["plan"]
    goal = plan["stops"][-1]
    line = decode(plan["polyline"])
    battery = plan["battery"]

    def planned(m):
        """The battery that the plan expects after [m] metres of road."""
        after = next((i for i, b in enumerate(battery) if b["distanceM"] >= m), len(battery) - 1)
        a, b = battery[max(0, after - 1)], battery[after]
        part = 0 if b["distanceM"] == a["distanceM"] else (m - a["distanceM"]) / (b["distanceM"] - a["distanceM"])
        return a["percent"] + (b["percent"] - a["percent"]) * min(1, max(0, part))

    d, cars = Drive(seed=19), []
    d.put(line[0], 0.0, "start")
    d.stand(4)
    d.along(line, 100, slow_end_m=300, tag="road")
    d.stand(30, "destination")
    driven = 0.0
    for i, row in enumerate(d.rows):
        if i:
            driven += metres(d.rows[i - 1][1:3], row[1:3])
        use = max(0.0, FAR_BATTERY - planned(driven))
        cars.append(car_line(1, max(0.0, FAR_BATTERY - FAR_MORE * use), 30 if row[3] > 1 else 0))
    d.save(os.path.join(w.out, "positions.csv"))
    with open(os.path.join(w.out, "car.txt"), "w") as f:
        f.write("\n".join(cars) + "\n")
    told_at_end = float(cars[-1].split("soc=")[1].split()[0])

    def start_drive():
        w.check(not any(s["kind"] == "charger" for s in plan["stops"]), "the plan has a charge stop")
        w.check(driven >= 15_000, f"only {driven / 1000:.1f} km")
        w.check(round(plan["stops"][0]["departurePercent"]) == FAR_BATTERY, f"the plan starts with {plan['stops'][0]['departurePercent']}%, the car tells {FAR_BATTERY}%")
        w.check(told_at_end < goal["minimumPercent"] - 2, f"the car arrives with {told_at_end:.1f}%, not clearly below the minimum {goal['minimumPercent']}%")
        need_tap("Start drive", 20, exact=True)
        time.sleep(2)
        if dump().has("Your trip starts where you are"):
            tap("Continue", True)
        w.parked.stopped = True
        state["player"] = Player(d.rows, cars)
        state["player"].start()
        wait_driving(30)
        return f"{driven / 1000:.1f} km, planned arrival {goal['arrivalPercent']:.1f}% (minimum {goal['minimumPercent']:.0f}%), the car will arrive with {told_at_end:.1f}%"

    w.step("start the drive", start_drive)
    player = state["player"]

    def warned():
        seen, shown, left = None, [], 0.0
        while "destination" not in player.passed and not seen:
            screen = dump()
            seen = next((n.words for n in screen.nodes if re.match(r"(Arrive with only|Not enough battery|Down to)", n.words)), None)
            with player.lock:
                where, told = player.where, player.cars[len(player.history) - 1].split("soc=")[1].split()[0]
            shown.append(f"{w.battery_now(screen)}/{float(told):.0f}")
            if seen:
                here = min(range(len(line)), key=lambda j: metres(line[j], where))
                left = sum(metres(line[j], line[j + 1]) for j in range(here, len(line) - 1)) / 1000
            time.sleep(5)
        if not seen:
            w.shot("no-warning-at-the-destination")
            raise Failed(f"no low warning in {driven / 1000:.0f} km, though the car used 40% more than planned; shown/told: {' '.join(shown)}")
        question(dump())
        w.check(left >= 3, f"the warning came only {left:.1f} km before the destination")
        return f"warned {left:.1f} km before the destination: {seen}; shown/told: {' '.join(shown)}"

    w.step("a low warning km before the destination", warned, stop_on_fail=False)

    def arrived():
        player.wait("destination")
        time.sleep(15)
        question(dump())
        now = w.battery_now(dump())
        w.check(now is not None and abs(now - told_at_end) <= 1.5, f"the battery shows {now}% at the destination, the car tells {told_at_end:.1f}%")
        return f"battery {now}% at the destination, the car tells {told_at_end:.1f}%"

    w.step("the battery of the car at the destination", arrived, stop_on_fail=False)
# ---- The long walk, before a release: 40 minutes of driving with what made the map stand still in 9.0


# South of Oslo (fake), so that the first 55 km of the road to Lillehammer (fake) have a charge stop with 35%.
LONG_START = (59.85, 10.75)
LONG_KM = 55
DETOURS_KM = (8, 26, 44)


def detour(d, line, at, kmh):
    """Leaves the road at [line] index [at] for 1 km to the right and comes back."""
    a, b = line[max(0, at - 1)], line[at]
    k = metres(a, b) or 1
    north, east = (b[0] - a[0]) / k, (b[1] - a[1]) / k
    side = (-east * math.cos(math.radians(b[0])), north / math.cos(math.radians(b[0])))
    out = [(b[0] + side[0] * m, b[1] + side[1] * m) for m in range(0, 1001, 100)]
    d.along(out, kmh * 0.7, tag="detour")
    d.along(list(reversed(out)), kmh * 0.7)


def job_long(w):
    w.parked.point = LONG_START
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan to Lillehammer", plan_step(w, state, shops=False, battery=35, to="Lillehammer"))
    plan = state["plan"]
    line = decode(plan["polyline"])
    along = [0.0]
    for a, b in zip(line, line[1:]):
        along.append(along[-1] + metres(a, b))
    end = next((i for i, m in enumerate(along) if m >= LONG_KM * 1000), len(line) - 1)
    charger = next((s for s in plan["stops"] if s["kind"] == "charger"), None)
    stop_at = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"]))) if charger else None
    cuts = sorted({next(i for i, m in enumerate(along) if m >= km * 1000) for km in DETOURS_KM if km * 1000 < along[end]} | ({stop_at} if stop_at and stop_at < end else set()))
    d = Drive(seed=23)
    d.put(line[0], 0.0, "start")
    d.stand(4)
    begin = 0
    for cut in cuts:
        d.along(line[begin:cut + 1], 95)
        if cut == stop_at:
            d.stand(4, "charger")
            # Three minutes without values, then on before the planned end: the labels of the charge stop change. The planned charge
            # can be half an hour, which would leave no time for the rest of the drive.
            d.stand(180)
        else:
            detour(d, line, cut, 95)
        begin = cut
    d.along(line[begin:end + 1], 95, slow_end_m=300)
    d.stand(20, "end")
    d.save(os.path.join(w.out, "positions.csv"))
    print(f"    long drive of {d.t / 60:.1f} min, {len(d.rows)} positions, charge stop {'yes' if stop_at else 'no'}", flush=True)
    w.step("start the drive", start_step(w, state, d))
    player = state["player"]
    began = time.time()

    def until(minute):
        """Drives on, and looks at the screen now and then as a driver would, up to [minute] of the drive."""
        def drive():
            asked = []
            while time.time() < began + minute * 60 and "end" not in player.passed:
                screen = dump()
                q = question(screen)
                if q:
                    asked.append(q)
                time.sleep(20)
            return f"driving until minute {minute}" + (f"; answered Ignore to: {'; '.join(asked)}" if asked else "")
        return drive

    def away(what, minutes):
        def leave():
            if what == "settings":
                sh("am", "start", "-a", "android.settings.SETTINGS")
            else:
                sh("input", "keyevent", "KEYCODE_HOME")
            time.sleep(minutes * 60)
            sh("am", "start", "-n", ACTIVITY)
            screen = wait_driving(30)
            time.sleep(10)
            return f"{what} in front for {minutes} min, back in the drive: {w.battery_now(screen)}%"
        return leave

    plan_of = [(5, "settings"), (11, "home"), (17, "settings"), (23, "home"), (29, "settings"), (35, "home")]
    for minute, what in plan_of:
        w.step(f"drive until minute {minute}", until(minute), stop_on_fail=False)
        if "end" in player.passed:
            break
        w.step(f"{'Settings' if what == 'settings' else 'the home screen'} in front for 2 min", away(what, 2), stop_on_fail=False)
    w.step("drive to the end", until(60), stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


def job_charge_tap(w):
    """Arrive low at a charger whose car tells nothing, wait until its quiet time is over (the planned stay and 10 minutes), tap Charging on
    the warning, and stand there 8 minutes more: no red page comes back. Before 9.1 the tap counted 5 minutes (LiveDriveTest, "a slow
    charge that nobody sees")."""
    def setup():
        w.install(os.environ["WALK_NEW_APK"])
        fake_car(car_line(1, START_BATTERY, 20))
        return w.setup()

    w.step("install, a fake dongle, set up", setup)
    state = {}
    w.step("plan with a charge stop", plan_step(w, state, shops=False, battery=None))
    plan = state["plan"]
    charger = next(s for s in plan["stops"] if s["kind"] == "charger")
    line = decode(plan["polyline"])
    mark = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"])))
    d, cars = Drive(seed=29), []

    def put_rows(make, car):
        before = len(d.rows)
        make()
        cars.extend(car(i, len(d.rows) - before) for i in range(len(d.rows) - before))
    put_rows(lambda: (d.put(line[0], 0.0, "start"), d.stand(4)), lambda i, n: car_line(1, START_BATTERY, 20))
    # Down to 6% before the charger, as in the walk dongle, so that the arrival is low.
    put_rows(lambda: d.along(line[:mark + 1], 50, slow_end_m=200, tag="road"), lambda i, n: car_line(1, max(6.0, START_BATTERY - 6.0 * i / max(1, n * 0.7)), 60))
    # At the charger the car tells nothing: no state, so the dongle reads no value.
    put_rows(lambda: (d.stand(4, "charger"), d.stand(24 * 60, "")), lambda i, n: "volts=13.5")
    d.save(os.path.join(w.out, "positions.csv"))
    with open(os.path.join(w.out, "car.txt"), "w") as f:
        f.write("\n".join(cars) + "\n")

    def start():
        need_tap("Start drive", 20, exact=True)
        time.sleep(2)
        if dump().has("Your trip starts where you are"):
            tap("Continue", True)
        w.parked.stopped = True
        state["player"] = Player(d.rows, cars)
        state["player"].start()
        wait_driving(30)
        return "driving"

    w.step("start the drive", start)
    player = state["player"]

    def tap_charging():
        arrived = player.wait("charger")
        # Without values the charge stop is quiet for its planned stay and 10 minutes. The tap comes after that, as in the test.
        after = arrived + (charger.get("chargeMinutes", 0) + 10) * 60 + 60
        while time.time() < after:
            time.sleep(10)
        end = time.time() + 180
        while time.time() < end:
            node = dump().find("The car charges here", exact=True)
            if node:
                tap_xy(*node.centre)
                state["tapped"] = time.time()
                time.sleep(3)
                return f"{(state['tapped'] - arrived) / 60:.1f} min after the arrival the warning offered Charging, and the driver tapped it"
            time.sleep(3)
        raise Failed(f"no warning with Charging {(after - arrived) / 60:.0f} to {(after + 180 - arrived) / 60:.0f} min after the arrival at the charger")

    w.step("tap Charging on the warning at the charger", tap_charging)

    def quiet():
        seen, looks = None, 0
        end = state["tapped"] + 8 * 60
        while time.time() < end and not seen:
            screen = dump()
            looks += 1
            seen = next((n.words for n in screen.nodes if re.match(r"(Arrive with only|Not enough battery|Down to)", n.words)), None)
            time.sleep(10)
        if seen:
            w.shot("red-page-while-it-charges")
            raise Failed(f"{(time.time() - state['tapped']) / 60:.1f} min after Charging, the warning came back: {seen}")
        return f"no red page in 8 minutes after Charging ({looks} looks)"

    w.step("8 minutes at the charger after Charging: no red page", quiet, stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


FAKE_DONGLE = "Fake dongle (file)"


def job_leave(w):
    """The car stands 3 minutes at its charger, tells nothing, and leaves: no plan may lead back to the charger from the first metre."""
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan with a charge stop", plan_step(w, state, shops=False))
    plan = state["plan"]
    charger = next(s for s in plan["stops"] if s["kind"] == "charger")
    line = decode(plan["polyline"])
    mark = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"])))
    after, gone = mark, 0.0
    while after < len(line) - 1 and gone < 3_000:
        gone += metres(line[after], line[after + 1])
        after += 1
    d = Drive(seed=31)
    d.put(line[0], 0.0, "start")
    d.stand(4)
    d.along(line[:mark + 1], 50, slow_end_m=200, tag="road")
    d.stand(4, "charger")
    d.stand(180)
    d.along(line[mark:after + 1], 60, tag="left")
    d.stand(20, "away")
    d.save(os.path.join(w.out, "positions.csv"))
    w.step("start the drive", start_step(w, state, d))
    player = state["player"]
    # Leaving: more than 200 m from the charger and from where the car stood (docs/development.md).
    w.step("3 minutes at the charger, then on: nothing leads back", past_step(w, player, state, charger, "left", "away", from_m=250), stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


def job_climb(w):
    """No dongle. On the steepest stretch of the road the phone repeats its position for 5 minutes, then finds the right place again:
    the battery on the screen may be at most 2 points above what the plan expects there."""
    w.parked.point = FAR_START
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan over 20 km", plan_step(w, state, shops=False, battery=60))
    plan = state["plan"]
    line = decode(plan["polyline"])
    battery = plan["battery"]

    def planned(m):
        after = next((i for i, b in enumerate(battery) if b["distanceM"] >= m), len(battery) - 1)
        a, b = battery[max(0, after - 1)], battery[after]
        part = 0 if b["distanceM"] == a["distanceM"] else (m - a["distanceM"]) / (b["distanceM"] - a["distanceM"])
        return a["percent"] + (b["percent"] - a["percent"]) * min(1, max(0, part))

    kmh, stuck_s = 90, 300
    span = kmh / 3.6 * stuck_s
    along = [0.0]
    for a, b in zip(line, line[1:]):
        along.append(along[-1] + metres(a, b))
    # The 7.5 km on which the plan uses most.
    starts = [i for i in range(len(line)) if along[i] + span <= along[-1] - 500]
    first = max(starts, key=lambda i: planned(along[i]) - planned(along[i] + span))
    last = next(i for i in range(first, len(line)) if along[i] >= along[first] + span)
    d = Drive(seed=37)
    d.put(line[0], 0.0, "start")
    d.stand(4)
    d.along(line[:first + 1], kmh, tag="road")
    began = len(d.rows)
    d.along(line[first:last + 1], kmh, tag="climb")
    stuck_rows = range(began, len(d.rows))
    d.along(line[last:], kmh, slow_end_m=300, tag="found")
    d.stand(20, "end")
    d.save(os.path.join(w.out, "positions.csv"))
    # The phone tells the place where the climb began, again and again, while the car drives up.
    stuck_at = d.rows[began][1:3]
    rows = [r[:1] + (stuck_at if i in stuck_rows else r[1:3]) + r[3:] for i, r in enumerate(d.rows)]
    use = planned(along[first]) - planned(along[last])

    def start():
        need_tap("Start drive", 20, exact=True)
        time.sleep(2)
        if dump().has("Your trip starts where you are"):
            tap("Continue", True)
        w.parked.stopped = True
        state["player"] = Player(rows)
        state["player"].start()
        wait_driving(30)
        return f"the stretch at {along[first] / 1000:.1f} to {along[last] / 1000:.1f} km, where the plan uses {use:.1f} points"

    w.step("start the drive", start)
    player = state["player"]

    def found():
        player.wait("found")
        time.sleep(30)
        with player.lock:
            here = player.where
        at = min(range(len(line)), key=lambda j: metres(line[j], here))
        model = planned(along[at])
        worst, shown = None, []
        for _ in range(6):
            now = w.battery_now(dump())
            shown.append(now)
            if now is not None:
                worst = now if worst is None else max(worst, now)
            time.sleep(5)
        w.check(worst is not None and worst <= model + 2, f"the screen shows {worst}% after the stuck position, the plan expects {model:.1f}% there")
        return f"shown {shown}, the plan expects {model:.1f}% at {along[at] / 1000:.1f} km"

    w.step("after 5 minutes of a stuck position on the climb", found, stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


def job_climb_past(w, silent=False):
    """No dongle. The car passes its charger without charging, is seen 1.2 km past it on the road out, and then the phone has no new
    position for 13 km of road (a tunnel, a dead GPS), so that the first one after it is 10 km or more from the charger. When the position
    comes back, and 2 km later, the battery on the screen may be at most 2 points above what the plan's road needs from the charger on,
    without the charge. With [silent] nothing comes in the gap, else the old place now and then. Run by hand with the input jobs."""
    # About 6 km south of the made-up charger at 60.0 N 10.8 E, so that the charge stop comes early on the road to Lillehammer.
    w.parked.point = (59.95, 10.78)
    w.step("install and set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), w.setup())[1])
    state = {}
    w.step("plan to Lillehammer with a charge stop", plan_step(w, state, shops=False, battery=20, to="Lillehammer"))
    plan = state["plan"]
    charger = next(s for s in plan["stops"] if s["kind"] == "charger")
    line = decode(plan["polyline"])
    battery = plan["battery"]
    along = [0.0]
    for a, b in zip(line, line[1:]):
        along.append(along[-1] + metres(a, b))
    mark = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"])))
    charge = (charger.get("departurePercent") or 0) - (charger.get("arrivalPercent") or 0)

    def planned(m):
        """The plan's battery after [m] metres of road, without the charge at the charger."""
        after = next((i for i, b in enumerate(battery) if b["distanceM"] >= m), len(battery) - 1)
        a, b = battery[max(0, after - 1)], battery[after]
        part = 0 if b["distanceM"] == a["distanceM"] else (m - a["distanceM"]) / (b["distanceM"] - a["distanceM"])
        value = a["percent"] + (b["percent"] - a["percent"]) * min(1, max(0, part))
        return value - charge if m > along[mark] + 1 else value

    kmh, span = 90, 13_000
    first = next(i for i in range(mark, len(line)) if along[i] >= along[mark] + 1_200)
    last = next((i for i in range(first, len(line)) if along[i] >= along[first] + span), None)
    if last is None:
        raise Failed("the road after the charger is too short for 13 km without a position")
    end = next((i for i in range(last, len(line)) if along[i] >= along[last] + 3_000), len(line) - 1)
    d = Drive(seed=41)
    d.put(line[0], 0.0, "start")
    d.stand(4)
    d.along(line[:mark + 1], kmh, tag="road")
    d.rows[-1] = d.rows[-1][:4] + ("charger",)
    d.along(line[mark:first + 1], kmh)
    began = len(d.rows)
    d.along(line[first:last + 1], kmh, tag="lost")
    lost = range(began, len(d.rows))
    d.along(line[last:end + 1], kmh, tag="found")
    d.stand(20, "end")
    d.save(os.path.join(w.out, "positions.csv"))
    # Without a position the phone sends nothing at all; the walk then gives the old place again only now and then, as Android does.
    held = d.rows[began][1:3]
    # The first row of the gap is the last place seen, and carries its tag.
    rows = [r[:1] + held + r[3:] if i in lost else r for i, r in enumerate(d.rows) if i not in lost or i == began or not silent and (i - began) % 10 == 0]
    use = planned(along[first]) - planned(along[last])

    def start():
        need_tap("Start drive", 20, exact=True)
        time.sleep(2)
        if dump().has("Your trip starts where you are"):
            tap("Continue", True)
        w.parked.stopped = True
        state["player"] = Player(rows)
        state["player"].start()
        wait_driving(30)
        return f"{charger['name']} at {along[mark] / 1000:.1f} km, no position from {along[first] / 1000:.1f} to {along[last] / 1000:.1f} km ({metres(line[last], (charger['lat'], charger['lon'])) / 1000:.1f} km from the charger in a straight line), where the plan uses {use:.1f} points" + (", nothing in the gap" if silent else ", the old place now and then")

    w.step("start the drive", start)
    player = state["player"]

    def passed():
        player.wait("lost")
        asked = []
        while "found" not in player.passed:
            q = question(dump())
            if q:
                asked.append(q)
            time.sleep(5)
        return "passed the charger without charging, and drove 13 km without a position" + (f"; answered Ignore to: {'; '.join(asked)}" if asked else "")

    w.step("past the charger, then 13 km without a position", passed, stop_on_fail=False)

    def look(label, wait_s):
        def at_place():
            time.sleep(wait_s)
            with player.lock:
                here = player.where
            at = min(range(len(line)), key=lambda j: metres(line[j], here))
            model = planned(along[at])
            screen = dump()
            question(screen)
            now = w.battery_now(screen)
            w.check(now is not None and now <= model + 2, f"the screen shows {now}% {label}, the plan's road without the charge needs it down to {model:.1f}%")
            return f"{now}% at {along[at] / 1000:.1f} km, the plan without the charge expects {model:.1f}%"
        return at_place

    w.step("the battery at the first position after the gap", look("at the first position after the gap", 15), stop_on_fail=False)
    # 2 km at 90 km/h.
    w.step("the battery 2 km later", look("2 km after the gap", 65), stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


# ---- Google Maps leads: the button of the drive, a stand-in app for Google Maps, and the card while it leads


MAPS_LOG = "yabrpMaps"


class Maps:
    """The stand-in for Google Maps (tools/walks/catcher): what it got since the last look."""

    def __init__(self):
        self.seen = 0

    def install(self):
        adb("install", "-r", os.environ["WALK_MAPS_APK"], timeout=120, check=True)
        adb("logcat", "-c")

    def got(self, seconds=20):
        """The new lines "view <link>" or "launch", waiting up to [seconds] for the first."""
        end = time.time() + seconds
        while True:
            lines = [l.split(f"{MAPS_LOG}:", 1)[1].strip() for l in adb("logcat", "-d", "-s", f"{MAPS_LOG}:I", timeout=30).splitlines() if f"{MAPS_LOG}:" in l]
            new = lines[self.seen:]
            if new or time.time() > end:
                self.seen = len(lines)
                return new
            time.sleep(1)


def maps_stops(link):
    """The places of a link of Google Maps in their order, the last one the destination, and whether it navigates."""
    query = urllib.parse.parse_qs(urllib.parse.urlparse(link).query)
    place = lambda text: tuple(map(float, text.split(",")))
    stops = [place(t) for t in query.get("waypoints", [""])[0].split("|") if t] + [place(t) for t in query.get("destination", [])]
    return stops, query.get("dir_action", [""])[0] == "navigate"


def check_link(w, link, plan, after=0):
    """The link has the stops of [plan] after the first [after] + 1, in order, and navigates."""
    stops, navigates = maps_stops(link)
    want = [(s["lat"], s["lon"]) for s in plan["stops"][1 + after:]][:10]
    w.check(navigates, "the link does not navigate (dir_action=navigate)")
    w.check(len(stops) == len(want) and all(metres(a, b) < 50 for a, b in zip(stops, want)), f"the link has {len(stops)} stops, the plan {len(want)} left: {stops} against {want}")
    return f"{len(stops)} stops in order: " + ", ".join(s["name"] for s in plan["stops"][1 + after:][:10])


def back_to_yabrp():
    sh("am", "start", "-n", ACTIVITY)
    time.sleep(2)
    return wait_driving(20)


def tap_desc(screen, text):
    node = screen.find(text, exact=True)
    if not node:
        raise Failed(f"no {text!r} on the screen")
    tap_xy(*node.centre)


def job_maps(w):
    """Spyros could not find how to hand the drive to Google Maps once it had begun. The steps are a list, so that the walk can grow."""
    maps = Maps()

    def leads(screen):
        """The title of the card, not the words of the button "Google Maps leads to the stops that are left"."""
        return screen.find("Google Maps leads", exact=True) is not None
    w.step("install, the stand-in for Google Maps, set up", lambda: (w.install(os.environ["WALK_NEW_APK"]), maps.install(), w.setup())[2])
    state = {}
    w.step("plan with a charge stop and a stop at the shops", plan_step(w, state))
    plan = state["plan"]
    charger = next(s for s in plan["stops"] if s["kind"] == "charger")
    line = decode(plan["polyline"])
    mark = min(range(len(line)), key=lambda j: metres(line[j], (charger["lat"], charger["lon"])))
    along = [0.0]
    for a, b in zip(line, line[1:]):
        along.append(along[-1] + metres(a, b))
    off = next(i for i in range(mark) if along[i] >= max(150.0, along[mark] - 1_300))
    near = next(i for i in range(off, mark + 1) if along[i] >= along[mark] - 500)
    d = Drive(seed=43)
    d.put(line[0], 0.0, "start")
    d.stand(4)
    d.put(line[0], 0.0, "hold:handed")
    d.along(line[:off + 1], 40, tag="road")
    detour(d, line, off, 60)
    d.rows[-1] = d.rows[-1][:4] + ("back",)
    d.along(line[off:near + 1], 40)
    d.put(line[near], 0.0, "hold:near")
    # The car stands once more near the end, because a stop can only be added while it stands.
    late = near + (len(line) - near) * 3 // 4
    d.along(line[near:late + 1], 50, tag="on")
    d.put(line[late], 0.0, "hold:add")
    d.along(line[late:], 50, slow_end_m=300, tag="last")
    d.stand(30, "end")
    d.save(os.path.join(w.out, "positions.csv"))
    w.step("start the drive", start_step(w, state, d))
    player = state["player"]
    ctx = {"plan": plan}

    def hand_over():
        player.wait("hold:handed")
        screen = scroll_to("Google Maps leads to the stops that are left", 40, find=lambda screen: screen.find("Google Maps leads to the stops that are left", exact=True))
        tap_desc(screen, "Google Maps leads to the stops that are left")
        got = maps.got()
        w.shot("maps-got-the-way")
        if not got or not got[-1].startswith("view "):
            raise Failed(f"Google Maps got no link: {got}")
        ctx["handed"] = plan
        return check_link(w, got[-1][5:], plan)

    def card():
        try:
            return card_inside()
        finally:
            # Also when a check failed: the drive has to go on for the steps after it.
            player.release("handed")

    def card_inside():
        screen = back_to_yabrp()
        w.check(leads(screen), "no card Google Maps leads after coming back")
        w.check(screen.find("Open", exact=True) is not None and screen.find("Use yabrp", exact=True) is not None, "the card has not Open and Use yabrp")
        tap("Open", True, screen)
        got = maps.got()
        w.check(got == ["launch"], f"Open did not bring Google Maps to the front: {got}")
        back_to_yabrp()
        return "Google Maps leads, with Open and Use yabrp; Open shows it again"

    def leave_road():
        before = w.server.plan_ids()
        player.wait("back")
        new = [i for i in w.server.plan_ids() if i not in before]
        w.check(new, "no new plan after leaving the road")
        screen = dump()
        latest = w.server.call(f"/plans/{new[-1]}")["plan"] if new else plan
        same = [(round(s["lat"], 4), round(s["lon"], 4)) for s in latest["stops"][1:]] == [(round(s["lat"], 4), round(s["lon"], 4)) for s in plan["stops"][1:]]
        # Google Maps finds its own way back to the same stops, so only other stops make the card ask to send them.
        if same:
            w.check(leads(screen) and not screen.has("New stops"), "the stops are the same, but the card is not Google Maps leads")
        else:
            w.check(screen.has("New stops"), "other stops after leaving the road, but no card New stops")
        return f"{len(new)} new plan(s), the stops {'stay the same: Google Maps leads' if same else 'changed: New stops'}"

    def skip_charger():
        try:
            return skip_inside()
        finally:
            player.release("near")

    def skip_inside():
        player.wait("hold:near")
        # A car that stands beside the road draws no frames (F12): none from 20 s after it stopped, while nothing moves.
        stood = uptime()
        time.sleep(35)
        frames = [int(re.search(r"frame (\d+)", l)[1]) for l in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines() if "yabrpArrow: frame" in l]
        still = [f for f in frames if stood + 20_000 <= f <= stood + 35_000]
        w.check(len(still) <= 3, f"{len(still)} frames in the 15 s from 20 s after the car stopped near the charger")
        ctx["still"] = len(still)
        # Near the charger the map draws all the time, also while the car stands, and uiautomator then waits long for a quiet screen.
        screen = wait_for("Skip this stop and leave without a charge", 120)
        tap_desc(screen, "Skip this stop and leave without a charge")
        time.sleep(3)
        # Without the charge the battery is low: a driver who goes on answers Ignore, then sends the new stops.
        asked, sent, end = [], False, time.time() + 60
        while time.time() < end and not sent:
            screen = dump()
            seen_at = uptime()
            q = question(screen)
            if q:
                asked.append(q)
                continue
            if screen.has("New stops") and screen.find("Send", exact=True):
                node = screen.find("Send", exact=True)
                mark = uptime()
                x, y = node.centre
                tap_xy(x, y)
                trace("send-tapped", screen)
                got = maps.got(10)
                # The finger, the question, the card and Send from 2 s before the tap (F15), from the log of a debug build.
                around = [l.split("yabrpArrow", 1)[1] for l in adb("logcat", "-d", "-s", "yabrpArrow:V", timeout=30).splitlines()
                          if re.search(r"yabrpArrow: (finger|question|card|maps|sheet \d+ stand)", l) and mark - 2000 <= int(re.search(r": \w+ (\d+)", l)[1]) <= mark + 12000]
                with open(os.path.join(w.out, "send-log.txt"), "a") as f:
                    f.write(f"tap asked at {mark}, the dump before it read by {seen_at}, link: {'yes' if got else 'no'}\n" + "\n".join(around) + "\n\n")
                if got:
                    sent = True
                    break
                # The tap did nothing: keep what the screen showed, and look again as a person would.
                after = dump()
                trace("send-did-nothing", after)
                # A tap more than half a second after a question opened lands on the question, on purpose: the dump was older than that.
                opened = [int(m[1]) for m in (re.search(r"question (\d+) shows", l) for l in around) if m]
                down = next((int(m[1]) for m in (re.search(r"finger (\d+) down", l) for l in around) if m and int(m[1]) >= mark - 100), None)
                before = [o for o in opened if down is not None and o <= down]
                late = down - max(before) if before else 0
                # Up to then a lost tap is a fault, unless the new page has a button of its own at that place.
                there = next((n.words for n in after.nodes if n.clickable and n.words and n.bounds[0] <= x <= n.bounds[2] and n.bounds[1] <= y <= n.bounds[3]), None)
                why = f" (the tap came {late} ms after the question opened, no fault)" if late > 500 else f" (the new page has {there} there, no fault)" if there else ""
                asked.append(f"Send at {node.bounds} gave no link" + why + f", then the screen had: {', '.join(t[:30] for t in after.all_words()[:12])}")
            time.sleep(2)
        if not sent:
            raise Failed("no link after Send" + (f"; {'; '.join(asked)}" if asked else ""))
        w.shot("maps-got-the-new-way")
        if not got or not got[-1].startswith("view "):
            raise Failed(f"Send gave Google Maps no link: {got}")
        latest = w.server.call(f"/plans/{w.server.plan_ids()[-1]}")["plan"]
        left = [s for s in latest["stops"][1:] if metres((s["lat"], s["lon"]), (charger["lat"], charger["lon"])) > 300]
        stops, navigates = maps_stops(got[-1][5:])
        w.check(navigates, "the link does not navigate")
        w.check(len(stops) == len(left) and all(metres(a, (b["lat"], b["lon"])) < 50 for a, b in zip(stops, left)), f"the new link has {stops}, the stops left without the charger are {[(s['lat'], s['lon']) for s in left]}")
        back_to_yabrp()
        w.check(not any("gave no link" in a and "no fault" not in a for a in asked), "a tap on Send did nothing: " + "; ".join(a for a in asked if "gave no link" in a))
        return f"{ctx.get('still')} frames while it stood; Skip, then New stops, Send: " + ", ".join(s["name"] for s in left) + (f"; on the way: {'; '.join(asked)}" if asked else "")

    def killed():
        player.wait("on")
        time.sleep(10)
        pid = sh("pidof", PACKAGE).strip()
        sh("run-as", PACKAGE, "kill", "-9", pid)
        time.sleep(5)
        sh("am", "start", "-n", ACTIVITY)
        wait_driving(40)
        screen = card_after_questions()
        w.check(leads(screen), "after the restart the card Google Maps leads is gone")
        return "the drive goes on after the kill, and Google Maps still leads"

    def card_after_questions(seconds=30):
        """The screen with the card of Google Maps, after Ignore to the questions that cover it."""
        end = time.time() + seconds
        while True:
            screen = dump()
            if question(screen):
                continue
            if leads(screen) or screen.find("New stops", exact=True) or time.time() > end:
                return screen
            time.sleep(2)

    def use_yabrp():
        screen = card_after_questions()
        if not tap("Use yabrp", True, screen):
            raise Failed("no Use yabrp on the screen")
        tapped = time.time()
        # The turn card can wait for the next position. How long it took is in the result.
        while True:
            time.sleep(2)
            screen = dump()
            turns = turn_words(screen)
            if turns or time.time() - tapped > 15:
                break
        w.check(not leads(screen), "the card stays after Use yabrp")
        w.check(turns, "no turn card in 15 s after Use yabrp")
        return f"yabrp leads again after {time.time() - tapped:.0f} s: " + ", ".join(sorted(turns))

    def add_stop():
        """While the car stands: Add stop, the first letters of a place that is not among the last places, only fitting rows, the place, and
        the question with its name and what it costs, over the whole new way."""
        player.wait("hold:add")
        # The battery is low by now: a driver who goes on answers Ignore first.
        asked = []
        for _ in range(4):
            q = question(dump())
            if not q:
                break
            asked.append(q)
        # The driver says the battery is 20 points higher, so that it can go 14 lower after Accept.
        screen = scroll_to("Battery one higher", 40)
        start = w.battery_now(screen)
        x, y = screen.find("Battery one higher").centre
        for _ in range(20):
            tap_xy(x, y)
        time.sleep(4)
        ctx["raised"] = w.battery_now(dump())
        w.check(start is not None and ctx["raised"] == min(100, start + 20), f"the battery went from {start}% to {ctx['raised']}%, not 20 more")
        screen = scroll_to("Add stop", 40, find=lambda screen: screen.find("Add stop", exact=True))
        ctx["before_add"] = w.server.plan_ids()
        tap("Add stop", True, screen)
        screen = wait_for("Close the search", 20)
        recent = [n.words for n in screen.nodes if n.words.startswith(("Trondheim", "Shopping"))]
        w.check(recent, "no last places in the search before typing")
        tap_xy(*screen.fields()[0].centre)
        type_text("Loo")
        time.sleep(1.5)
        screen = dump()
        w.check(not any(n.words.startswith(("Trondheim", "Shopping")) for n in screen.nodes), "last places that do not fit Loo are still in the list")
        screen = wait_for("Lookout", 30)
        w.shot("add-stop-search")
        tap("Lookout", screen=screen)
        screen = wait_for("+ Lookout", 60)
        time.sleep(3)
        screen = dump()
        w.shot("add-stop-question")
        cost = next((n.words for n in screen.nodes if re.search(r"(longer|shorter|Same time)$", n.words)), None)
        w.check(cost, "the question does not say what the stop costs")
        return f"last places before typing: {', '.join(recent)}; after Loo only fitting rows; the question: + Lookout, {cost}" + (f"; Ignore before it to: {'; '.join(asked)}" if asked else "")

    def undo_seen():
        """Undo in sight, after the questions that come with a lower battery are answered Ignore."""
        asked, end = [], time.time() + 60
        while time.time() < end:
            screen = dump()
            if screen.find("Undo", exact=True):
                return screen, asked
            q = question(screen)
            if q:
                asked.append(q)
                continue
            try:
                # Undo is in the card above the battery row.
                return scroll_to("Undo", 20, up=False, find=lambda screen: screen.find("Undo", exact=True)), asked
            except Failed:
                pass
        raise Failed("no Undo after Accept" + (f"; Ignore to: {'; '.join(asked)}" if asked else ""))

    def accept_and_undo():
        before = ctx.get("before_add") or w.server.plan_ids()
        need_tap("Accept", 20, exact=True)
        # With the stop the battery is lower: the warning that may follow is answered Ignore, and then Undo is in sight.
        screen, asked = undo_seen()
        new = [i for i in w.server.plan_ids() if i not in before]
        stops = [s["name"] for s in w.server.call(f"/plans/{new[-1]}")["plan"]["stops"]] if new else []
        w.check(any("Lookout" in s for s in stops), f"the new plan has no Lookout: {stops}")
        w.shot("add-stop-accepted")
        # Between Accept and Undo the driver types the battery 14 points lower. Undo, more than 2 minutes later, may not bring the old number back.
        screen = scroll_to("Battery one lower", 40)
        high = w.battery_now(screen)
        x, y = screen.find("Battery one lower").centre
        for _ in range(14):
            tap_xy(x, y)
        time.sleep(4)
        typed = w.battery_now(dump())
        w.check(high is not None and typed == max(0, high - 14), f"the battery went from {high}% to {typed}%, not 14 lower")
        ctx["typed"] = typed
        # Undo forgot a value older than 120 s: the car stands 140 s with no new one. Undo stays 5 minutes after Accept.
        time.sleep(140)
        screen, more = undo_seen()
        asked += more
        tap_xy(*screen.find("Undo", exact=True).centre)
        # The number may also jump a little later, with the next look at the battery.
        shown = []
        for _ in range(8):
            time.sleep(3)
            screen = dump()
            shown.append(w.battery_now(screen))
        w.shot("add-stop-undone")
        after = max((b for b in shown if b is not None), default=None)
        w.check(not screen.has("Lookout"), "after Undo the drive still has Lookout")
        w.check(not screen.find("Undo", exact=True), "Undo is still there after Undo")
        w.check(after is not None and typed is not None and after <= typed, f"the battery typed between Accept and Undo was {typed}%, in the 24 s after Undo it showed {shown}")
        return f"Accept: the plan goes by Lookout; typed {high}% - 14 = {typed}%; Undo: the old plan is back with {after}%" + (f"; Ignore to: {'; '.join(asked)}" if asked else "")

    def replan_after_skip():
        """The charger skipped 500 m before it is no stop of a later plan either, unless no plan works without it, and then the plan says so."""
        try:
            before = w.server.plan_ids()
            screen = scroll_to("Plan again from here", 40, find=lambda screen: screen.find("Plan again from here", exact=True))
            tap("Plan again from here", True, screen)
            end, new = time.time() + 90, []
            while time.time() < end and not new:
                time.sleep(3)
                question(dump())
                new = [i for i in w.server.plan_ids() if i not in before]
            if not new:
                raise Failed("no new plan after Plan again from here")
            latest = w.server.call(f"/plans/{new[-1]}")["plan"]
            gone = charger["charger"]["id"]
            back = [s["name"] for s in latest["stops"] if (s.get("charger") or {}).get("id") == gone]
            w.shot("replan-after-skip")
            w.check(not back or "You skipped" in (latest.get("note") or ""), f"the new plan has the skipped charger again: {back}, note {latest.get('note')}")
            # The battery typed before Undo is where the new plan starts, as the car has stood since.
            start = latest["stops"][0].get("departurePercent")
            typed = ctx.get("typed")
            w.check(start is None or typed is None or start <= typed + 1, f"the new plan starts with {start:.0f}%, the battery typed before Undo was {typed}%")
            return f"the new plan starts with {start if start is None else round(start)}% and goes by {', '.join(s['name'] for s in latest['stops'][1:])}" + (f"; the skipped charger is back, as the note says: {latest.get('note')}" if back else "; the skipped charger stays out")
        finally:
            player.release("add")

    # More of his remarks come here, one step each: a stop with a stay, Exclude.
    for name, step in [
        ("hand the way to Google Maps", hand_over),
        ("back in yabrp: Google Maps leads, Open", card),
        ("leave the road: a new plan", leave_road),
        ("Skip the charger: New stops, Send", skip_charger),
        ("the app killed: Google Maps still leads", killed),
        ("Use yabrp", use_yabrp),
        ("Add stop while the car stands: search, the question", add_stop),
        ("Accept, the battery typed 14 lower, then Undo", accept_and_undo),
        ("Plan again: the skipped charger stays out", replan_after_skip),
    ]:
        w.step(name, step, stop_on_fail=False)
    player.stopped = True
    end_drive_step(w)


def job_maps_land(w):
    """job_maps on a phone in landscape, 640 x 360 dp."""
    w.landscape = True
    job_maps(w)


def wait_quietly(text, seconds):
    try:
        wait_for(text, seconds)
        return True
    except Failed:
        return False


def turn_words(screen):
    """The texts of the turn card on the screen."""
    return {n.words for n in screen.nodes if re.match(r"(Turn (left|right)|At the roundabout|Arrive at|Drive$)", n.words)}


def charged_question(state, screen):
    """Remembers the first question "Charged at ...?" on the screen, with the answer that it offers."""
    node = screen.find("Charged at")
    if node and "charged_asked" not in state:
        offer = next((n.words for n in screen.nodes if n.words.startswith("Yes, to")), "")
        state["charged_asked"] = f"{node.words} {offer}".strip()


def question(screen):
    """A question of the drive, answered as a driver who goes on: Ignore. Returns its title."""
    if not screen.find("Ignore", exact=True):
        return None
    title = next((n.words for n in screen.nodes if n.words and n.words not in ("Accept", "Ignore") and ("%" in n.words or "?" in n.words) and "Battery now" not in n.words), "a question")
    tap("Ignore", True, screen)
    time.sleep(1)
    return title


JOBS = {"update": job_update, "drive": job_drive, "big": job_big, "slow": job_slow, "blind": job_blind, "demo": job_demo, "interrupt": job_interrupt, "narrow": job_drive, "dongle": job_dongle, "dongle-far": job_dongle_far, "charge-tap": job_charge_tap, "leave": job_leave, "maps": job_maps, "maps-land": job_maps_land, "climb": job_climb, "climb-past": job_climb_past, "climb-past-silent": lambda w: job_climb_past(w, silent=True), "long": job_long}


def main(job, out):
    os.makedirs(out, exist_ok=True)
    size, density = os.environ.get("WALK_SIZE"), os.environ.get("WALK_DENSITY")
    w = Walk(f"{job}, {size} at {density} dpi ({int(size.split('x')[0]) * 160 // int(density)} dp)" if size and density else job, out)
    code = 1
    if job == "demo":
        os.environ["WALK_CLUSTER"] = cluster()
        # The made-up ferry of FakeSources.kt, on the last part of the road of the demo: a way with and one without it.
        ports = [fake_road(DEMO_START, (63.4305, 10.3951), share) for share in (0.7, 0.88)]
        os.environ["YABRP_FAKE_FERRY"] = ",".join(f"{v:.6f}" for port in ports for v in port)
    try:
        w.server.start()
        w.line = Line(out)
        w.prepare_phone()
        JOBS[job](w)
    except Failed as e:
        print(f"stopped: {e}", flush=True)
    finally:
        code = w.finish()
        if w.line:
            w.line.stop()
        w.server.stop()
    subprocess.run([sys.executable, os.path.join(HERE, "sheet.py"), out])
    return code


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], sys.argv[2]))
