"""Reference passes from Skyfield for the Kotlin pass finder test (PassesReferenceTest).

usage: python gen_pass_vectors.py OUT.tsv active.json de421.bsp
Satellites: ISS, Tianhe, Hubble and 37 random low-Earth-orbit objects from the CelesTrak snapshot (seed 7).
Observers: six cities from 64 deg N to 34 deg S. Window: 2 days from the snapshot time. Every pass above 0 deg.
"""
import json, math, random, sys
from sgp4.api import Satrec
from sgp4 import omm
from skyfield.api import load, wgs84, EarthSatellite

out_path, cat_path, eph_path = sys.argv[1:4]
recs = json.load(open(cat_path))
by = {int(r["NORAD_CAT_ID"]): r for r in recs}
random.seed(7)
leo = [r for r in recs if float(r["MEAN_MOTION"]) > 11.25 and float(r["ECCENTRICITY"]) < 0.1 and int(r["NORAD_CAT_ID"]) not in (25544, 48274, 20580)]
pick = [by[25544], by[48274], by[20580]] + random.sample(leo, 37)
cities = [("Reykjavik", 64.1466, -21.9426), ("Helsinki", 60.1699, 24.9384), ("New York", 40.7128, -74.0060),
          ("Tokyo", 35.6762, 139.6503), ("Quito", -0.1807, -78.4678), ("Sydney", -33.8688, 151.2093)]
ts = load.timescale(); eph = load(eph_path); sun, earth = eph["sun"], eph["earth"]
t0 = ts.utc(2026, 12, 4, 8, 0, 0); t1 = ts.tt_jd(t0.tt + 2.0)
o = open(out_path, "w")
o.write("T\t%r\n" % (2451545.0 + (t0.utc_datetime().timestamp() - 946728000) / 86400.0))
n = 0
for r in pick:
    s = Satrec(); omm.initialize(s, r)
    o.write("S\t%d\t%r\t%r\t%r\t%r\t%r\t%r\t%r\t%r\n" % (s.satnum, s.jdsatepoch + s.jdsatepochF, s.no_kozai * 1440 / (2 * math.pi),
            s.ecco, math.degrees(s.inclo), math.degrees(s.nodeo), math.degrees(s.argpo), math.degrees(s.mo), s.bstar))
    sat = EarthSatellite.from_satrec(s, ts)
    for name, lat, lon in cities:
        topos = wgs84.latlon(lat, lon)
        times, events = sat.find_events(topos, t0, t1, altitude_degrees=0.0)
        cur = {}
        for t, ev in zip(times, events):
            if ev == 0: cur = {"aos": t}
            elif ev == 1 and "aos" in cur: cur["tca"] = t
            elif ev == 2 and "tca" in cur:
                el = (sat - topos).at(cur["tca"]).altaz()[0].degrees
                vis = bool(sat.at(cur["tca"]).is_sunlit(eph)) and (earth + topos).at(cur["tca"]).observe(sun).apparent().altaz()[0].degrees < -6
                u = lambda tt: 2451545.0 + (tt.utc_datetime().timestamp() - 946728000) / 86400.0
                o.write("P\t%s\t%r\t%r\t%r\t%r\t%r\t%r\t%d\n" % (name, lat, lon, u(cur["aos"]), u(cur["tca"]), u(t), float(el), vis))
                n += 1; cur = {}
o.close()
print(len(pick), "satellites,", n, "passes")
