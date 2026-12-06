"""Lists high naked-eye ISS passes over a set of cities in the next 10 days (to pick a demo pass)."""
import app, json
from datetime import datetime, timezone
cat = app.catalog()
cities = [("Helsinki",60.17,24.94,"Europe/Helsinki"),("Lisbon",38.72,-9.14,"Europe/Lisbon"),("Madrid",40.42,-3.70,"Europe/Madrid"),("Paris",48.86,2.35,"Europe/Paris"),("London",51.51,-0.13,"Europe/London"),("Berlin",52.52,13.40,"Europe/Berlin"),("Rome",41.90,12.50,"Europe/Rome"),("Athens",37.98,23.73,"Europe/Athens"),("New York",40.71,-74.01,"America/New_York"),("San Jose",37.34,-121.89,"America/Los_Angeles"),("Seattle",47.61,-122.33,"America/Los_Angeles"),("Toronto",43.65,-79.38,"America/Toronto"),("Chicago",41.88,-87.63,"America/Chicago"),("Austin",30.27,-97.74,"America/Chicago"),("Denver",39.74,-104.99,"America/Denver"),("Tokyo",35.68,139.69,"Asia/Tokyo"),("Singapore",1.35,103.82,"Asia/Singapore"),("Sydney",-33.87,151.21,"Australia/Sydney"),("Istanbul",41.01,28.98,"Europe/Istanbul"),("Zurich",47.37,8.54,"Europe/Zurich")]
now = datetime(2026,12,6,19,0,tzinfo=timezone.utc)
out = []
for n, la, lo, tz in cities:
    c = app.Ctx({"name": n, "lat": la, "lon": lo, "tz": tz}, now, None)
    res, s = app.t_next_passes(c, cat, 25544, days=10, min_max_elevation_deg=50, visible_only=True, limit=10)
    for p in res.get("passes", []):
        out.append((p.get("estimated_magnitude_at_peak", 9), n, p["tca_local"], p["max_elevation_deg"], p["rises_in"], p["sets_in"]))
out.sort()
for o in out[:25]: print(o)
