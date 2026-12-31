#!/usr/bin/env python3
"""One run of the standard drive of docs/measuring.md on the emulator. Runs on the machine of the emulator.

usage: run.py <apk> <server folder> <data template> <out folder>

It starts its own server on port 8090 with a copy of the data template, and the counter of tools/measure/counter.py on 8091,
installs the app from zero, plans at home (f), drives the standard drive with one position a second (a, b, c, d), and waits
with the app in the background (e). At the end of each part it keeps the app's own counters, Android's battery statistics
and the frames. out/run.json has it all; report.py makes the tables.
"""
import base64
import json
import os
import queue
import shutil
import signal
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from phone import PACKAGE, Console, adb, dump, sh, tap, tap_at, type_into, wait_for  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
DRIVE = os.environ.get("MEASURE_DRIVE", os.path.join(HERE, "..", "..", "android", "src", "debug", "assets", "standard-drive.csv"))
SERVER_PORT, COUNTER_PORT = 8090, 8091
PLAN_S = int(os.environ.get("MEASURE_PLAN_S", 300))
BACKGROUND_S = int(os.environ.get("MEASURE_BACKGROUND_S", 600))
ACTIVITY = PACKAGE + "/yabrp.android.MainActivity"
PAUSE = os.environ.get("MEASURE_PAUSE", os.path.expanduser("~/measure/PAUSE"))


def read_drive():
    trip, rows = None, []
    for line in open(DRIVE, encoding="utf-8"):
        if line.startswith("# trip "):
            trip = json.loads(line[len("# trip "):])
        elif not line.startswith("#") and line.strip():
            t, lat, lon, kmh, state, net = line.strip().split(",")
            rows.append((int(t), float(lat), float(lon), float(kmh), state, net == "1"))
    return trip, rows


def start_server(dist, template, out):
    for port in (SERVER_PORT, COUNTER_PORT):
        if subprocess.run(["curl", "-s", "-o", "/dev/null", f"http://127.0.0.1:{port}/"], capture_output=True).returncode == 0:
            raise RuntimeError(f"port {port} is in use")
    data = os.path.join(out, "server-data")
    shutil.copytree(template, data)
    env = dict(os.environ, YABRP_DATA_DIR=data, YABRP_SOURCES="dev", YABRP_CHARGER_SOURCE="open", YABRP_PORT=str(SERVER_PORT), JAVA_OPTS="-Xmx768m")
    server = subprocess.Popen([os.path.join(dist, "bin", "server")], env=env, stdout=open(os.path.join(out, "server.log"), "w"), stderr=subprocess.STDOUT, start_new_session=True)
    counter = subprocess.Popen([sys.executable, os.path.join(HERE, "counter.py"), str(COUNTER_PORT), str(SERVER_PORT), os.path.join(out, "counter.jsonl")], start_new_session=True)
    for _ in range(60):
        if subprocess.run(["curl", "-fs", f"http://127.0.0.1:{SERVER_PORT}/healthz"], capture_output=True).returncode == 0:
            return server, counter
        time.sleep(1)
    raise RuntimeError("the server did not start")


class Run:
    def __init__(self, out):
        self.out = out
        self.parts = []
        self.base = None
        self.uid = None
        self.started = time.time()

    def log(self, text):
        line = f"{time.strftime('%H:%M:%S')} {text}"
        print(line, flush=True)
        with open(os.path.join(self.out, "run.log"), "a") as f:
            f.write(line + "\n")

    def snapshot(self, label):
        """The app's counters, then Android's for its UID since the last reset, then a reset."""
        at = time.time()
        adb("shell", "am", "broadcast", "-a", "yabrp.METER", "--es", "label", label, "-p", PACKAGE)
        time.sleep(1)
        meter = sh("run-as", PACKAGE, "cat", f"files/meter/{label}.json")
        stats = sh("dumpsys", "batterystats", PACKAGE)
        section = []
        keep = False
        for line in stats.splitlines():
            if line.startswith("  u0a") or line.startswith("  UID ") or line.startswith("Per process state"):
                keep = line.strip() == f"u0a{self.uid - 10000}:"
            if keep:
                section.append(line)
        gfx = sh("dumpsys", "gfxinfo", PACKAGE)
        alarms = [line for line in sh("dumpsys", "alarm").splitlines() if PACKAGE in line]
        location = [line for line in sh("dumpsys", "location").splitlines() if PACKAGE in line]
        pid = sh("pidof", PACKAGE).strip()
        lines = sh("logcat", "-d", f"--pid={pid}").splitlines() if pid else []
        logcat = len(lines)
        # The tag is the word before the colon, after the level letter.
        tags = {}
        for line in lines:
            parts = line.split(None, 5)
            if len(parts) == 6:
                tag = parts[5].split(":", 1)[0].strip()
                tags[tag] = tags.get(tag, 0) + 1
        sh("logcat", "-c")
        sh("dumpsys", "batterystats", "--reset")
        sh("dumpsys", "gfxinfo", PACKAGE, "reset")
        try:
            meter = json.loads(meter)
        except json.JSONDecodeError:
            meter = {"error": meter[:300]}
        return {"label": label, "utc": at, "meter": meter, "batterystats": section, "gfxinfo": gfx, "alarms": alarms, "location": location, "logcatLines": logcat, "logTags": tags, "pid": pid}

    def part(self, state, start, end, snap):
        self.parts.append({"state": state, "start": start, "end": end, "seconds": end - start, **snap})
        self.save()

    def save(self):
        with open(os.path.join(self.out, "run.json"), "w") as f:
            json.dump({"base": self.base, "parts": self.parts, "uid": self.uid}, f)


