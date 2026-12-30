#!/usr/bin/env python3
"""Builds server/src/main/resources/vehicles/open-ev-data.json, the cars that yabrp takes from open-ev-data.

usage: tools/cars/build.py

It downloads one release, checks its checksum, and keeps the cars that are sold in Europe and whose numbers can be right. For a newer
release change VERSION and SHA256, run it, and read what it says that it left out.
"""
import collections
import hashlib
import json
import pathlib
import re
import sys
import urllib.request

VERSION = "1.24.0"
SHA256 = "38c4f579c8fb4edf27921faa79d9eb27069f522d088578e95637fa9dfe4ef786"
URL = f"https://github.com/open-ev-data/open-ev-data-dataset/releases/download/v{VERSION}/open-ev-data-v{VERSION}.json"
OUT = pathlib.Path(__file__).parents[2] / "server/src/main/resources/vehicles/open-ev-data.json"

EUROPE = {"AT", "BE", "CH", "CZ", "DE", "DK", "ES", "FI", "FR", "GB", "GR", "IE", "IT", "NL", "NO", "PL", "PT", "SE"}
# Cars that are sold in Europe have these plugs there, whatever the data says about other markets.
PLUGS = {"type2": "TYPE2", "type1": "TYPE2", "ccs2": "CCS2", "ccs1": "CCS2", "nacs": "CCS2", "gb_t_dc": "CCS2", "chademo": "CHADEMO"}
AS_IN_EUROPE = {"type2", "ccs2", "chademo"}

# The e-Golf of the repository: 32 kWh, 231 km WLTP, 1,615 kg, and 190 Wh/km at a steady 110 km/h. A car needs more at 110 km/h than in
# the WLTP test because of the air. Rolling follows the weight, and the rest of the test is air. The two numbers below give the e-Golf 190.
ROLLING = 0.0153
AIR_110_TO_WLTP = 2.03
DRIVE_EFFICIENCY = 0.9
AUX_KW = 0.3
WLTP_KMH = 46.5


# The estimate stays within these multiples of the WLTP consumption. The e-Golf has 1.37. Without the lower one, streamlined cars come out
# too good, and a plan that promises too much is worse than one that is careful.
LOWEST, HIGHEST = 1.30, 1.45

# WLTP consumption of a car in Wh/km. Outside of it the range is of another test, or the battery is wrong.
POSSIBLE = 100, 250

WRONG = {"Tesla Model Y Long Range AWD": "goes further than the lighter Model 3 with the same battery, so the range is of another test"}


def reference(usable_kwh, wltp_km, mass_kg):
    """Wh/km at a steady 110 km/h, an estimate."""
    wltp = usable_kwh * 1000 / wltp_km
    force = (wltp * 3.6 - AUX_KW * 3600 / WLTP_KMH) * DRIVE_EFFICIENCY
    rolling = ROLLING * mass_kg * 9.81
    steady = rolling + (force - rolling) * AIR_110_TO_WLTP
    return min(HIGHEST * wltp, max(LOWEST * wltp, (steady / DRIVE_EFFICIENCY + AUX_KW * 3600 / 110) / 3.6))


