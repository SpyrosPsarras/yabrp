#!/usr/bin/env python3
"""Tables of docs/measuring.md from runs of run.py.

usage: report.py <name>=<run folder>[,<run folder>...] [<name>=...]

Each number is the median of the runs, with the lowest and highest in brackets. Per hour means per hour of that part.
"""
import json
import os
import re
import statistics
import sys
from collections import defaultdict

STATES = ["f", "a", "b", "c", "d", "e"]
NAMES = {"f": "f planning at home", "a": "a drive, yabrp in front", "b": "b drive, screen off", "c": "c drive, other app in front", "d": "d at the charger", "e": "e no trip, background"}
GAP_S = 10


def duration_s(text):
    total = 0.0
    for number, unit in re.findall(r"(\d+)(ms|h|m|s|d)", text):
        total += int(number) * {"d": 86400, "h": 3600, "m": 60, "s": 1, "ms": 0.001}[unit]
    return total


def size_bytes(text):
    number, unit = re.match(r"([\d.]+)\s*([KMG]?B)", text).groups()
    return float(number) * {"B": 1, "KB": 1e3, "MB": 1e6, "GB": 1e9}[unit]


def batterystats(lines):
    out = defaultdict(float, {"wakelock_s": 0, "wakelocks": 0, "notifications": 0, "wakeup_alarms": 0, "jobs": 0, "gps_s": 0})
    for line in lines:
        line = line.strip()
        if m := re.match(r"Mobile network: ([\d.]+\s*[KMG]?B) received, ([\d.]+\s*[KMG]?B) sent", line):
            out["bs_down"] += size_bytes(m[1])
            out["bs_up"] += size_bytes(m[2])
        elif m := re.match(r"Mobile radio active: (.+?) \(", line):
            out["radio_active_s"] += duration_s(m[1])
        elif m := re.match(r"Mobile radio AP wakeups: (\d+)", line):
            out["radio_ap_wakeups"] += int(m[1])
        elif m := re.match(r"Sensor GPS: (.+?) realtime", line):
            out["gps_s"] += duration_s(m[1])
        elif m := re.match(r"Wake lock (.+?): (.+?) partial \((\d+) times\)", line):
            out["wakelock_s"] += duration_s(m[2])
            out["wakelocks"] += int(m[3])
            # Android holds this one for each notification that the app posts.
            if m[1].startswith("NotificationManagerService:post"):
                out["notifications"] += int(m[3])
        elif m := re.match(r"Wakeup alarm .*: (\d+) times", line):
            out["wakeup_alarms"] += int(m[1])
        elif m := re.match(r"Job .*?: (.+?) realtime \((\d+) times\)", line):
            out["jobs"] += int(m[2])
    return out


def thread_name(name):
    return re.sub(r"[ -]?\d+$", "", name)


def bursts(intervals):
    """Wake-ups of the radio: transfers more than GAP_S apart."""
    count, end = 0, None
    for start, stop in sorted(intervals):
        if end is None or start - end > GAP_S * 1000:
            count += 1
        end = stop if end is None else max(end, stop)
    return count


