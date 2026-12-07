"""Checks the v2.0.1 fixes without the model: python3 fix_smoke2.py"""
import json, os
os.environ["OVERHEAD_OFFLINE"] = "1"
import app
cat = app.catalog()
def C(name, lat, lon, tz, iso="2026-12-07T09:00:00+00:00"):
    return app.Ctx({"name": name, "lat": lat, "lon": lon, "tz": tz}, app.datetime.fromisoformat(iso), None)
x = C("Helsinki", 60.17, 24.94, "Europe/Helsinki")
for p in ["Tokio", "Paris", "Moskau", "Springfield"]:
    res, s = app.t_set_observer(x, cat, place=p); print("GEO", p, "|", s, res.get("lat"), res.get("lon"))
b = C("Berlin", 52.52, 13.41, "Europe/Berlin")
res, s = app.t_search_catalog(b, cat, query="astra 19.2E", limit=3); print("ASTRA", s, res.get("match_note"))
n = res["results"][0]["norad"]; r2, s2 = app.t_next_passes(b, cat, n); print("ASTRA PASS", s2)
a = C("Anchorage", 61.2181, -149.9003, "America/Anchorage")
res, s = app.t_search_catalog(a, cat, query="GOES 16", limit=3); n = res["results"][0]["norad"]
r2, s2 = app.t_next_passes(a, cat, n, days=10); print("GOES", s2, "|", r2["note"])
h = C("Helsinki", 60.17, 24.94, "Europe/Helsinki", "2026-12-07T22:00:00+00:00")
r1, _ = app.t_next_passes(h, cat, 25544, days=10, start="2026-12-08T03:00")
r2, _ = app.t_next_passes(h, cat, 25544, days=10, visible_only=True, start="2026-12-08T03:00")
want = r1["passes"][0]["aos_local"]
r3, s3 = app.t_show_pass(h, cat, 25544, rises_local=want); print("DRAW", want, "->", r3["drawn_pass"]["rises_local"])
r4, s4 = app.t_show_pass(h, cat, 25544, rises_local=want[-5:]); print("DRAW HHMM", want[-5:], "->", r4["drawn_pass"]["rises_local"])
k = C("Reykjavik", 64.1466, -21.9426, "Atlantic/Reykjavik", "2026-12-07T18:00:00+00:00")
res, s = app.t_brightest_now(k, cat, limit=5); print("BRIGHT", s, [(t["name"], t["estimated_magnitude"]) for t in res["brightest"]])
print("LEMUR m1000", app.M1000.get(56970))
