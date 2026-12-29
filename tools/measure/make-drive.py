#!/usr/bin/env python3
"""Makes the standard drive of docs/measuring.md from a plan of a yabrp server. Run it once; the file it writes is committed.

usage: make-drive.py <server url> <out.csv>

The file has a header line "# trip <json>" with the stops for the app, then one line a second:
t (s from the start of the drive), lat, lon, speed (km/h), state, net (1 with network, 0 without).
"""
import json
import math
import sys
import urllib.request

START = {"label": "Oslo S", "lat": 59.91093, "lon": 10.75240}
GOAL = {"label": "Minnesund", "lat": 60.39940, "lon": 11.22510}
VEHICLE = "vw-e-golf-2019"
START_PERCENT = 40
CHARGE_TO = 45
CHARGE_S = 600
# Minute 2, in the city: the car misses a turn and drives over 1 km away before it comes back.
MISS_AT_S = 120
SCREEN_ON_S = 780
OFFLINE_AFTER_S = 120
OFFLINE_S = 300
OTHER_APP_S = 780


def call(server, path, body):
    request = urllib.request.Request(server + "/api/v1" + path, json.dumps(body).encode(), {"Content-Type": "application/json"})
    return json.load(urllib.request.urlopen(request, timeout=300))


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


def encode(points):
    out, last = [], (0, 0)
    for lat, lon in points:
        here = (round(lat * 1e5), round(lon * 1e5))
        for delta in (here[0] - last[0], here[1] - last[1]):
            value = ~(delta << 1) if delta < 0 else delta << 1
            while value >= 0x20:
                out.append(chr((0x20 | (value & 0x1F)) + 63))
                value >>= 5
            out.append(chr(value + 63))
        last = here
    return "".join(out)


def metres(a, b):
    r = 6371000
    p1, p2 = math.radians(a[0]), math.radians(b[0])
    h = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(math.radians(b[1] - a[1]) / 2) ** 2
    return 2 * r * math.asin(math.sqrt(h))


def along(line, cumulative, m):
    """The point m metres along the line."""
    m = max(0.0, min(m, cumulative[-1]))
    lo, hi = 0, len(cumulative) - 1
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if cumulative[mid] <= m:
            lo = mid
        else:
            hi = mid
    part = (m - cumulative[lo]) / max(cumulative[hi] - cumulative[lo], 0.001)
    a, b = line[lo], line[hi]
    return (a[0] + (b[0] - a[0]) * part, a[1] + (b[1] - a[1]) * part)


def cumulate(line):
    out = [0.0]
    for a, b in zip(line, line[1:]):
        out.append(out[-1] + metres(a, b))
    return out