def parts_of(folder):
    run = json.load(open(os.path.join(folder, "run.json")))
    api = [json.loads(line) for line in open(os.path.join(folder, "counter.jsonl"))]
    previous = run["base"]
    out = []
    for part in run["parts"]:
        m, p = part["meter"], previous["meter"]
        restarted = m.get("pid") != p.get("pid")
        seconds = part["utc"] - previous["utc"]
        window = [r for r in api if previous["utc"] * 1000 <= r["t0"] < part["utc"] * 1000 and r["route"] != "/healthz"]
        row = {"state": part["state"], "seconds": seconds, "restarted": restarted, "pid": m.get("pid")}
        if not restarted and "uidRx" in m and "uidRx" in p:
            row["uid_down"] = m["uidRx"] - p["uidRx"]
            row["uid_up"] = m["uidTx"] - p["uidTx"]
            row["uid_packets"] = m["uidRxPackets"] - p["uidRxPackets"] + m["uidTxPackets"] - p["uidTxPackets"]
            row["map_socket_down"] = m["mapSocketDown"] - p["mapSocketDown"]
            row["map_socket_up"] = m["mapSocketUp"] - p["mapSocketUp"]
            row["cpu_s"] = (m["cpuMs"] - p["cpuMs"]) / 1000
            before = {(t["tid"], t["name"]): int(t["utime"]) + int(t["stime"]) for t in p["threads"]}
            threads = defaultdict(float)
            for t in m["threads"]:
                threads[thread_name(t["name"])] += (int(t["utime"]) + int(t["stime"]) - before.get((t["tid"], t["name"]), 0)) / 100
            row["threads"] = dict(threads)
            for key, name in [("art.gc.gc-count", "gc"), ("art.gc.gc-time", "gc_ms"), ("art.gc.bytes-allocated", "alloc")]:
                row[name] = int(m["gc"].get(key) or 0) - int(p["gc"].get(key) or 0)
        row["api_down"] = sum(r["down"] for r in window)
        row["api_up"] = sum(r["up"] for r in window)
        row["api_requests"] = len(window)
        routes = defaultdict(lambda: [0, 0, 0])
        for r in window:
            routes[r["route"]][0] += 1
            routes[r["route"]][1] += r["up"]
            routes[r["route"]][2] += r["down"]
        row["routes"] = dict(routes)
        kinds = defaultdict(lambda: [0, 0])
        for r in m.get("map", []):
            kind, down = r[2], r[5]
            kinds[kind][0] += 1
            kinds[kind][1] += down
            # Newer debug builds add the zoom of each tile.
            if len(r) > 7 and r[7] >= 0:
                kinds[f"tiles z{r[7]:02d}"][0] += 1
                kinds[f"tiles z{r[7]:02d}"][1] += down
        row["kinds"] = dict(kinds)
        if not restarted and "mapFrames" in m:
            row["frames_phone"] = m["mapFrames"]["phone"] - p.get("mapFrames", {}).get("phone", 0)
            row["frames_car"] = m["mapFrames"]["car"] - p.get("mapFrames", {}).get("car", 0)
            if "notificationPosts" in m:
                row["posts"] = m["notificationPosts"] - p.get("notificationPosts", 0)
        row["map_requests"] = len(m.get("map", []))
        row["requests"] = row["api_requests"] + row["map_requests"]
        row["wakeups"] = bursts([(r["t0"], r["t1"]) for r in window] + [(b[0], b[1]) for b in m.get("mapBursts", [])])
        frames = re.search(r"Total frames rendered: (\d+)", part["gfxinfo"])
        row["frames"] = int(frames[1]) if frames else 0
        row["logcat"] = part["logcatLines"]
        row["tags"] = part.get("logTags", {})
        row.update(batterystats(part["batterystats"]))
        out.append(row)
        previous = part
    return out


def by_state(rows):
    """The segments of one state in a run, added up."""
    out = {}
    for row in rows:
        total = out.setdefault(row["state"], {"threads": defaultdict(float), "routes": defaultdict(lambda: [0, 0, 0]), "kinds": defaultdict(lambda: [0, 0]), "restarted": False})
        for key, value in row.items():
            if key in ("threads", "tags"):
                for name, s in value.items():
                    total.setdefault(key, defaultdict(float))[name] += s
            elif key == "routes":
                for name, v in value.items():
                    total["routes"][name] = [a + b for a, b in zip(total["routes"][name], v)]
            elif key == "kinds":
                for name, v in value.items():
                    total["kinds"][name] = [a + b for a, b in zip(total["kinds"][name], v)]
            elif key == "restarted":
                total["restarted"] |= value
            elif isinstance(value, (int, float)) and key != "pid":
                total[key] = total.get(key, 0) + value
    return out


def spread(values, digits=0):
    values = [v for v in values if v is not None]
    if not values:
        return "n/a"
    fmt = f"{{:,.{digits}f}}"
    if len(values) == 1:
        return fmt.format(values[0])
    return f"{fmt.format(statistics.median(values))} ({fmt.format(min(values))} to {fmt.format(max(values))})"


