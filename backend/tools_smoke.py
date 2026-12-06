"""Runs the agent's tools without the model (no network model calls): python3 tools_smoke.py"""
import json, sys, time
import app

cat = app.catalog()
def ctx(lat, lon, name, tz, iso):
    return app.Ctx({"name": name, "lat": lat, "lon": lon, "tz": tz}, app.datetime.fromisoformat(iso), None)
for city, lat, lon, tz, iso in [("Helsinki", 60.17, 24.94, "Europe/Helsinki", "2026-12-06T15:30:00+00:00"),
                                ("Helsinki", 60.17, 24.94, "Europe/Helsinki", "2026-12-06T18:30:00+00:00"),
                                ("Lisbon", 38.72, -9.14, "Europe/Lisbon", "2026-12-06T18:30:00+00:00")]:
    c = ctx(lat, lon, city, tz, iso); t0 = time.time()
    res, s = app.t_brightest_now(c, cat)
    print(city, iso, s, "%.1fs" % (time.time() - t0)); print(json.dumps(res["brightest"][:5]))
    res, s = app.t_next_passes(c, cat, 25544, days=10, visible_only=True, limit=3)
    print("ISS:", s); print(json.dumps(res.get("passes", res)[:3]))
