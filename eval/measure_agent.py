"""Measures how close the agent's pass times are to Skyfield, with and without tools.

For each (satellite, city) pair the agent is asked for the next pass reaching 10 degrees.
Ground truth: Skyfield find_events on the same CelesTrak elements. The baseline is the same
model and system prompt with no tools. Writes eval/results.json.
Run from backend/:  OVERHEAD_OFFLINE=1 RELAY_TOKEN=... python ../eval/measure_agent.py
"""
import json, os, re, statistics, sys, time
from datetime import datetime, timezone
sys.path.insert(0, os.getcwd())
import app

SATS = [25544, 48274, 20580]          # ISS, CSS (Tianhe), Hubble
CITIES = [("Helsinki", 60.1699, 24.9384, "Europe/Helsinki"), ("Tokyo", 35.6895, 139.6917, "Asia/Tokyo"),
          ("New York", 40.7143, -74.006, "America/New_York"), ("Sydney", -33.8678, 151.2073, "Australia/Sydney")]
NOW = datetime(2026, 12, 4, 9, 0, tzinfo=timezone.utc)
SUFFIX = " Reply normally, then end with one extra line exactly like: RISE_UTC: 2026-01-01T00:00:00Z"
ISO = re.compile(r"RISE_UTC:\s*(\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d)?Z?)")

def parse(text):
    m = ISO.search(text or "")
    if not m: return None
    s = m.group(1).rstrip("Z")
    if len(s) == 16: s += ":00"
    return datetime.fromisoformat(s).replace(tzinfo=timezone.utc)

cat = app.catalog()
rows = []
for norad in SATS:
    name = cat.rows[cat.by_norad[norad]]["OBJECT_NAME"]
    for city, lat, lon, tz in CITIES:
        obs = {"name": city, "lat": lat, "lon": lon, "tz": tz}
        truth_ctx = app.Ctx(obs, NOW, None)
        ps = app._passes(truth_ctx, cat, cat.by_norad[norad], truth_ctx.t, 3, 10, 1)
        if not ps: continue
        truth = ps[0]["aos"].utc_datetime()
        q = "When does the next pass of " + name + " over " + city + " that reaches at least 10 degrees elevation begin (rise above the horizon)?" + SUFFIX
        row = {"norad": norad, "name": name, "city": city, "truth_utc": truth.isoformat()}
        for mode in ("tools", "no_tools"):
            ctx = app.Ctx(obs, NOW, None)
            t0 = time.time()
            try: ans = app.run_agent(q, ctx, [], use_tools=(mode == "tools"))
            except Exception as e: ans = "ERROR " + str(e)
            got = parse(ans)
            row[mode] = {"answer": ans, "rise_utc": got.isoformat() if got else None,
                         "error_s": abs((got - truth).total_seconds()) if got else None,
                         "tools_used": [s["tool"] for s in ctx.steps], "s": round(time.time() - t0, 1)}
        rows.append(row)
        print(name, city, "truth", truth.strftime("%H:%M:%S"), "| tools", row["tools"]["error_s"], "| no tools", row["no_tools"]["error_s"], flush=True)

def summary(mode):
    errs = [r[mode]["error_s"] for r in rows if r[mode]["error_s"] is not None]
    return {"answered": len(errs), "asked": len(rows), "median_error_s": statistics.median(errs) if errs else None,
            "max_error_s": max(errs) if errs else None}

out = {"model": app.MODEL, "catalog": cat.fetched, "asked_at_sim_time": NOW.isoformat(),
       "tools": summary("tools"), "no_tools": summary("no_tools"), "rows": rows}
json.dump(out, open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "results.json"), "w"), indent=1)
print(json.dumps({k: out[k] for k in ("model", "catalog", "tools", "no_tools")}, indent=1))