def setup(run, trip):
    # After a cold boot Android can show that System UI does not answer.
    for _ in range(5):
        screen = dump()
        if not any("isn't responding" in t for t, _, _ in screen):
            break
        tap("Wait", True, screen)
        time.sleep(5)
    sh("svc", "wifi", "disable")
    sh("svc", "data", "enable")
    # Only the harness switches the screen off: a phone in a car holder stays on, also with another app in front.
    sh("settings", "put", "system", "screen_off_timeout", "1800000")
    sh("settings", "put", "global", "stay_on_while_plugged_in", "0")
    sh("dumpsys", "battery", "unplug")
    sh("input", "keyevent", "KEYCODE_WAKEUP")
    sh("wm", "dismiss-keyguard")
    if os.environ.get("MEASURE_KEEP_MAP") == "1":
        # The same road a second time: the map cache of the run before stays, everything else of the app goes.
        adb("install", "-r", "-g", sys.argv[1], check=True, timeout=600)
        sh("am", "force-stop", PACKAGE)
        sh("run-as", PACKAGE, "sh", "-c", "'rm -rf shared_prefs databases no_backup cache; find files -mindepth 1 -maxdepth 1 ! -name \"mbgl-offline.db*\" -exec rm -rf {} +'")
    else:
        adb("uninstall", PACKAGE)
        adb("install", "-g", sys.argv[1], check=True, timeout=600)
    run.uid = int(next(line for line in sh("pm", "list", "packages", "-U", PACKAGE).split() if line.startswith("uid:"))[4:])
    sh("am", "start", "-n", ACTIVITY)
    wait_for("Server address", 60)
    type_into(0, f"10.0.2.2:{COUNTER_PORT}")
    sh("input", "keyevent", "4")
    time.sleep(1)
    tap("Connect", True)
    # Newer versions ask for the location first, older ones at the first plan.
    for _ in range(40):
        screen = dump()
        words = [t for t, _, _ in screen]
        if "Where to?" in words:
            break
        if "Allow" in words:
            tap("Allow", True, screen)
        elif "Volkswagen e-Golf 2019" in words:
            tap("Volkswagen e-Golf 2019", True, screen)
        # Newer versions have a search instead of one long list.
        elif "Volkswagen e-Golf" in words:
            tap("Volkswagen e-Golf", True, screen)
        elif "Search a car" in words:
            tap("Search a car", True, screen)
            sh("input", "text", "e-golf")
        time.sleep(2)
    else:
        raise RuntimeError("setup did not reach the home screen")
    sh("input", "keyevent", "KEYCODE_HOME")
    time.sleep(30)