def main():
    data = urllib.request.urlopen(URL, timeout=60).read()
    if hashlib.sha256(data).hexdigest() != SHA256:
        sys.exit("The file has another checksum")
    left_out = collections.Counter()
    odd = []
    cars = {}
    for car in json.loads(data)["vehicles"]:
        battery, charging = car["battery"], car["charging"]
        wltp = [one["range_km"] for one in car["range"].get("rated", []) if one["cycle"] == "wltp"]
        gross, usable = battery.get("pack_capacity_kwh_gross"), battery["pack_capacity_kwh_net"]
        mass, dc = car.get("weights", {}).get("curb_weight_kg"), charging.get("dc", {}).get("max_power_kw")
        found = {port["connector"] for port in car["charge_ports"]}
        why = (
            "not sold in Europe" if not EUROPE & set(car["markets"])
            else "also burns fuel" if "phev" in car["unique_code"] or "erev" in car["unique_code"]
            else "never built" if car.get("availability", {}).get("status") == "announced"
            else "no WLTP range" if not wltp
            else "no weight" if not mass
            else "no gross battery" if not gross
            else "no fast charging" if not dc or not found - {"type1", "type2", "gb_t_ac"}
            else None
        )
        if why:
            left_out[why] += 1
            continue
        make, model = car["make"]["name"], car["model"]["name"]
        kind = (car.get("variant") or {}).get("name") or car["trim"]["name"]
        kind = "" if kind in ("Base", "Standard", model) else kind
        name = " ".join(dict.fromkeys(filter(None, [make if not model.startswith(make) else "", model, kind])))
        name = re.sub(r"\b(\S+)( \1\b)+", r"\1", name)
        # The usable battery is never the whole one. The e-Golf uses 89%, newer cars around 94%.
        guessed = usable > gross * 0.985
        if guessed:
            usable = round(gross * 0.94, 1)
        wh = round(reference(usable, wltp[0], mass))
        if name in WRONG or not POSSIBLE[0] <= usable * 1000 / wltp[0] <= POSSIBLE[1]:
            left_out["impossible range"] += 1
            odd.append(f"{name} {car['year']}: {usable} kWh, {wltp[0]:.0f} km, {mass:.0f} kg gives {wh} Wh/km")
            continue
        estimates = ["referenceWhPerKm", "regenMaxKw"] + (["usableKwh"] if guessed else []) + ([] if found <= AS_IN_EUROPE else ["plugs"])
        profile = {
            "grossKwh": gross, "usableKwh": usable, "massKg": round(mass), "plugs": sorted({"TYPE2"} | {PLUGS[one] for one in found if one in PLUGS}),
            "acKw": charging["ac"]["max_power_kw"], "dcKw": dc, "referenceWhPerKm": wh,
            "regenMaxKw": round(min(150, max(40, 0.4 * car["powertrain"].get("system_power_kw", 100)))), "estimates": sorted(estimates),
        }
        cars.setdefault((make, model, json.dumps(profile, sort_keys=True)), []).append((name, car["year"], kind))
    # The same numbers over several years and trims are one car, with the shortest name.
    kinds = {}
    merged = {}
    for (make, model, profile), seen in cars.items():
        name, _, kind = min(seen, key=lambda one: len(one[0]))
        # For the steps in the app and on the page: the make, the model without it, and the version without the words of the model.
        model = model.removeprefix(make).strip() or model
        kinds[name, profile] = {"make": make, "model": model, "version": " ".join(word for word in kind.split() if word not in model.split())}
        merged[name, profile] = [year for _, year, _ in seen]
    cars = merged
    # Two of one name and year get their battery in the name.
    twins = collections.Counter((name, min(years)) for (name, _), years in cars.items())
    result = []
    for (name, profile), years in cars.items():
        first, last = min(years), max(years)
        kind = dict(kinds[name, profile])
        if twins[name, first] > 1:
            battery = f" {json.loads(profile)['usableKwh']:.0f} kWh"
            name += battery
            kind["version"] = (kind["version"] + battery).strip()
        slug = re.sub(r"[^a-z0-9]+", "-", name.lower().replace("š", "s").replace("ë", "e").replace("é", "e")).strip("-")
        car = {"id": f"{slug}-{first}", "name": f"{name} {first}" + (f" to {last}" if last > first else ""), **json.loads(profile)}
        car |= {**kind, "firstYear": first, "lastYear": last}
        if any(other["id"] == car["id"] for other in result):
            left_out["twice with other numbers"] += 1
            odd.append(f"{car['name']}: twice")
            continue
        result.append(car)
    result.sort(key=lambda car: car["name"].lower())
    lines = ",\n".join(json.dumps(car, ensure_ascii=False) for car in result)
    OUT.write_text(f'{{"source": "open-ev-data v{VERSION}, CDLA-Permissive-2.0", "cars": [\n{lines}\n]}}\n')
    print(f"{len(result)} cars, {OUT.stat().st_size} bytes. Left out: {dict(left_out)}")
    print("Look at these:", *sorted(odd), sep="\n  ")


if __name__ == "__main__":
    main()