def main(server, out):
    road = call(server, "/road", {"places": [{"lat": START["lat"], "lon": START["lon"]}, {"lat": GOAL["lat"], "lon": GOAL["lon"]}]})
    line = decode(road["polyline"])
    cum = cumulate(line)
    # The charger: a fast one near the middle of the road.
    sparse = [along(line, cum, m) for m in range(0, int(cum[-1]), 200)]
    found = call(server, "/chargers", {"vehicleId": VEHICLE, "line": encode(sparse), "withinM": 1500, "minKw": 50})
    half = cum[-1] / 2

    def to_middle(c):
        return min(metres((c["lat"], c["lon"]), p) for p in sparse[int(len(sparse) * 0.4):int(len(sparse) * 0.6)])

    charger = min(found, key=to_middle)
    stop = {"label": charger["charger"]["name"], "lat": charger["lat"], "lon": charger["lon"], "charger": charger["charger"]["id"], "chargeTo": CHARGE_TO}
    trip = {"stops": [START, stop, GOAL], "battery": START_PERCENT}
    plan = call(server, "/plans", {"stops": [
        {"lat": START["lat"], "lon": START["lon"], "label": START["label"]},
        {"lat": stop["lat"], "lon": stop["lon"], "label": stop["label"], "chargeHere": True, "chargeToPercent": CHARGE_TO},
        {"lat": GOAL["lat"], "lon": GOAL["lon"], "label": GOAL["label"]},
    ], "startBatteryPercent": START_PERCENT, "vehicleId": VEHICLE})["plan"]
    assert plan["status"] == "ok" and len(plan["stops"]) == 3, (plan["status"], plan.get("code"), plan.get("reason"), [(s["name"], s.get("chargeMinutes")) for s in plan.get("stops", [])])
    profile = plan["profile"]
    line = decode(plan["polyline"])
    cum = cumulate(line)
    line_at = [0.0]
    for m in profile["lineM"]:
        line_at.append(line_at[-1] + m)
    # Where the charger is on the line: the profile counts road metres, the stops too.
    road_at = [0.0]
    for m in profile["distanceM"]:
        road_at.append(road_at[-1] + m)
    first_leg = plan["stops"][1]["distanceM"]
    i = max(k for k in range(len(road_at)) if road_at[k] <= first_leg)
    i = min(i, len(profile["lineM"]) - 1)
    stop_line_m = line_at[i] + (first_leg - road_at[i]) / max(profile["distanceM"][i], 1) * profile["lineM"][i]

    def speed_at(line_m):
        k = max(0, min(len(profile["lineM"]) - 1, next((j for j in range(len(line_at) - 1) if line_at[j + 1] > line_m), len(profile["lineM"]) - 1)))
        return profile["distanceM"][k] / max(profile["seconds"][k], 1), profile["lineM"][k] / max(profile["distanceM"][k], 1)

    rows = []
    t = 0
    pos_m = 0.0

    def drive_to(end_m, state_of):
        nonlocal t, pos_m
        while pos_m < end_m:
            speed, ratio = speed_at(pos_m)
            pos_m = min(end_m, pos_m + speed * ratio)
            here = along(line, cum, pos_m)
            rows.append((t, here, speed * 3.6, *state_of(t)))
            t += 1

    def states_first_leg(now):
        state = "a" if now < SCREEN_ON_S else "b"
        offline = SCREEN_ON_S + OFFLINE_AFTER_S <= now < SCREEN_ON_S + OFFLINE_AFTER_S + OFFLINE_S
        return state, 0 if offline else 1

    # The missed turn: from a place near MISS_AT_S, a road to one side and back to the plan 1 km further on. The shortest such
    # detour that goes at least 1 km away from the plan, so that the app sees the car off the route.
    def detour_from(start_m, side_sign, side_m):
        here = along(line, cum, start_m)
        ahead = along(line, cum, start_m + 300)
        east = (ahead[1] - here[1]) * math.cos(math.radians(here[0]))
        north = ahead[0] - here[0]
        size = math.hypot(east, north) or 1
        side = (here[0] - side_sign * east / size * side_m / 111320, here[1] + side_sign * north / size * side_m / 111320 / math.cos(math.radians(here[0])))
        back = along(line, cum, start_m + 1000)
        detour = decode(call(server, "/road", {"places": [{"lat": here[0], "lon": here[1]}, {"lat": side[0], "lon": side[1]}, {"lat": back[0], "lon": back[1]}]})["polyline"])
        far = max(min(metres(p, q) for q in line[::3]) for p in detour)
        return detour, far

    def miss():
        nonlocal t, pos_m
        best = None
        for extra_s in range(0, 241, 60):
            start_m = pos_m + extra_s * 10
            for side_sign in (1, -1):
                detour, far = detour_from(start_m, side_sign, 1500)
                length = cumulate(detour)[-1]
                print(f"detour at {start_m:.0f} m side {side_sign}: {length:.0f} m long, {far:.0f} m away", file=sys.stderr)
                if far >= 1000 and (best is None or length < best[0]):
                    best = (length, start_m, detour)
        length, start_m, detour = best
        # Up to the place where the car misses the turn, on the plan.
        while pos_m < start_m:
            speed, ratio = speed_at(pos_m)
            pos_m = min(start_m, pos_m + speed * ratio)
            rows.append((t, along(line, cum, pos_m), speed * 3.6, *states_first_leg(t)))
            t += 1
        dcum = cumulate(detour)
        m = 0.0
        while m < dcum[-1]:
            m = min(dcum[-1], m + 50 / 3.6)
            rows.append((t, along(detour, dcum, m), 50.0, *states_first_leg(t)))
            t += 1
        pos_m = start_m + 1000
        return dcum[-1]

    # First leg with the missed turn in it.
    while pos_m < stop_line_m:
        if t == MISS_AT_S:
            detour_m = miss()
            continue
        speed, ratio = speed_at(pos_m)
        pos_m = min(stop_line_m, pos_m + speed * ratio)
        rows.append((t, along(line, cum, pos_m), speed * 3.6, *states_first_leg(t)))
        t += 1
    at = along(line, cum, stop_line_m)
    for _ in range(CHARGE_S):
        rows.append((t, at, 0.0, "d", 1))
        t += 1
    leave = t
    drive_to(cum[-1], lambda now: ("c" if now < leave + OTHER_APP_S else "a", 1))
    with open(out, "w") as f:
        f.write("# The standard drive of docs/measuring.md, made by tools/measure/make-drive.py. Public roads, made-up car.\n")
        f.write("# trip " + json.dumps(trip, ensure_ascii=False) + "\n")
        f.write("# t,lat,lon,kmh,state,net\n")
        for t, (lat, lon), kmh, state, net in rows:
            f.write(f"{t},{lat:.6f},{lon:.6f},{kmh:.0f},{state},{net}\n")
    first = sum(1 for r in rows if r[3] in "ab" and r[0] < leave)
    print(f"charger {stop['label']} {charger['charger'].get('powerKw')} kW, detour {detour_m:.0f} m, first leg {first} s, charge {CHARGE_S} s, second leg {len(rows) - leave} s, total {len(rows)} s, {cum[-1] / 1000:.1f} km")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
