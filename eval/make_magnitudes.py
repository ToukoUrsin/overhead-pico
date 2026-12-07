"""Builds android/app/src/main/assets/mag.csv: an estimated standard magnitude for every object in orbit.

The standard magnitude m1000 is the brightness at 1000 km range and 90 degrees phase angle.
Sources, in order of preference:
  0. Measured: the object's own median standard magnitude from Mini-MegaTORTORA photometry taken before the
     held-out test night (eval/data/mmt_stdmag_dev.csv, tracks dated 2026-11-25 or earlier).
  0b. A class default fitted on that dev set (median standard magnitude of the class: Starlink by generation,
     OneWeb, Guowang, Qianfan, Kuiper, Globalstar, Iridium, rocket bodies, other payloads, debris).
  1. Starlink and OneWeb: published means of MMT9 / visual photometry (Mallama et al. 2023,
     arXiv:2309.14152, Table and sections 5.1-5.5; Mallama 2020, arXiv:2012.05100 for OneWeb;
     secular trends from Mallama 2026, arXiv:2604.13145). Starlink model is taken from the launch date.
  2. Other objects with a radar cross-section in the CelesTrak SATCAT: a diffuse sphere of albedo 0.2
     with optical area equal to the RCS: m1000 = 6.69 - 2.5 log10(RCS m^2).
  2b. Cubesat fleets (Lemur, Flock/Dove, SpaceBEE, Astrocast) and unnamed rideshare objects (TRANSPORTER-n OBJECT x) with no radar size: the same diffuse sphere with
     about 0.1 m^2, a 3U cubesat with its panels out: m1000 = 9.2. The generic payload class median (big
     spacecraft dominate it) would make them several magnitudes too bright.
  3. Otherwise a default by object type.
Run it anywhere with network access: python3 eval/make_magnitudes.py
"""
import csv, io, math, urllib.request, os, sys

OUT = os.path.join(os.path.dirname(__file__), "..", "android", "app", "src", "main", "assets", "mag.csv")

# 1000-km magnitudes from the literature (see docstring).
STARLINK = [  # (launched before, m1000, kind)
    ("2020-08-01", 5.89, "SO"),        # Original design, Mallama 2021b: 5.89
    ("2021-07-01", 7.21 - 0.6, "SV"),  # VisorSat 7.21 (2021b), brightened 0.6 mag by 2026 (2604.13145)
    ("2023-02-27", 7.21 - 0.5, "SP"),  # Post-VisorSat: 0.5 mag brighter than VisorSat (2309.14152 s5.3)
    ("9999-12-31", 7.87, "SM"),        # Gen 2 Mini, on-station mitigated: 7.87 (2309.14152 s5.5)
]
# Crewed stations, which the dev set does not cover:
# ISS: MMT's own all-time median standard magnitude (5 tracks, latest 2017-12-13; satellite page 4123).
# Tiangong core module: no published standard magnitude found. Favourable passes reach about -2 at about 400 km
# (Space.com, 2026), which scales to about 0 at 1000 km; a rough value, marked LIT.
STATIONS = {"25544": (-0.47, "MMTall"), "48274": (0.0, "LIT")}
ONEWEB = (7.18 + 0.4, "OW")  # Mallama 2020: 7.18; dimmed 0.4 mag by 2026 (2604.13145)
CUBE = (round(6.69 - 2.5 * math.log10(0.1), 1), "CUBE")
CUBE_FLEETS = ("LEMUR", "FLOCK", "DOVE", "SPACEBEE", "ASTROCAST", "TRANSPORTER-", "BANDWAGON-")  # rideshare objects are mostly cubesats
DEFAULT = {"PAY": 6.5, "R/B": 5.0, "DEB": 9.0, "UNK": 8.0}

DEV = os.path.join(os.path.dirname(__file__), "data", "mmt_stdmag_dev.csv")
MEASURED, CLASS = {}, {}
# EXCLUDE_TEST=1: leave every held-out test object out of the dev set (measured values and class medians) and
# write eval/data/mag_unseen.csv, to score the model on objects it has never measured.
EXCL = set()
if os.environ.get("EXCLUDE_TEST"):
    EXCL = {r["norad"] for r in csv.DictReader(open(os.path.join(os.path.dirname(__file__), "data", "mmt_heldout.csv")))}
    OUT = os.path.join(os.path.dirname(__file__), "data", "mag_unseen.csv")

