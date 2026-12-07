import json, os
os.environ["OVERHEAD_OFFLINE"] = "1"
import app
cat = app.catalog()
def C(name, lat, lon, tz, iso):
    return app.Ctx({"name": name, "lat": lat, "lon": lon, "tz": tz}, app.datetime.fromisoformat(iso), None)
m = C("Melbourne", -37.81, 144.96, "Australia/Melbourne", "2026-12-07T02:00:00+00:00"); m.question = "starlink train tonight Melbourne"
r, s = app.t_next_passes(m, cat, 25544, days=3, start="2026-12-07T17:00"); print("TONIGHT", s, r.get("tonight_note"), [(p["aos_local"], p["tonight"], p["part_of_day"]) for p in r["passes"]])
b = C("Bangalore", 12.97, 77.59, "Asia/Kolkata", "2026-12-07T02:00:00+00:00"); b.question = "iss pas over bangalore tmrw morning"
r, s = app.t_next_passes(b, cat, 25544, days=10, visible_only=True, start="2026-12-08T04:00"); print("MORNING", s, json.dumps(r.get("passes_not_visible_next_24h")), r.get("not_visible_note"))