def per_hour(state, key, scale=1.0):
    if key not in state or not state.get("seconds"):
        return None
    return state[key] / state["seconds"] * 3600 / scale


def main(args):
    versions = {}
    for arg in args:
        name, folders = arg.split("=", 1)
        versions[name] = [by_state(parts_of(f)) for f in folders.split(",")]
    print(f"Runs: " + ", ".join(f"{name} {len(runs)}" for name, runs in versions.items()) + ". Median (lowest to highest).\n")

    print("### Data per part\n")
    print("| Part | Version | Minutes | UID down KB/h | UID up KB/h | yabrp API KB/h | Map KB/h | Parts / UID | Requests/h | Radio wake-ups/h |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for s in STATES:
        for name, runs in versions.items():
            states = [r[s] for r in runs if s in r]
            if not states:
                continue
            check = [((x.get("api_down", 0) + x.get("api_up", 0) + x.get("map_socket_down", 0) + x.get("map_socket_up", 0)) / (x["uid_down"] + x["uid_up"]) * 100) if x.get("uid_down") else None for x in states]
            print(f"| {NAMES[s]} | {name} | {spread([x['seconds'] / 60 for x in states], 1)} | {spread([per_hour(x, 'uid_down', 1e3) for x in states])} | {spread([per_hour(x, 'uid_up', 1e3) for x in states])} | "
                  f"{spread([((x['api_down'] + x['api_up']) / x['seconds'] * 3.6) for x in states])} | {spread([((x.get('map_socket_down', 0) + x.get('map_socket_up', 0)) / x['seconds'] * 3.6) for x in states])} | "
                  f"{spread(check)}% | {spread([per_hour(x, 'requests') for x in states])} | {spread([per_hour(x, 'wakeups') for x in states])} |")

    print("\n### Battery causes per part\n")
    print("| Part | Version | App CPU s/h | Busiest threads, CPU s/h | Frames/s | Map frames/s, phone and car | GPS on | Wakelock s/h | Notifications/h | Posts of the drive notification/h | Wakeup alarms/h | GC/h | Allocated MB/h | Log lines/h |")
    print("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
    for s in STATES:
        for name, runs in versions.items():
            states = [r[s] for r in runs if s in r]
            if not states:
                continue
            names = defaultdict(list)
            for x in states:
                for t, v in x["threads"].items():
                    names[t].append(v / x["seconds"] * 3600)
            top = sorted(names, key=lambda t: -statistics.median(names[t]))[:3]
            threads = "; ".join(f"{t} {statistics.median(names[t]):,.0f}" for t in top)
            print(f"| {NAMES[s]} | {name} | {spread([per_hour(x, 'cpu_s') for x in states])} | {threads} | {spread([x['frames'] / x['seconds'] for x in states], 1)} | "
                  f"{spread([x['frames_phone'] / x['seconds'] if 'frames_phone' in x else None for x in states], 1)}, {spread([x['frames_car'] / x['seconds'] if 'frames_car' in x else None for x in states], 1)} | "
                  f"{spread([x.get('gps_s', 0) / x['seconds'] * 100 for x in states])}% | {spread([per_hour(x, 'wakelock_s') for x in states], 1)} | {spread([per_hour(x, 'notifications') for x in states])} | {spread([per_hour(x, 'posts') for x in states])} | {spread([per_hour(x, 'wakeup_alarms') for x in states])} | "
                  f"{spread([per_hour(x, 'gc') for x in states])} | {spread([per_hour(x, 'alloc', 1e6) for x in states])} | {spread([per_hour(x, 'logcat') for x in states])} |")

    print("\n### Log lines by tag, per hour of the part (runs with tags only)\n")
    print("| Part | Version | Tags |")
    print("|---|---|---|")
    for s in STATES:
        for name, runs in versions.items():
            states = [r[s] for r in runs if s in r and r[s].get("tags")]
            if not states:
                continue
            tags = defaultdict(list)
            for x in states:
                for tag, n in x["tags"].items():
                    tags[tag].append(n / x["seconds"] * 3600)
            top = sorted(tags, key=lambda t: -statistics.median(tags[t]))[:6]
            print(f"| {NAMES[s]} | {name} | " + "; ".join(f"{t} {statistics.median(tags[t]):,.0f}" for t in top) + " |")

    print("\n### Requests to the yabrp server, whole run\n")
    print("| Version | Route | Requests | Up bytes | Down bytes | Down bytes per request |")
    print("|---|---|---|---|---|---|")
    for name, runs in versions.items():
        routes = defaultdict(list)
        for run in runs:
            total = defaultdict(lambda: [0, 0, 0])
            for state in run.values():
                for route, v in state["routes"].items():
                    total[route] = [a + b for a, b in zip(total[route], v)]
            for route, v in total.items():
                routes[route].append(v)
        for route in sorted(routes, key=lambda r: -statistics.median(v[2] for v in routes[r])):
            v = routes[route]
            print(f"| {name} | `{route}` | {spread([x[0] for x in v])} | {spread([x[1] for x in v])} | {spread([x[2] for x in v])} | {spread([x[2] / x[0] for x in v])} |")

    print("\n### Map downloads, whole run\n")
    print("| Version | Kind | Requests | Body bytes down |")
    print("|---|---|---|---|")
    for name, runs in versions.items():
        kinds = defaultdict(list)
        for run in runs:
            total = defaultdict(lambda: [0, 0])
            for state in run.values():
                for kind, v in state["kinds"].items():
                    total[kind] = [a + b for a, b in zip(total[kind], v)]
            for kind, v in total.items():
                kinds[kind].append(v)
        for kind in sorted(kinds, key=lambda k: -statistics.median(v[1] for v in kinds[k])):
            print(f"| {name} | {kind} | {spread([x[0] for x in kinds[kind]])} | {spread([x[1] for x in kinds[kind]])} |")
        sockets = [sum(s.get("map_socket_down", 0) + s.get("map_socket_up", 0) for s in run.values()) for run in runs]
        print(f"| {name} | all, on the sockets with TLS and headers | | {spread(sockets)} |")

    zooms = sorted({k for runs in versions.values() for run in runs for st in run.values() for k in st["kinds"] if k.startswith("tiles z")})
    if zooms:
        print("\n### Tiles by zoom per part, KB of body (requests)\n")
        print("| Part | Version | " + " | ".join(z[6:] for z in zooms) + " |")
        print("|---|---|" + "---|" * len(zooms))
        for s in STATES:
            for name, runs in versions.items():
                states = [r[s] for r in runs if s in r]
                if states:
                    print(f"| {NAMES[s]} | {name} | " + " | ".join(f"{spread([x['kinds'].get(z, [0, 0])[1] / 1e3 for x in states])} ({spread([x['kinds'].get(z, [0, 0])[0] for x in states])})" for z in zooms) + " |")

    print("\n### Whole run\n")
    print("| Version | Minutes | UID down | UID up | Android's count down | yabrp API down | Map sockets down | Parts and 52 B a packet / UID | CPU s | Restarted |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for name, runs in versions.items():
        def total(key, run):
            return sum(s.get(key, 0) for s in run.values())
        print(f"| {name} | {spread([total('seconds', r) / 60 for r in runs])} | {spread([total('uid_down', r) for r in runs])} | {spread([total('uid_up', r) for r in runs])} | {spread([total('bs_down', r) for r in runs])} | "
              f"{spread([total('api_down', r) for r in runs])} | {spread([total('map_socket_down', r) for r in runs])} | "
              f"{spread([(sum(total(k, r) for k in ('api_down', 'api_up', 'map_socket_down', 'map_socket_up')) + 52 * total('uid_packets', r)) / (total('uid_down', r) + total('uid_up', r)) * 100 for r in runs], 1)}% | {spread([total('cpu_s', r) for r in runs])} | {sum(any(s['restarted'] for s in r.values()) for r in runs)} |")


if __name__ == "__main__":
    main(sys.argv[1:])
