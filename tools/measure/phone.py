"""The emulated phone for docs/measuring.md: adb, the emulator console and the screen. Runs on the machine of the emulator."""
import os
import re
import socket
import subprocess
import time

SERIAL = os.environ.get("MEASURE_SERIAL", "emulator-5560")
CONSOLE_PORT = int(SERIAL.split("-")[1])
ADB = os.environ.get("ADB", os.path.expanduser("~/sdk/platform-tools/adb"))
PACKAGE = os.environ.get("MEASURE_PACKAGE", "com.example.evplanner.temporary")


def adb(*args, timeout=120, check=False):
    done = subprocess.run([ADB, "-s", SERIAL, *args], capture_output=True, text=True, timeout=timeout, stdin=subprocess.DEVNULL)
    if check and done.returncode:
        raise RuntimeError(f"adb {' '.join(args)}: {done.stderr.strip()}")
    return done.stdout


def sh(*args, timeout=120):
    return adb("shell", *args, timeout=timeout)


class Console:
    """The emulator console: positions, without adb between."""

    def __init__(self):
        self.socket = socket.create_connection(("127.0.0.1", CONSOLE_PORT), timeout=10)
        self.file = self.socket.makefile("rw", buffering=1, newline="\r\n")
        self.answer()
        with open(os.path.expanduser("~/.emulator_console_auth_token")) as token:
            self.send("auth " + token.read().strip())

    def answer(self):
        lines = []
        while True:
            line = self.file.readline().rstrip("\r\n")
            if line == "OK":
                return lines
            if line.startswith("KO"):
                raise RuntimeError(line)
            lines.append(line)

    def send(self, command):
        self.file.write(command + "\n")
        return self.answer()

    def fix(self, lat, lon, kmh):
        self.send(f"geo fix {lon:.6f} {lat:.6f} 150 8 {kmh / 1.852:.2f}")


def dump():
    """What the screen shows: (text, bounds, class). Costs the app some work, so the measured parts avoid it."""
    sh("rm", "-f", "/sdcard/d.xml")
    sh("uiautomator", "dump", "/sdcard/d.xml")
    xml = sh("cat", "/sdcard/d.xml")
    found = []
    for match in re.finditer(r"<node [^>]*>", xml):
        node = match[0]

        def get(key):
            hit = re.search(key + r'="([^"]*)"', node)
            return hit[1] if hit else ""

        text = get("text") or get("content-desc")
        bounds = list(map(int, re.findall(r"\d+", get("bounds"))))
        if text or "EditText" in node:
            found.append((text, bounds, get("class").split(".")[-1]))
    return found


def tap_at(bounds):
    sh("input", "tap", str((bounds[0] + bounds[2]) // 2), str((bounds[1] + bounds[3]) // 2))


def tap(text, exact=False, screen=None):
    for words, bounds, _ in screen or dump():
        if words == text if exact else text.lower() in words.lower():
            tap_at(bounds)
            return True
    return False


def wait_for(text, seconds=120):
    end = time.time() + seconds
    while time.time() < end:
        screen = dump()
        if any(text.lower() in words.lower() for words, _, _ in screen):
            return screen
        time.sleep(2)
    raise RuntimeError(f"not on the screen after {seconds} s: {text}")


def type_into(index, text):
    fields = [bounds for _, bounds, kind in dump() if kind == "EditText"]
    tap_at(fields[index])
    time.sleep(1)
    sh("input", "text", text.replace(" ", "%s"))


def texts():
    return [words[:60] for words, _, _ in dump() if words]