def klass(r):
    name, typ, launch = r["OBJECT_NAME"], r["OBJECT_TYPE"], r.get("LAUNCH_DATE") or ""
    if name.startswith("STARLINK"):
        for before, _, k in STARLINK:
            if launch < before: return k
    for p, k in (("ONEWEB", "OW"), ("HULIANWANG", "GW"), ("GUOWANG", "GW"), ("QIANFAN", "QF"), ("KUIPER", "KU"), ("GLOBALSTAR", "GS"), ("IRIDIUM", "IR")):
        if name.startswith(p): return k
    return {"R/B": "RB", "DEB": "DEB", "PAY": "PAY"}.get(typ, "UNK")

def load_dev(rows):
    if not os.path.exists(DEV): return
    by_id = {r["NORAD_CAT_ID"]: r for r in rows}
    per = {}
    for d in csv.DictReader(open(DEV)):
        if d.get("last_track_utc", "") >= "2026-11-26": continue  # never the test night
        if d["norad"] in EXCL: continue
        try: m = float(d["stdmag_median"])
        except (ValueError, KeyError): continue
        MEASURED[d["norad"]] = m
        if d["norad"] in by_id: per.setdefault(klass(by_id[d["norad"]]), []).append(m)
    for k, v in per.items():
        if len(v) >= 5: CLASS[k] = sorted(v)[len(v) // 2]

def m1000(r):
    if r["NORAD_CAT_ID"] in MEASURED: return MEASURED[r["NORAD_CAT_ID"]], "MMT"
    if r["NORAD_CAT_ID"] in STATIONS: return STATIONS[r["NORAD_CAT_ID"]]
    # CelesTrak lists some docked station modules as their own objects (ISS (UNITY), CSS (WENTIAN) ...) with the
    # station's own orbit: they are the same lit structure in the sky, so they get the station's brightness.
    if r["OBJECT_NAME"].startswith("ISS ("): return STATIONS["25544"]
    if r["OBJECT_NAME"].startswith("CSS ("): return STATIONS["48274"]
    k = klass(r)
    name, typ, rcs, launch = r["OBJECT_NAME"], r["OBJECT_TYPE"], r.get("RCS") or "", r.get("LAUNCH_DATE") or ""
    # Constellation classes are near-identical spacecraft: their dev-set median beats anything else we have.
    # Generic classes (other payloads, rocket bodies, debris) span huge sizes, so an object's own radar
    # cross-section, when the SATCAT has one, comes before the class median.
    if k == "PAY" and not rcs.strip() and name.startswith(CUBE_FLEETS): return CUBE
    if k in CLASS and (k not in ("PAY", "RB", "DEB", "UNK") or not rcs.strip()): return CLASS[k], "C" + k
    if name.startswith("STARLINK"):
        for before, m, k in STARLINK:
            if launch < before:
                return m, k
    if name.startswith("ONEWEB"):
        return ONEWEB
    if rcs:
        try:
            a = float(rcs)
            if a > 0:
                return 6.69 - 2.5 * math.log10(a), "RCS"
        except ValueError:
            pass
    return DEFAULT.get(typ, 8.0), typ.replace("/", "")

def main():
    src = sys.argv[1] if len(sys.argv) > 1 else "https://celestrak.org/pub/satcat.csv"
    data = open(src).read() if os.path.exists(src) else urllib.request.urlopen(src, timeout=120).read().decode()
    rows = [r for r in csv.DictReader(io.StringIO(data)) if not r.get("DECAY_DATE")]
    load_dev(rows)
    print("measured objects", len(MEASURED), "class defaults", CLASS)
    with open(OUT, "w") as f:
        f.write("norad,m1000,kind\n")
        for r in rows:
            m, k = m1000(r)
            f.write("%s,%.1f,%s\n" % (r["NORAD_CAT_ID"], m, k))
    print("wrote", len(rows), "objects to", os.path.normpath(OUT))

if __name__ == "__main__":
    main()