def plan_at_home(run, trip):
    """f: open the app, search, plan, look at an alternative, scroll the map, then plan the trip of the drive."""
    sh("am", "start", "-n", ACTIVITY)
    tap("Where to?", screen=wait_for("Where to?", 60))
    time.sleep(1)
    type_into(0, "Lillehammer")
    sh("input", "keyevent", "66")
    screen = wait_for("Norge", 60)
    tap_at(next(b for t, b, kind in screen if t == "Lillehammer" and kind == "TextView"))
    tap("Plan", True, wait_for("Plan", 60))
    allow_location()
    wait_for("Best plan", 240)
    tap("Next plan")
    time.sleep(8)
    tap("Previous plan")
    time.sleep(4)
    for dx, dy in [(-250, 0), (250, 120), (0, -250), (-150, 200), (200, -100), (0, 250)]:
        sh("input", "swipe", "360", "600", str(360 + dx), str(600 + dy), "400")
        time.sleep(2)
    link = "yabrp://trip#trip=" + base64.urlsafe_b64encode(json.dumps(trip).encode()).decode().rstrip("=")
    sh("am", "start", "-a", "android.intent.action.VIEW", "-d", f"'{link}'", PACKAGE)
    tap("Plan", True, wait_for("A trip from a link", 60))
    wait_for("Best plan", 240)


def allow_location():
    """yabrp asks once for the user's yes to the location (design 10.3)."""
    time.sleep(3)
    screen = dump()
    if any(t == "Allow" for t, _, _ in screen):
        tap("Allow", True, screen)


def end_drive():
    """What Android Auto sends for "stop navigation". A question on the screen cannot hide it."""
    sh("am", "start", "-a", "android.intent.action.VIEW", "-d", "'geo.action:?act=exit_navigation'", PACKAGE)


def main(apk, dist, template, out):
    # Somebody else needs the machine: the next run waits as long as the file is there.
    while os.path.exists(PAUSE):
        time.sleep(30)
    os.makedirs(out)
    trip, rows = read_drive()
    run = Run(out)
    server, counter = start_server(dist, template, out)
    console = Console()
    try:
        console.fix(rows[0][1], rows[0][2], 0)
        setup(run, trip)
        run.log("setup done")
        run.base = run.snapshot("setup")
        start = time.time()
        plan_at_home(run, trip)
        # A plan that takes long costs time at home too, so f always lasts PLAN_S.
        while time.time() < start + PLAN_S:
            time.sleep(1)
        run.part("f", start, time.time(), run.snapshot("f"))
        run.log("planned")
        tap("Start drive", True, wait_for("Start drive", 30))
        work = queue.Queue()

        def worker():
            while (job := work.get()) is not None:
                job()

        thread = threading.Thread(target=worker, daemon=True)
        thread.start()
        part_start = time.time()
        drive_start = time.time()
        for i, (t, lat, lon, kmh, state, net) in enumerate(rows):
            while time.time() < drive_start + t:
                time.sleep(0.02)
            console.fix(lat, lon, kmh)
            following = rows[i + 1] if i + 1 < len(rows) else None
            if following and following[5] != net:
                work.put(lambda on=following[5]: (sh("svc", "data", "enable" if on else "disable"), run.log("network " + ("on" if on else "off"))))
            if following is None or following[4] != state:
                now = time.time()

                def boundary(state=state, begun=part_start, now=now, nxt=following[4] if following else None):
                    run.part(state, begun, now, run.snapshot(f"{state}-{int(now)}"))
                    run.log(f"part {state} done after {now - begun:.0f} s, next {nxt}")
                    if nxt == "b":
                        sh("input", "keyevent", "KEYCODE_SLEEP")
                    elif nxt == "d":
                        sh("input", "keyevent", "KEYCODE_WAKEUP")
                        sh("wm", "dismiss-keyguard")
                        sh("am", "start", "-n", ACTIVITY)
                    elif nxt == "c":
                        sh("am", "start", "-a", "android.settings.SETTINGS")
                    elif nxt == "a":
                        sh("am", "start", "-n", ACTIVITY)

                part_start = now
                work.put(boundary)
        work.put(None)
        thread.join()
        run.log("arrived")
        time.sleep(20)
        end_drive()
        time.sleep(5)
        sh("input", "keyevent", "KEYCODE_HOME")
        sh("input", "keyevent", "KEYCODE_SLEEP")
        start = time.time()
        while time.time() < start + BACKGROUND_S:
            time.sleep(1)
        run.part("e", start, time.time(), run.snapshot("e"))
        run.log("done")
    finally:
        # First the server, so that a phone that is gone cannot leave it running.
        for process in (server, counter):
            os.killpg(process.pid, signal.SIGTERM)
        run.save()
        try:
            sh("svc", "data", "enable")
            sh("dumpsys", "battery", "reset")
        except subprocess.TimeoutExpired:
            pass


if __name__ == "__main__":
    main(*sys.argv[1:5])
