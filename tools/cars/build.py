#!/usr/bin/env python3
"""Builds server/src/main/resources/vehicles/open-ev-data.json, the cars that yabrp takes from open-ev-data.

usage: tools/cars/build.py

It downloads one release, checks its checksum, and keeps the cars that are sold in Europe and whose numbers can be right. For a newer
release change VERSION and SHA256, run it, and read what it says that it left out.

The WLTP range of the dataset is often the highest one of the maker, for the smallest wheels. rdw.json has the usual one from the Dutch vehicle
register for each car that was more than 5% above it: the median of the registered cars of the same version, battery and years. It also names
the cars of which fewer than 10 are registered, so that nobody can compare them. After a new release compare again.

Cars from before 2023 are not in open-ev-data, and a few newer ones are wrong there. They stand in older.json, typed by hand from the documents of their makers with a link for each
number, and with the median weight, WLTP range and WLTP consumption of the cars of that trade name in the Dutch vehicle register RDW. The
script makes older-cars.json of them.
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
OLDER = pathlib.Path(__file__).parent / "older.json"
OLDER_OUT = pathlib.Path(__file__).parents[2] / "server/src/main/resources/vehicles/older-cars.json"
RDW_KM = pathlib.Path(__file__).parent / "rdw.json"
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

# Cars whose numbers belong to another version, by make, model, trim and whole battery. Checked against the WLTP range and consumption of the
# registered cars at RDW on 31 December 2026.
ANOTHER = {
    ("Audi", "Q4 e-tron", "40", 52.0): "has the battery of the Q4 35, see older.json",
    ("Mercedes-Benz", "EQV", "Base", 60.0): "has the range of the EQV with 90 kWh",
    ("Zeekr", "001", "Extended Range", 140.0): "850 km, and no registered one goes further than 620",
}

# Cars of the last release that are left out on purpose. A plan with one of them says that the server does not know this car.
GONE = {"mercedes-benz-eqv-2023", "zeekr-001-140-kwh-extended-range-2023", "zeekr-001-140-kwh-extended-range-2024"}

# Weights that the dataset lacks, from the open data of the Dutch vehicle register RDW (CC0), read on 30 December 2026: the median of
# massa_rijklaar over the cars of this trade name first registered in 2023 to 2025, for the I-Pace since 2018. It is the weight that fits
# the others here: 1,615 kg for the e-Golf. RDW has one name for the Enyaq with and without the coupé roof.
RDW = "https://opendata.rdw.nl/d/m9d7-ebf2"
RDW_KG = {
    "Škoda Enyaq iV 60": 1999, "Škoda Enyaq iV 80": 2111, "Škoda Enyaq iV 80x": 2205, "Škoda Enyaq iV RS": 2264,
    "Škoda Elroq Base": 2119, "Škoda Elroq RS RS": 2229, "Jaguar I-PACE Base": 2244,
}

# Model and version for the list, where the dataset has another spelling than the older cars. IDs and names stay as they are.
KIND = {"LEAF": ("Leaf", ""), "Elroq RS": ("Elroq", "RS")}


def reference(usable_kwh, wltp_km, mass_kg):
    """Wh/km at a steady 110 km/h, an estimate."""
    wltp = usable_kwh * 1000 / wltp_km
    force = (wltp * 3.6 - AUX_KW * 3600 / WLTP_KMH) * DRIVE_EFFICIENCY
    rolling = ROLLING * mass_kg * 9.81
    steady = rolling + (force - rolling) * AIR_110_TO_WLTP
    return min(HIGHEST * wltp, max(LOWEST * wltp, (steady / DRIVE_EFFICIENCY + AUX_KW * 3600 / 110) / 3.6))


def slug(name):
    return re.sub(r"[^a-z0-9]+", "-", name.lower().replace("š", "s").replace("ë", "e").replace("é", "e")).strip("-")


def write(file, source, cars):
    cars.sort(key=lambda car: car["name"].lower().replace("š", "s"))
    lines = ",\n".join(json.dumps(car, ensure_ascii=False) for car in cars)
    file.write_text(f'{{"source": "{source}", "cars": [\n{lines}\n]}}\n')


def older():
    result = []
    for car in json.loads(OLDER.read_text()):
        name = " ".join(filter(None, [car["make"], car["model"], car["version"]]))
        first, last = car["firstYear"], car["lastYear"]
        result.append({
            # An entry whose name changed keeps its ID.
            "id": car.get("id", f"{slug(name)}-{first}"), "name": f"{name} {first}" + (f" to {last}" if last > first else ""),
            **{field: car[field] for field in ("acKw", "dcKw", "grossKwh", "usableKwh", "massKg", "make", "model", "version", "firstYear", "lastYear")},
            "plugs": sorted({"TYPE2", *car["plugs"]}), "referenceWhPerKm": round(reference(car["usableKwh"], car["wltpKm"], car["massKg"])),
            "regenMaxKw": round(min(150, max(40, 0.4 * car["motorKw"]))), "estimates": sorted(["referenceWhPerKm", "regenMaxKw", *car["estimates"]]),
            "wltpKm": car["wltpKm"], "rdw": ["massKg", "wltpKm"],
        })
    return result


def main():
    data = urllib.request.urlopen(URL, timeout=60).read()
    if hashlib.sha256(data).hexdigest() != SHA256:
        sys.exit("The file has another checksum")
    usual = json.loads(RDW_KM.read_text())
    left_out = collections.Counter()
    odd = []
    cars = {}
    for car in json.loads(data)["vehicles"]:
        battery, charging = car["battery"], car["charging"]
        wltp = [one["range_km"] for one in car["range"].get("rated", []) if one["cycle"] == "wltp"]
        gross, usable = battery.get("pack_capacity_kwh_gross"), battery["pack_capacity_kwh_net"]
        mass, dc = car.get("weights", {}).get("curb_weight_kg"), charging.get("dc", {}).get("max_power_kw")
        weighed = None if mass else RDW_KG.get(f"{car['make']['name']} {car['model']['name']} {car['trim']['name']}".replace(" Coupé", ""))
        mass = mass or weighed
        found = {port["connector"] for port in car["charge_ports"]}
        why = (
            "numbers of another version" if (car["make"]["name"], car["model"]["name"], car["trim"]["name"], gross) in ANOTHER
            else "not sold in Europe" if not EUROPE & set(car["markets"])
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
            **({"rdw": ["massKg"]} if weighed else {}),
        }
        cars.setdefault((make, model, json.dumps(profile, sort_keys=True)), []).append((name, car["year"], kind, round(wltp[0])))
    # The same numbers over several years and trims are one car, with the shortest name.
    kinds = {}
    kms = {}
    merged = {}
    for (make, model, profile), seen in cars.items():
        name, _, kind, _ = min(seen, key=lambda one: len(one[0]))
        # For the steps in the app and on the page: the make, the model without it, and the version without the words of the model.
        model = model.removeprefix(make).strip() or model
        version = " ".join(word for word in kind.split() if word not in model.split())
        model, version = KIND.get(model, (model, version))
        kinds[name, profile] = {"make": make, "model": model, "version": version.replace("PRO", "Pro")}
        merged[name, profile] = [year for _, year, _, _ in seen]
        kms[name, profile] = min(km for _, _, _, km in seen)
    cars = merged
    # Two of one name and year get their battery in the name.
    twins = collections.Counter((name, min(years)) for (name, _), years in cars.items())
    result = []
    for (name, profile), years in cars.items():
        first, last = min(years), max(years)
        kind = dict(kinds[name, profile])
        km = kms[name, profile]
        if twins[name, first] > 1:
            battery = f" {json.loads(profile)['usableKwh']:.0f} kWh"
            name += battery
            kind["version"] = (kind["version"] + battery).strip()
        car = {"id": f"{slug(name)}-{first}", "name": f"{name} {first}" + (f" to {last}" if last > first else ""), **json.loads(profile)}
        car |= {**kind, "firstYear": first, "lastYear": last, "wltpKm": km}
        if car["id"] in usual["usualKm"]:
            car["wltpKm"] = usual["usualKm"][car["id"]]
            car["referenceWhPerKm"] = round(reference(car["usableKwh"], car["wltpKm"], car["massKg"]))
            car["rdw"] = sorted([*car.get("rdw", []), "wltpKm"])
        if car["id"] in usual["unchecked"]:
            car["estimates"] = sorted([*car["estimates"], "wltpKm"])
        if any(other["id"] == car["id"] for other in result):
            left_out["twice with other numbers"] += 1
            odd.append(f"{car['name']}: twice")
            continue
        result.append(car)
    old = older()
    # Saved plans and settings know a car by its ID.
    lost = {car["id"] for file in (OUT, OLDER_OUT) if file.exists() for car in json.loads(file.read_text())["cars"]} - {car["id"] for car in result + old} - GONE
    if lost:
        sys.exit(f"These IDs are gone: {sorted(lost)}")
    unknown = {*usual["usualKm"], *usual["unchecked"]} - {car["id"] for car in result}
    if unknown:
        sys.exit(f"rdw.json names cars that are not there: {sorted(unknown)}")
    write(OUT, f"open-ev-data v{VERSION}, CDLA-Permissive-2.0", result)
    both = {car["id"] for car in old} & {car["id"] for car in result}
    if both:
        sys.exit(f"In both files: {sorted(both)}")
    write(OLDER_OUT, "The documents of the maker, with links in tools/cars/older.json", old)
    print(f"{len(old)} older cars")
    print(f"{len(result)} cars, {OUT.stat().st_size} bytes. Left out: {dict(left_out)}")
    print("Look at these:", *sorted(odd), sep="\n  ")


if __name__ == "__main__":
    main()
