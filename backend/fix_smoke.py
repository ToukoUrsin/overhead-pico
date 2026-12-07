"""Checks the search, observer, pass-visibility and closest fixes without the model: python3 fix_smoke.py"""
import json, os
os.environ["OVERHEAD_OFFLINE"] = "1"
import app
cat = app.catalog()
def C(name, lat, lon, tz, iso="2026-12-07T09:00:00+00:00"):
    return app.Ctx({"name": name, "lat": lat, "lon": lon, "tz": tz}, app.datetime.fromisoformat(iso), None)
c = C("Helsinki", 60.17, 24.94, "Europe/Helsinki")
for q in ["GOES-16", "STARLINK-1130", "starlink train", "Hubble", "ISS", "GEO-KOMPSAT 2A"]:
    res, s = app.t_search_catalog(c, cat, query=q, limit=3)
    print("SEARCH", q, "|", s, "|", res.get("match_note"))
m = C("Madrid", 40.4165, -3.70256, "Europe/Madrid")
res, s = app.t_search_catalog(m, cat, query="geostationary", limit=3); print("GEO", s, json.dumps(res["results"]))
o = C("Oulu", 65.01, 25.47, "Europe/Helsinki")
res, s = app.t_whats_overhead(o, cat, min_elevation_deg=0, limit=1); print("CLOSEST", json.dumps(res["closest"]), "| highest", json.dumps(res["highest"][:1]))
for name, lat, lon, tz in [("Tokyo", 35.6895, 139.69171, "Asia/Tokyo"), ("Beijing", 39.9075, 116.39723, "Asia/Shanghai"), ("Seattle", 47.6062, -122.3321, "America/Los_Angeles")]:
    x = C(name, lat, lon, tz, "2026-12-07T00:00:00+00:00")
    for norad in [48274, 25544]:
        res, s = app.t_next_passes(x, cat, norad, days=10, visible_only=True, limit=10)
        print("PASSES", name, norad, s)
        for p in res["passes"]: print("   ", p["aos_local"], p["max_elevation_deg"], p.get("estimated_magnitude_at_brightest"), p.get("in_earth_shadow_at_peak"), p.get("visible_from_local"), p.get("visible_until_local"), p.get("visible_highest_elevation_deg"))

t = C("Toronto", 43.65, -79.38, "America/Toronto", "2026-12-07T00:00:00+00:00")
res, s = app.t_brightest_now(t, cat); print("BRIGHT", s, json.dumps(res.get("visible_by_group")))
res, s = app.t_next_passes(t, cat, 25544, days=3); print("LIST", res["as_list"], res["now_local"], [p["starts_in_min"] for p in res["passes"]])

x = C("Tokyo", 35.6895, 139.69171, "Asia/Tokyo", "2026-12-07T09:00:00+00:00")
res, s = app.t_next_passes(x, cat, 48274, days=2, min_max_elevation_deg=0)
print("WHY", res["as_list"])
res, s = app.t_set_observer(x, cat, place="Lagos"); print("OBSNOW", json.dumps(res))

x = C("Cape", 0, 0, "UTC", "2026-12-06T22:30:00+00:00"); x.question = "hubble from 33.9S 18.4E"
res, s = app.t_set_observer(x, cat, place="33.9, 18.4"); print("HEMI", s)
x = C("Berlin", 52.52, 13.41, "Europe/Berlin", "2026-12-06T22:30:00+00:00")
res, s = app.t_search_catalog(x, cat, query="astra 19.2E"); print("ASTRA", json.dumps(res)[:500])
res, s = app.t_search_catalog(x, cat, query="geostationary"); print("GEO2", res["total_matches"])
x = C("London", 51.5, -0.12, "Europe/London", "2026-12-06T22:30:00+00:00")
res, s = app.t_next_passes(x, cat, 25544, days=10, min_max_elevation_deg=10, limit=10); print("SUMM", res.get("summary"))

x = C("Inari", 68.9, 27.03, "Europe/Helsinki", "2026-12-19T12:00:00+00:00")
res, s = app.t_next_passes(x, cat, 25544, days=3, min_max_elevation_deg=0, limit=10); print("INARI", res["as_list"])
x = C("Seattle", 47.6062, -122.3321, "America/Los_Angeles", "2026-12-07T00:00:00+00:00")
res, s = app.t_next_passes(x, cat, 48274, days=10, visible_only=True, limit=5); print("CSSSEA", res["as_list"])
x = C("Helsinki", 60.17, 24.94, "Europe/Helsinki", "2026-12-06T20:00:00+00:00")
res, s = app.t_brightest_now(x, cat); print("BRIGHTHEL", s, res.get("moment_checked"), json.dumps(res.get("brightest", [])[:2]))
print("EXT", [round(app.extinction(e), 2) for e in (90, 30, 10, 5, 3)])
