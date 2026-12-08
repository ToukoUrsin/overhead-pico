"""Overhead backend: satellite agent with real orbital tools.

The agent (an LLM behind an OpenAI-compatible endpoint) answers questions about the sky over an
observer. Every number it states comes from a tool: CelesTrak GP elements propagated with SGP4,
passes found with Skyfield, places geocoded with Open-Meteo. Tool calls that change the view
come back as actions the PICO app applies to the globe and the room.
"""
import json, math, os, re, threading, time
import inspect
import unicodedata
from collections import defaultdict, deque
from datetime import datetime, timedelta, timezone
from zoneinfo import ZoneInfo

import httpx
from concurrent.futures import ThreadPoolExecutor, FIRST_COMPLETED, wait as futures_wait
import numpy as np
from fastapi import FastAPI, HTTPException, Request
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse, PlainTextResponse
from openai import OpenAI
from pydantic import BaseModel, Field
from sgp4 import omm
from sgp4.api import Satrec, SatrecArray
from skyfield.api import EarthSatellite, load, wgs84

HERE = os.path.dirname(os.path.abspath(__file__))
CELESTRAK = "https://celestrak.org/NORAD/elements/gp.php?GROUP=active&FORMAT=json"
UA = {"User-Agent": "overhead-demo/1.0 (hackathon project)"}
MODEL = os.environ.get("AGENT_MODEL", "gpt-6-luna")
RELAY = os.environ.get("RELAY_BASE_URL", "https://hk-llm-relay.fly.dev/v1")
CELESTRAK_ONE = "https://celestrak.org/NORAD/elements/gp.php?CATNR=%d&FORMAT=json"
TTL_S = 2 * 3600  # CelesTrak updates GP data about every 2 hours

ts = load.timescale()
eph = load(os.path.join(HERE, "de421.bsp")) if os.path.exists(os.path.join(HERE, "de421.bsp")) else load("de421.bsp")
EARTH, SUN = eph["earth"], eph["sun"]


def group_of(name: str) -> str:
    u = name.upper()
    if u.startswith(("ISS (ZARYA)", "CSS (TIANHE)", "ISS ")) or "TIANGONG" in u: return "station"
    if u.startswith("STARLINK"): return "starlink"
    if u.startswith("ONEWEB"): return "oneweb"
    if u.startswith("KUIPER"): return "kuiper"
    if re.match(r"^(NAVSTAR|GPS )", u) or ("GPS" in u and "BIIR" in u): return "gps"
    if u.startswith(("COSMOS 2", "GLONASS")) and "GLONASS" in u: return "gnss"
    if u.startswith(("GSAT0", "GALILEO", "BEIDOU", "QZS", "IRNSS")): return "gnss"
    if u.startswith("IRIDIUM"): return "iridium"
    return "other"


ALIASES = {
    "iss": "ISS (ZARYA)", "international space station": "ISS (ZARYA)", "zarya": "ISS (ZARYA)",
    "css": "CSS (TIANHE)", "tiangong": "CSS (TIANHE)", "tianhe": "CSS (TIANHE)",
    "chinese space station": "CSS (TIANHE)", "china space station": "CSS (TIANHE)",
    "hubble": "HST", "hst": "HST",
    "space station": "ISS (ZARYA)", "the space station": "ISS (ZARYA)",
}


# Common words for constellations that the group field lumps together (all GNSS) -> name prefixes.
PREFIXES = {"gps": ("NAVSTAR", "GPS "), "navstar": ("NAVSTAR",), "galileo": ("GSAT0", "GALILEO"), "beidou": ("BEIDOU",),
            "glonass": ("COSMOS 2",), "qzss": ("QZS",), "starlink": ("STARLINK",), "oneweb": ("ONEWEB",), "kuiper": ("KUIPER",),
            "iridium": ("IRIDIUM",)}


def jd_of(epoch: str) -> float:
    dt = datetime.fromisoformat(epoch).replace(tzinfo=timezone.utc)
    return dt.timestamp() / 86400.0 + 2440587.5


_one_down_until = 0.0  # single-satellite CelesTrak queries paused until then (after a failure)
TLE_MIRRORS = ("https://tle.ivanstanojevic.me/api/tle/%d", "https://db.satnogs.org/api/tle/?norad_cat_id=%d&format=json")


def _probe_celestrak():
    """At start-up, find out once (in the background) whether CelesTrak answers this host, so no question waits for it."""
    global _one_down_until
    try:
        httpx.get(CELESTRAK_ONE % 25544, headers=UA, timeout=3).raise_for_status()
    except Exception as e:
        _one_down_until = time.time() + 900
        print("celestrak probe failed:", e, flush=True)


threading.Thread(target=_probe_celestrak, daemon=True).start()


def _tle_mirror(norad, old):
    """Current two-line elements for one satellite from the public mirrors of CelesTrak / Space-Track data, as a GP row:
    all mirrors asked at once, the newest elements kept (the mirrors lag CelesTrak by different amounts)."""
    def one(url):
        try:
            r = httpx.get(url % norad, headers=UA, timeout=3, follow_redirects=True)
            r.raise_for_status()
            d = r.json()
            if isinstance(d, list): d = d[0] if d else {}
            l1, l2 = d.get("line1") or d.get("tle1"), d.get("line2") or d.get("tle2")
            if not l1 or not l2 or int(l1[2:7]) != int(norad): return None
            s = Satrec.twoline2rv(l1, l2)
            if s.error: return None
            ep = datetime(1949, 12, 31, tzinfo=timezone.utc) + timedelta(days=s.jdsatepoch + s.jdsatepochF - 2433281.5)
            return ep, s, url.split("/")[2]
        except Exception as e:
            print("tle mirror failed:", url % norad, e, flush=True)
            return None
    with ThreadPoolExecutor(len(TLE_MIRRORS)) as ex:
        got = [g for g in ex.map(one, TLE_MIRRORS) if g]
    if not got: return None, None
    ep, s, src = max(got, key=lambda g: g[0])
    if ep.timestamp() <= datetime.fromisoformat(old["EPOCH"]).replace(tzinfo=timezone.utc).timestamp(): return None, None  # not newer than ours
    row = dict(old)
    row.update({"EPOCH": ep.strftime("%Y-%m-%dT%H:%M:%S.%f"), "MEAN_MOTION": s.no_kozai * 1440 / (2 * math.pi),
                "ECCENTRICITY": s.ecco, "INCLINATION": math.degrees(s.inclo), "RA_OF_ASC_NODE": math.degrees(s.nodeo),
                "ARG_OF_PERICENTER": math.degrees(s.argpo), "MEAN_ANOMALY": math.degrees(s.mo), "BSTAR": s.bstar, "_source": src})
    return row, s


class Catalog:
    def __init__(self, rows, fetched: str, source: str, snapshot: bool = False):
        self.rows, self.fetched, self.source, self.snapshot = rows, fetched, source, snapshot
        self._fresh, self.refreshed = {}, 0
        self.refresh_log = deque(maxlen=12)  # (utc, norad, name, outcome, epoch, source) of the latest per-satellite refreshes
        self.refresh_tries = 0
        self.recs, self.groups = [], []
        for r in rows:
            s = Satrec()
            omm.initialize(s, r)
            self.recs.append(s)
            self.groups.append(group_of(r["OBJECT_NAME"]))
        self.by_norad = {int(r["NORAD_CAT_ID"]): i for i, r in enumerate(rows)}
        self.array = SatrecArray(self.recs)
        self.groups_np = np.array(self.groups)
        self._sky = {}

    def sat(self, i) -> EarthSatellite:
        if i not in self._sky:
            self._sky[i] = EarthSatellite.from_satrec(self.recs[i], ts)
        return self._sky[i]

    def fresh(self, i):
        """While the bundled snapshot is served, fetch this one satellite's current elements from CelesTrak before
        using it (a single-satellite query is a separate request from the full download); when CelesTrak does not answer this
        host, ask the public mirrors and keep the newest elements. Waits at most about 6 s."""
        global _one_down_until
        if not self.snapshot or os.environ.get("OVERHEAD_OFFLINE"): return
        norad = int(self.rows[i]["NORAD_CAT_ID"])
        if time.time() - self._fresh.get(norad, 0) < TTL_S: return
        self._fresh[norad] = time.time()
        row = None
        if time.time() >= _one_down_until:
            try:
                r = httpx.get(CELESTRAK_ONE % norad, headers=UA, timeout=3)
                r.raise_for_status()
                row = r.json()[0]
                s = Satrec(); omm.initialize(s, row)
                row["_source"] = "celestrak.org"
            except Exception as e:
                # CelesTrak does not answer from some hosts: use the mirrors for a while instead of waiting for it each time.
                _one_down_until = time.time() + 900
                print("celestrak single fetch failed:", norad, e, flush=True)
                row = None
        if row is not None and datetime.fromisoformat(row["EPOCH"]) <= datetime.fromisoformat(self.rows[i]["EPOCH"]): row = None
        if row is None:
            row, s = _tle_mirror(norad, self.rows[i])
        self.refresh_tries += 1
        now = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%MZ")
        if row is None:  # no source had newer elements than ours (or none answered): keep what we have
            self.refresh_log.append({"at": now, "norad": norad, "name": self.rows[i]["OBJECT_NAME"], "updated": False, "epoch": self.rows[i]["EPOCH"][:16]})
            return
        self.rows[i], self.recs[i] = row, s
        self._sky.pop(i, None)
        self.refreshed += 1
        self.refresh_log.append({"at": now, "norad": norad, "name": row["OBJECT_NAME"], "updated": True, "epoch": row["EPOCH"][:16], "source": row.get("_source", "")})

    def csv(self) -> str:
        out = ["# CelesTrak GP data, GROUP=active, fetched " + self.fetched + " from " + self.source]
        for r, g in zip(self.rows, self.groups):
            out.append("%d,%s,%.8f,%r,%r,%r,%r,%r,%r,%r,%s,%s" % (
                r["NORAD_CAT_ID"], r["OBJECT_NAME"].replace(",", " "), jd_of(r["EPOCH"]), r["MEAN_MOTION"],
                r["ECCENTRICITY"], r["INCLINATION"], r["RA_OF_ASC_NODE"], r["ARG_OF_PERICENTER"],
                r["MEAN_ANOMALY"], r["BSTAR"], g, r.get("OBJECT_ID", "")))
        return "\n".join(out) + "\n"


_cat: Catalog | None = None
_cat_at = 0.0
_cat_lock = threading.Lock()
_csv_cache: tuple[float, str] | None = None


_refreshing = False


def _snapshot() -> Catalog:
    snap = json.load(open(os.path.join(HERE, "data", "active.json")))
    fetched = open(os.path.join(HERE, "data", "active.fetched")).read().strip()
    return Catalog(snap, fetched + " (bundled snapshot)", CELESTRAK, snapshot=True)


def _download():
    r = httpx.get(CELESTRAK, headers=UA, timeout=40)
    r.raise_for_status()  # 403 = a repeat full download within CelesTrak's 2-hour cycle (e.g. after a restart)
    return r.json()


def _refresh_full():
    """Fetch the full catalogue in the background; requests keep using the current copy meanwhile."""
    global _cat, _cat_at, _csv_cache, _refreshing
    try:
        if os.environ.get("OVERHEAD_OFFLINE"): raise RuntimeError("offline mode")
        rows = _download()
        if len(rows) < 1000: raise ValueError("short catalogue")
        new = Catalog(rows, datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%MZ"), CELESTRAK)
        with _cat_lock:
            _cat, _cat_at, _csv_cache = new, time.time(), None
    except Exception as e:  # keep serving the last good copy, or the bundled snapshot
        print("celestrak fetch failed:", e, flush=True)
        with _cat_lock:
            _cat_at = time.time() - TTL_S + 3600  # try the full catalogue again in an hour (never hammer CelesTrak)
    finally:
        _refreshing = False


def catalog() -> Catalog:
    """Never waits on the network: a cold machine serves the bundled snapshot at once."""
    global _cat, _cat_at, _csv_cache, _refreshing
    with _cat_lock:
        if _cat is None:
            _cat, _cat_at, _csv_cache = _snapshot(), 0.0, None
        if time.time() - _cat_at >= TTL_S and not _refreshing:
            _refreshing = True
            threading.Thread(target=_refresh_full, daemon=True).start()
        return _cat


# ---------- geometry helpers ----------
COMPASS = ["N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"]
def compass(az): return COMPASS[int((az % 360) / 22.5 + 0.5) % 16]


def _sel_name(norad):
    """The selected satellite for the system prompt: NORAD id and name, so the agent need not search for it."""
    if not norad: return "none"
    i = catalog().by_norad.get(int(norad))
    return "%d (%s)" % (int(norad), catalog().rows[i]["OBJECT_NAME"]) if i is not None else str(norad)


class Ctx:
    """Per-request state: observer, simulated time, the actions and steps produced so far."""
    def __init__(self, obs, sim_time, selected):
        self.name = obs.get("name") or "Helsinki"
        self.lat = float(obs.get("lat", 60.1699)); self.lon = float(obs.get("lon", 24.9384))
        self.tz = obs.get("tz") or ("UTC" if obs.get("name") else "Europe/Helsinki")
        self.t = ts.from_datetime(sim_time)
        self.selected = selected
        self.actions, self.steps = [], []
        self.passes = {}
        self.client = "app"
        self.question = ""

    @property
    def topos(self): return wgs84.latlon(self.lat, self.lon)

    def local(self, t) -> str:
        try: z = ZoneInfo(self.tz)
        except Exception: z = timezone.utc
        # Same rounding as the drawn pass and the sky chart: whole seconds (utc_iso), then the clock minute.
        d = datetime.fromisoformat(t.utc_iso().replace("Z", "+00:00")).astimezone(z)
        today = datetime.fromisoformat(self.t.utc_iso().replace("Z", "+00:00")).astimezone(z).date()
        rel = {0: "today", 1: "tomorrow"}.get((d.date() - today).days, "")
        return d.strftime("%a %d %b ") + (rel + " " if rel else "") + d.strftime("%H:%M %Z")


def parse_time(ctx: Ctx, iso):
    return parse_local(ctx, iso) if iso else ctx.t


def parse_local(ctx: Ctx, s):
    """ISO time; without an offset it is read as the observer's local time ("tonight 18:00" -> 2026-12-05T18:00)."""
    try:
        d = datetime.fromisoformat(s.replace("Z", "+00:00"))
        if d.tzinfo is None:
            try: d = d.replace(tzinfo=ZoneInfo(ctx.tz))
            except Exception: d = d.replace(tzinfo=timezone.utc)
        return ts.from_datetime(d.astimezone(timezone.utc))
    except Exception:
        return ctx.t


def look_all(cat: Catalog, ctx: Ctx, t, with_range=False):
    """Coarse az/el of every object (vectorised SGP4 + GMST rotation); refined with Skyfield later."""
    jd = np.array([t.whole]); fr = np.array([t.ut1_fraction])
    e, r, _ = cat.array.sgp4(jd, fr)
    r = r[:, 0, :]; ok = e[:, 0] == 0
    g = t.gmst / 24 * 2 * math.pi
    c, s = math.cos(g), math.sin(g)
    x = c * r[:, 0] + s * r[:, 1]; y = -s * r[:, 0] + c * r[:, 1]; z = r[:, 2]
    la, lo = math.radians(ctx.lat), math.radians(ctx.lon)
    a, f = 6378.137, 1 / 298.257223563
    e2 = f * (2 - f); N = a / math.sqrt(1 - e2 * math.sin(la) ** 2)
    ox, oy, oz = N * math.cos(la) * math.cos(lo), N * math.cos(la) * math.sin(lo), N * (1 - e2) * math.sin(la)
    dx, dy, dz = x - ox, y - oy, z - oz
    east = -math.sin(lo) * dx + math.cos(lo) * dy
    north = -math.sin(la) * math.cos(lo) * dx - math.sin(la) * math.sin(lo) * dy + math.cos(la) * dz
    up = math.cos(la) * math.cos(lo) * dx + math.cos(la) * math.sin(lo) * dy + math.sin(la) * dz
    rng = np.sqrt(dx * dx + dy * dy + dz * dz)
    el = np.degrees(np.arcsin(np.clip(up / np.maximum(rng, 1e-9), -1, 1)))
    el[~ok] = -90
    return (el, rng) if with_range else el


# ---------- tools ----------
LOOSE_STOP = {"THE", "SPACE", "STATION", "SATELLITE", "SATELLITES", "MODULE", "CORE", "TELESCOPE", "OF"}


def _norm(s):
    return re.sub(r"[^A-Z0-9]", "", s.upper())


def _fold(s):
    """Upper-case letters and digits only, accents dropped: "São Paulo" == "Sao Paulo", "Tromsø" == "Tromso"."""
    s = unicodedata.normalize("NFKD", (s or "").replace("ø", "o").replace("Ø", "O").replace("ß", "ss").replace("æ", "ae").replace("Æ", "AE"))
    return _norm(s.encode("ascii", "ignore").decode())

def _name_hit(q, name):
    """q inside name, ignoring spaces and dashes ("GOES-16" finds "GOES 16"); a query ending in a digit must not run
    on into more digits ("STARLINK-1130" is not "STARLINK-11300")."""
    qn, nn = _norm(q), _norm(name)
    if not qn: return True
    p = nn.find(qn)
    while p >= 0:
        end = p + len(qn)
        if not (qn[-1].isdigit() and end < len(nn) and nn[end].isdigit()): return True
        p = nn.find(qn, p + 1)
    return False

def t_search_catalog(ctx, cat, query: str = "", group: str = "", limit: int = 8):
    limit = max(1, min(int(limit or 8), 60))
    q = (query or "").strip()
    idx, pref, res_note = [], None, None
    if q.isdigit() and int(q) in cat.by_norad:
        idx = [cat.by_norad[int(q)]]
    elif re.search(r"\b(geostationary|geosynchronous|geo sats?|geo satellites?)\b", q.lower()) and not re.sub(r"\b(geostationary|geosynchronous|geo|sats?|satellites?|a|the|any|tv|dish)\b|[^a-z]", "", q.lower()):
        # Geostationary: one turn per sidereal day, near-circular, hanging still over the equator.
        geo = [k for k, row in enumerate(cat.rows) if 0.98 < float(row["MEAN_MOTION"]) < 1.02 and float(row.get("ECCENTRICITY") or 0) < 0.01
               and float(row["INCLINATION"]) < 3.0]
        el = look_all(cat, ctx, ctx.t)
        idx = sorted((k for k in geo if el[k] > 0), key=lambda k: -el[k])
        res_note = ("Geostationary satellites stay fixed in the sky, on an arc over the equator. These %d are above the horizon for %s, highest first; "
                    "call get_state on the one you pick to give its exact elevation and compass direction. They are far too faint to see by eye (about 36,000 km away); "
                    "say so." % (len(idx), ctx.name))
    elif re.search(r"\b(train|newest|latest|just launched)\b", q.lower()) and "starlink" in q.lower():
        # A "Starlink train" is the newest launch batch, still strung out in a line while it climbs.
        sl = [i for i, row in enumerate(cat.rows) if row["OBJECT_NAME"].upper().startswith("STARLINK") and row.get("OBJECT_ID")]
        newest = max((cat.rows[i]["OBJECT_ID"][:8] for i in sl), default="")
        idx = [i for i in sl if cat.rows[i]["OBJECT_ID"].startswith(newest)]
        pref = "STARLINK"
        res_note = ("These are the Starlink satellites of the newest launch in the catalogue (international designator %s). "
                    "A train is only bright and in a line for about a week after launch; check passes for one of them and "
                    "say it is the newest batch." % newest)
    else:
        target = ALIASES.get(q.lower())
        pref = PREFIXES.get(q.lower()) or PREFIXES.get(q.lower().rstrip("s"))
        ql = (target or q).upper()
        for i, row in enumerate(cat.rows):
            n = row["OBJECT_NAME"].upper()
            if group and cat.groups[i] != group: continue
            if pref:
                if n.startswith(pref) and (q.lower() != "glonass" or cat.groups[i] == "gnss"): idx.append(i)
            elif not ql or (n == ql if target else _name_hit(ql, n)): idx.append(i)
        if idx and not target and not pref and q:
            exact = [i for i in idx if _norm(cat.rows[i]["OBJECT_NAME"]) == _norm(q)]
            if exact: idx = exact
            else: res_note = "No satellite is named exactly '%s'; these names contain it. Say so if you answer for one of them." % q
        if not idx and q:  # loose match: every distinctive word of the query, or a known alias inside it
            toks = re.findall(r"[A-Z0-9.-]+", q.upper())
            slot = next((float(t[:-1]) * (-1 if t.endswith("W") else 1) for t in toks if re.fullmatch(r"\d+(?:\.\d+)?[EW]", t)), None)
            words = [w.strip(".") for w in toks if w not in LOOSE_STOP and not re.fullmatch(r"\d+(?:\.\d+)?[EW]?", w) and w.strip(".")]
            alias = next((ALIASES[w.lower()] for w in words if w.lower() in ALIASES), None)
            for i, row in enumerate(cat.rows):
                if group and cat.groups[i] != group: continue
                n = row["OBJECT_NAME"].upper()
                if (alias and n == alias.upper()) or (words and all(_name_hit(w, n) for w in words)): idx.append(i)
            if idx: res_note = "No satellite is named '%s'; these names contain its words. Say so if you answer for one of them." % q
            if idx and slot is not None:  # "Astra 19.2E": the one parked nearest that orbital slot first
                lon_of = lambda k: float(wgs84.subpoint_of(cat.sat(k).at(ctx.t)).longitude.degrees)
                gap = lambda k: abs((lon_of(k) - slot + 180) % 360 - 180)
                idx = sorted(idx, key=gap)
                res_note = ("Sorted by distance from the orbital slot %.1f°%s; the first sits %.1f° from it. Call get_state on it for the dish elevation and compass direction."
                            % (abs(slot), "W" if slot < 0 else "E", gap(idx[0])))
    total = len(idx)
    out = []
    for i in idx[:limit]:
        row = cat.rows[i]
        out.append({"norad": int(row["NORAD_CAT_ID"]), "name": row["OBJECT_NAME"], "group": cat.groups[i],
                    "intl_des": row.get("OBJECT_ID", ""), "elements_age_h": round((ctx.t.tt - 69.184 / 86400 - jd_of(row["EPOCH"])) * 24, 1)})
    all_norads = [int(cat.rows[i]["NORAD_CAT_ID"]) for i in idx[:400]]
    res = {"total_matches": total, "results": out, "norads_first_400": all_norads if (group or pref) else None}
    if res_note: res["match_note"] = res_note
    if total > len(out):
        res["note"] = ("%d satellites match; only the first %d are listed. Any pass or position you then give is for the satellite you picked, "
                       "not for the whole group: name it in your answer." % (total, len(out)))
    return res, \
        str(total) + " match" + ("" if total == 1 else "es") + (": " + ", ".join(o["name"] for o in out[:3]) if out else "")


def t_get_state(ctx, cat, norad: int, time: str = "", offset_minutes: float = 0):
    i = cat.by_norad.get(int(norad))
    if i is None: return {"error": "unknown NORAD id"}, "unknown NORAD id"
    cat.fresh(i)
    t = at_time(ctx, time, offset_minutes)
    sat = cat.sat(i)
    geo = sat.at(t)
    sub = wgs84.subpoint_of(geo)
    h = wgs84.height_of(geo).km
    v = float(np.linalg.norm(geo.velocity.km_per_s))
    alt, az, dist = (sat - ctx.topos).at(t).altaz()
    sunlit = bool(geo.is_sunlit(eph))
    row = cat.rows[i]
    res = {"norad": int(norad), "name": row["OBJECT_NAME"], "time_utc": t.utc_iso(), "time_local": ctx.local(t),
           "lat_deg": round(sub.latitude.degrees, 2), "lon_deg": round(sub.longitude.degrees, 2),
           "altitude_km": round(h, 1), "speed_km_s": round(v, 3), "sunlit": sunlit,
           "from_observer": {"elevation_deg": round(alt.degrees, 1), "azimuth_deg": round(az.degrees, 1),
                             "direction": compass(az.degrees), "range_km": round(dist.km, 0)},
           "period_min": round(1440 / float(row["MEAN_MOTION"]), 1), "inclination_deg": float(row["INCLINATION"])}
    age_d = t.tt - 69.184 / 86400 - jd_of(row["EPOCH"])
    if abs(age_d) > 30:
        res["warning"] = ("This time is %.0f days %s the epoch of the orbit elements (%s). SGP4 is only reliable within days to a few weeks of the epoch, "
                          "so this position is not trustworthy; say so." % (abs(age_d), "after" if age_d > 0 else "before", row["EPOCH"][:10]))
    if 0.95 < float(row["MEAN_MOTION"]) < 1.05 and float(row.get("ECCENTRICITY") or 0) < 0.05:
        res["geostationary"] = True
        res["note"] = (("%s is geostationary and always below the horizon from %s (%.1f° below it): it cannot be seen or received from here. "
                        "Say that; do not give a dish direction or a negative elevation to point at." % (row["OBJECT_NAME"], ctx.name, -alt.degrees))
                       if alt.degrees <= 0 else
                       ("%s is geostationary: it stays at %.1f° elevation toward the %s (azimuth %.0f°) from %s, about %d km away, far too faint to see by eye."
                        % (row["OBJECT_NAME"], alt.degrees, compass(az.degrees), az.degrees, ctx.name, dist.km)))
    if alt.degrees > 0:
        # Whether the eye can pick it out at this moment, with the same brightness model and eye limit as the passes.
        sun_alt = (EARTH + ctx.topos).at(t).observe(SUN).apparent().altaz()[0].degrees
        lim = eye_limit(sun_alt)
        vis = {"sun_elevation_deg": round(sun_alt, 1), "eye_limit_magnitude": lim}
        m = None
        if sunlit:
            m = magnitude(row["NORAD_CAT_ID"], geo.position.km, ctx.topos.at(t).position.km, EARTH.at(t).observe(SUN).position.km) + extinction(alt.degrees)
            vis["estimated_magnitude"] = round(m, 1)
        vis["visible_by_eye_at_this_moment"] = bool(sunlit and lim is not None and m is not None and m <= lim and alt.degrees >= VIS_MIN_EL)
        if vis["visible_by_eye_at_this_moment"] and dark_sky_note(m): vis["dark_sky_needed"] = dark_sky_note(m)
        vis["why"] = ("sunlit against a dark enough sky and bright enough" if vis["visible_by_eye_at_this_moment"] else
                      "the sky is too bright" if lim is None else "in Earth's shadow" if not sunlit else
                      "too low (under %g°)" % VIS_MIN_EL if alt.degrees < VIS_MIN_EL else "too faint for this sky")
        res["visibility_now"] = vis
    ctx.actions.append({"type": "select", "norad": int(norad)})
    return res, row["OBJECT_NAME"] + ": " + str(round(h)) + " km up, el " + str(round(alt.degrees)) + "° from " + ctx.name


_pass_cache = {}


def _all_passes(ctx, cat, i, t0, days):
    """Every pass above the horizon in [t0, t0 + days], cached per satellite elements, observer and minute."""
    sat = cat.sat(i)
    key = (int(cat.rows[i]["NORAD_CAT_ID"]), cat.rows[i]["EPOCH"], round(ctx.lat, 3), round(ctx.lon, 3), round(t0.tt * 1440), round(days, 2))
    if key in _pass_cache: return _pass_cache[key]
    t1 = ts.tt_jd(t0.tt + days)
    times, events = sat.find_events(ctx.topos, t0, t1, altitude_degrees=0.0)
    out, cur = [], {}
    topo = sat - ctx.topos
    for t, ev in zip(times, events):
        if ev == 0: cur = {"aos": t}
        elif ev == 1 and "aos" in cur: cur["tca"] = t
        elif ev == 2 and "tca" in cur:
            cur["los"] = t
            el_max = topo.at(cur["tca"]).altaz()[0].degrees
            out.append(dict(cur, max_el=float(el_max)))
            cur = {}
    if len(_pass_cache) > 500: _pass_cache.clear()
    _pass_cache[key] = out
    return out


def _load_m1000():
    """Standard magnitude (1000 km, 90 deg phase) per NORAD id: the same table the headset app ships (eval/make_magnitudes.py)."""
    out = {}
    try:
        with open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "data", "mag.csv")) as f:
            next(f)
            for line in f:
                a = line.split(",")
                if len(a) >= 2: out[int(a[0])] = float(a[1])
    except OSError:
        pass
    return out


M1000 = _load_m1000()


def magnitude(norad, sat_km, obs_km, sun_km):
    """Apparent magnitude of a diffuse sphere: m1000 + 5 log10(range/1000) - 2.5 log10(F(phase)), as on the headset."""
    so = obs_km - sat_km; ss = sun_km - sat_km
    rng = float(np.linalg.norm(so))
    cosa = float(np.dot(so, ss) / (rng * np.linalg.norm(ss)))
    a = math.acos(max(-1.0, min(1.0, cosa)))
    f = max(1e-4, (math.pi - a) * math.cos(a) + math.sin(a))
    return M1000.get(int(norad), 8.0) + 5 * math.log10(rng / 1000) - 2.5 * math.log10(f)


EXT_K = 0.25  # V-band extinction, magnitudes per airmass (typical clear site)


def extinction(alt_deg):
    """Magnitudes the atmosphere takes away at this elevation, relative to the zenith (Kasten-Young airmass)."""
    h = max(float(alt_deg), 0.5)
    x = 1.0 / (math.sin(math.radians(h)) + 0.50572 * (h + 6.07995) ** -1.6364)
    return EXT_K * (x - 1.0)


VIS_MIN_EL = 5.0  # below this, trees, buildings and haze hide a satellite in practice


DARK_SKY_MAG = 3.5  # fainter than this (up to the eye's 5.5 limit): visible only from a dark site, lost in city or suburban light


def dark_sky_note(m):
    """The caveat for a faint naked-eye object, or None when it is bright enough to see from a town."""
    if m is None or m <= DARK_SKY_MAG: return None
    return "faint (about magnitude %.1f): needs a dark sky away from city lights; from a city or bright suburb it will likely not be seen" % m


def eye_limit(sun_alt):
    """Faintest magnitude the naked eye picks out: 5.5 in a dark sky, 4.0 in nautical twilight, none before."""
    return 5.5 if sun_alt < -12 else 4.0 if sun_alt < -6 else None


def _detail(ctx, cat, i, p):
    if "visible" in p: return p
    sat = cat.sat(i); topo = sat - ctx.topos
    az = lambda tt: topo.at(tt).altaz()[1].degrees
    t = p["tca"]
    rng = float(topo.at(t).altaz()[2].km)
    # Sample the whole pass, not only its peak: a satellite can be sunlit while it climbs and enter Earth's shadow
    # before the top (or the reverse). Visible = at some moment above 10° (or near its peak, for a lower pass) it is
    # sunlit in a dark enough sky and its estimated magnitude beats what the eye sees in that sky.
    n = 25
    tt = ts.tt_jd(np.linspace(p["aos"].tt, p["los"].tt, n))
    alt = topo.at(tt).altaz()[0].degrees
    geo = sat.at(tt)
    lit = geo.is_sunlit(eph)
    sun_alt = (EARTH + ctx.topos).at(tt).observe(SUN).apparent().altaz()[0].degrees
    satp, obsp, sunp = geo.position.km, ctx.topos.at(tt).position.km, EARTH.at(tt).observe(SUN).position.km
    floor = max(VIS_MIN_EL, min(10.0, p["max_el"] - 2))
    nid = cat.rows[i]["NORAD_CAT_ID"]
    vis, dim = [], []
    up_lit = up_lit_dark = False
    for k in range(n):
        lim = eye_limit(sun_alt[k])
        if alt[k] < floor or not lit[k]: continue
        up_lit = True
        if lim is None: continue
        up_lit_dark = True
        m = magnitude(nid, satp[:, k], obsp[:, k], sunp[:, k]) + extinction(alt[k])
        (vis if m <= lim else dim).append((m, k))
    bright = bool(vis)
    best = min(vis) if vis else (min(dim) if dim else None)
    mag = best[0] if best else None
    kt = int(np.argmin(np.abs(tt.tt - p["tca"].tt)))
    p["shadow_at_peak"] = not bool(lit[kt])
    # When it crosses the edge of Earth's shadow while above the horizon: it appears (comes out) or vanishes (goes in) then.
    p["shadow_events"] = [("comes out of Earth's shadow" if lit[k] else "enters Earth's shadow", tt[k]) for k in range(1, n)
                          if alt[k] >= 0 and alt[k - 1] >= 0 and bool(lit[k]) != bool(lit[k - 1])]
    if best: p.update(mag_at=tt[best[1]], mag_el=float(alt[best[1]]))
    p.update(aos_az=float(az(p["aos"])), los_az=float(az(p["los"])), peak_range_km=rng, peak_mag=mag,
             visible=bright, too_far=bool(dim) and not bright)
    if not vis:
        low_only = any(lit[k] and alt[k] < floor and eye_limit(sun_alt[k]) is not None for k in range(n))
        p["why_not"] = ("too faint to see by eye" if dim else "the sky is too bright then (daylight or twilight)" if up_lit
                        else "it is sunlit in a dark sky only while below %g°, too low to see in practice" % floor if low_only
                        else "it is in Earth's shadow for the whole pass" if not any(lit[k] and alt[k] >= 0 for k in range(n))
                        else "it stays below %g°, too low to see by eye" % floor if float(alt.max()) < floor
                        else "the sky is too bright then (daylight or twilight)")
    if vis:
        ks = sorted(k for _, k in vis)
        p.update(vis_from=tt[ks[0]], vis_to=tt[ks[-1]], vis_max_el=float(max(alt[k] for k in ks)))
    return p


def _passes(ctx, cat, i, t0, days, min_max_el, limit, visible_only=False):
    out = []
    for p in _all_passes(ctx, cat, i, t0, days):
        if p["max_el"] < min_max_el: continue
        _detail(ctx, cat, i, p)
        if visible_only and not p["visible"]: continue
        out.append(p)
        if len(out) >= limit: break
    return out


def _track(ctx, cat, i, p, n=24):
    topo = cat.sat(i) - ctx.topos
    tt = ts.tt_jd(np.linspace(p["aos"].tt, p["los"].tt, n))
    alt, az, _ = topo.at(tt).altaz()
    return [[round(float(z), 1), round(float(e), 1)] for z, e in zip(az.degrees, alt.degrees)]


def t_next_passes(ctx, cat, norad: int, days: float = 2, min_max_elevation_deg: float = 10, limit: int = 5, visible_only: bool = False, start: str = "", look_back: bool = False):
    i = cat.by_norad.get(int(norad))
    if i is None: return {"error": "unknown NORAD id"}, "unknown NORAD id"
    cat.fresh(i)
    row0 = cat.rows[i]
    if 0.95 < float(row0["MEAN_MOTION"]) < 1.05 and float(row0.get("ECCENTRICITY") or 0) < 0.05:
        # Geostationary (or geosynchronous): it never rises or sets, it hangs at one spot in the sky. A pass search is meaningless.
        st, _ = t_get_state(ctx, cat, norad)
        fo = st["from_observer"]
        up = fo["elevation_deg"] > 0
        return {"norad": int(norad), "name": row0["OBJECT_NAME"], "observer": ctx.name, "geostationary": True, "passes": [],
                "elevation_deg": fo["elevation_deg"], "direction": fo["direction"], "azimuth_deg": fo["azimuth_deg"], "range_km": fo["range_km"],
                "note": ("%s is geostationary: it has no passes; it stays fixed in the sky. From %s it is %s, at %.1f° elevation toward the %s (azimuth %.0f°), "
                         "about %d km away, far too faint to see by eye. Answer with that." % (row0["OBJECT_NAME"], ctx.name,
                         "always above the horizon" if up else "always below the horizon, so it cannot be seen or reached from here",
                         fo["elevation_deg"], fo["direction"], fo["azimuth_deg"], fo["range_km"]))}, \
            row0["OBJECT_NAME"] + " is geostationary: el %.0f° %s" % (fo["elevation_deg"], fo["direction"])
    days = max(0.1, min(float(days or 2), 10)); limit = max(1, min(int(limit or 5), 10))
    thr = 10.0 if min_max_elevation_deg is None else max(0.0, float(min_max_elevation_deg))
    overhead_ask = bool(re.search(r"right over|directly over|straight up|overhead|over my head", ctx.question or "", re.I)) and not look_back \
        and not _asked_window(ctx) and not TONIGHT_Q.search(ctx.question or "")
    first_call = int(norad) not in ctx.__dict__.setdefault("np_called", set())
    ctx.__dict__["np_called"].add(int(norad))
    if overhead_ask:  # "right over me": the highest pass of the next 10 days, and when the user wants to see it, the highest visible one
        days, limit = 10.0, max(limit, 10)
        if first_call and not visible_only and SEE_Q.search(ctx.question or ""): visible_only = True
    t0 = parse_local(ctx, start) if start else ctx.t
    if t0.tt < ctx.t.tt: t0 = ctx.t
    win = None if look_back else _asked_window(ctx)
    if win and (t0.tt > win[0] + 1 / 1440 or t0.tt + days < win[1]):
        # A named day ("Christmas Eve", "on 20 Dec", "this weekend"): search from its start, whatever start the model gave,
        # so the passes in it are always found (a 10-day search from today never reaches Christmas Eve).
        t0 = ts.tt_jd(max(win[0], ctx.t.tt))
    if look_back:  # "when did it last pass": passes that rose in the window before now, most recent first
        t0 = ctx.t - days
        ps = [p for p in _passes(ctx, cat, i, t0, days, thr, 60, bool(visible_only)) if p["aos"].tt < ctx.t.tt][-limit:][::-1]
    else:
        ps = _passes(ctx, cat, i, t0, days, thr, 60 if overhead_ask else limit, bool(visible_only))
    overhead_q = bool(re.search(r"right over|directly over|straight up|overhead|over my head", ctx.question or "", re.I)) and len(ps) > 1
    if overhead_q:  # the user wants the pass closest to the zenith: put it first (of every pass in the window), then the rest in time order
        top = max(range(len(ps)), key=lambda k: ps[k]["max_el"])
        ps = ([ps[top]] + ps[:top] + ps[top + 1:])[:limit]
    ctx.passes[int(norad)] = ps
    _remember(ctx, norad, ps)
    res = [{"aos_utc": p["aos"].utc_iso(), "aos_local": ctx.local(p["aos"]), "tca_local": ctx.local(p["tca"]),
            "los_local": ctx.local(p["los"]), "max_elevation_deg": round(p["max_el"], 1),
            "rises_in": compass(p["aos_az"]), "sets_in": compass(p["los_az"]),
            "duration_min": round((p["los"].tt - p["aos"].tt) * 1440, 1),
            "naked_eye_visible": p["visible"], "range_at_peak_km": round(p["peak_range_km"]),
            **({"estimated_magnitude_at_brightest": round(p["peak_mag"], 1) + 0.0, "brightest_at_local": ctx.local(p["mag_at"]),
                "elevation_at_brightest_deg": round(p["mag_el"], 1)} if p.get("peak_mag") is not None and p.get("mag_at") is not None else {}),
            **({"shadow_note": "; ".join("%s at %s" % (w, ctx.local(t)[-9:].strip()) for w, t in p.get("shadow_events", []))} if p.get("shadow_events") and p["visible"] else {}),
            **({"orbit_data_age_days": round(p["tca"].tt - 69.184 / 86400 - jd_of(row0["EPOCH"]), 1)} if p["tca"].tt - 69.184 / 86400 - jd_of(row0["EPOCH"]) > 3 else {}),
            **({"low_pass": "never above 10° while visible: needs a clear, flat horizon"} if p["visible"] and p.get("vis_max_el", 90) < 10 else {}),
            **({"visible_from_local": ctx.local(p["vis_from"]), "visible_until_local": ctx.local(p["vis_to"]),
                "visible_highest_elevation_deg": round(p["vis_max_el"], 1)} if p.get("vis_from") is not None else {}),
            **({"too_faint_to_see": True} if p["too_far"] else {}),
            **({"dark_sky_needed": dark_sky_note(p["peak_mag"])} if p["visible"] and dark_sky_note(p.get("peak_mag")) else {}),
            **({"not_visible_because": p["why_not"]} if p.get("why_not") else {}),
            "starts_in_min": round((p["aos"].tt - ctx.t.tt) * 1440), "part_of_day": _part_of_day(ctx, p["aos"])} for p in ps]
    if re.search(r"\b(tonight|tonite|this evening)\b", ctx.question or "", re.I):
        lo, hi = _tonight(ctx, t0)
        for r, p in zip(res, ps): r["tonight"] = bool(lo <= p["aos"].tt <= hi)
        n_t = sum(r["tonight"] for r in res)
        tonight_note = ("%d of these passes fall tonight (17:00 to 06:00 local). Any pass with tonight=false is not tonight: never call it tonight; "
                        "if none is tonight, say there is none tonight first, then give the next one with its day and time." % n_t)
    else:
        tonight_note = None
    window_note = None
    if win:
        wlo, whi, wlab = win
        for r, p in zip(res, ps): r["in_asked_window"] = bool(wlo <= p["aos"].tt <= whi)
        k_in = sum(r["in_asked_window"] for r in res)
        window_note = ("The user asked about %s: %s to %s. %d of the passes listed fall in it (in_asked_window=true). If none does, the answer for %s is No: "
                       "say that first, then give the next %spass after it with its date; never present a pass outside it as %s."
                       % (wlab, ctx.local(ts.tt_jd(wlo)), ctx.local(ts.tt_jd(whi)), k_in, wlab, "visible " if visible_only else "", wlab))
        first_in = next((r for r in res if r["in_asked_window"]), None)
        if ctx.__dict__.get("small_hours") and first_in:
            window_note = ("It is %s, still night, so the user's 'tomorrow morning' is the morning about to start. Start the answer with the pass rising %s "
                           "(call it this morning, with its date, in about %d hours); a pass on the following morning may follow it. " % (
                               ctx.__dict__["small_hours"], first_in["aos_local"].replace(" today", ""), max(1, round(first_in["starts_in_min"] / 60)))) + window_note
        if res and k_in == 0:
            window_note += " The first pass listed is outside %s; if it is soon after (for example after midnight), say it falls on its own date, not in %s." % (wlab, wlab)
    ctx.actions.append({"type": "select", "norad": int(norad)})
    row = cat.rows[i]; name = row["OBJECT_NAME"]
    allp = _all_passes(ctx, cat, i, t0, days)
    out = {"norad": int(norad), "name": name, "observer": ctx.name, "searched_from_local": ctx.local(t0), "searched_days": days,
           "only_passes_peaking_above_deg": thr, "only_naked_eye_visible": bool(visible_only), "passes": res,
           "passes_above_horizon_in_window": len(allp)}
    matching = [p for p in allp if p["max_el"] >= thr and (not visible_only or _detail(ctx, cat, i, p)["visible"])]
    out["matching_passes_in_window"] = len(matching)
    ctx.__dict__["pass_total"] = len(matching)
    if tonight_note: out["tonight_note"] = tonight_note
    age = max([r.get("orbit_data_age_days", 0) for r in res] or [0])
    if age > 30:
        out["stale_note"] = ("These passes are %d or more days past the orbit data. Low satellites change orbit (drag, reboosts), so times this far out can be off by hours: "
                             "do not give pass times or elevations. Say passes this far ahead cannot be predicted reliably, and to ask again within two weeks of the date." % int(age))
        out["too_far_ahead"] = {"days_past_orbit_data": int(age), "passes_with_todays_data": len(res)}
        out["passes"] = []
    elif age > 10:
        out["stale_note"] = "The orbit data will be %d days old by then: give times as approximate (to the nearest 5 minutes) and say they may shift." % int(age)
    if window_note: out["asked_window_note"] = window_note
    if visible_only:  # the passes that do happen but cannot be seen: the answer when the user only asked when it passes
        nv = [p for p in allp if p["max_el"] >= thr and p["aos"].tt < t0.tt + 1 and not _detail(ctx, cat, i, p)["visible"]][:3]
        _remember(ctx, norad, nv)
        if nv:
            out["passes_not_visible_next_24h"] = [{"aos_local": ctx.local(p["aos"]), "tca_local": ctx.local(p["tca"]), "los_local": ctx.local(p["los"]),
                                                   "max_elevation_deg": round(p["max_el"], 1), "part_of_day": _part_of_day(ctx, p["aos"]),
                                                   "not_visible_because": _detail(ctx, cat, i, p).get("why_not", "")} for p in nv]
            out["not_visible_note"] = ("These passes in the next 24 hours happen but cannot be seen by eye. If the user asked when it passes or goes over "
                                       "(not whether they can see it), give these as its passes, with why they are not visible.")
    if not visible_only and res and not res[0]["naked_eye_visible"]:
        # The first pass cannot be seen: also hand over the next pass that can, so the answer says when to look.
        nxt = next((p for p in allp if p["max_el"] >= thr and p["aos"].tt > ps[0]["aos"].tt and _detail(ctx, cat, i, p)["visible"]), None)
        if nxt is not None and nxt.get("vis_from") is not None:
            _remember(ctx, norad, [nxt])
            out["next_visible_pass"] = {"aos_local": ctx.local(nxt["aos"]), "visible_from_local": ctx.local(nxt["vis_from"]), "visible_until_local": ctx.local(nxt["vis_to"]),
                                        "max_elevation_deg": round(nxt["max_el"], 1), "estimated_magnitude_at_brightest": round(nxt["peak_mag"], 1) if nxt.get("peak_mag") is not None else None,
                                        **({"dark_sky_needed": dark_sky_note(nxt["peak_mag"])} if dark_sky_note(nxt.get("peak_mag")) else {})}
            out["next_visible_note"] = "The first pass listed cannot be seen by eye. After giving it, add when it can next be seen: next_visible_pass (day, visible times, magnitude)."
        else:
            out["next_visible_note"] = "The first pass listed cannot be seen by eye, and no pass in this %g-day window can: say so." % days
    def _vis_text(r):
        f, u = r["visible_from_local"][-9:].strip(), r["visible_until_local"][-9:].strip()
        s = ("visible %s to %s" % (f, u) if f != u else "visible briefly around %s" % f) + " (up to %.0f°), about magnitude %.1f at its brightest" % (
            r["visible_highest_elevation_deg"], r["estimated_magnitude_at_brightest"])
        if r.get("shadow_note"): s += "; " + r["shadow_note"]
        if r.get("low_pass"): s += ", low: needs a clear, flat horizon"
        if r.get("dark_sky_needed"): s += ", faint: needs a dark sky away from city lights"
        return s
    out["as_list"] = "; ".join("%s, peak %.0f° at %s, %s" % (r["aos_local"], r["max_elevation_deg"], r["tca_local"][-9:].strip(),
                                 _vis_text(r) if r["naked_eye_visible"] else "not visible by eye: " + r.get("not_visible_because", "")) +
                               (" (orbit data %.0f days old by then: times may shift by minutes)" % r["orbit_data_age_days"] if r.get("orbit_data_age_days") else "")
                               for r in res)
    out["now_local"] = ctx.local(ctx.t)
    ctx.__dict__["pass_lines"] = [(r["aos_local"].split()[-2],
                                   "%s, peak %.0f°, %s" % (r["aos_local"].replace(" today", "").replace(" tomorrow", ""), r["max_elevation_deg"],
                                   ("visible %s–%s, about magnitude %.1f%s" % (r["visible_from_local"].split()[-2], r["visible_until_local"].split()[-2], r["estimated_magnitude_at_brightest"],
                                                                             " (faint: needs a dark sky away from city lights)" if r.get("dark_sky_needed") else "")
                                    if r["naked_eye_visible"] and r.get("visible_from_local") and r.get("estimated_magnitude_at_brightest") is not None else
                                    "visible" if r["naked_eye_visible"] else "not visible by eye")))
                                  for r in res]
    if res:
        hi_i = max(range(len(res)), key=lambda k: res[k]["max_elevation_deg"])
        out["highest_in_list"] = {"pass_index": hi_i, "rises_local": res[hi_i]["aos_local"], "peak_deg": res[hi_i]["max_elevation_deg"]}
        if overhead_q:
            out["overhead_question"] = ("The user asked for a pass right overhead, so the highest pass is listed first (pass_index 0: rises %s, peak %.0f°); the rest follow in time order. Start your answer with pass_index 0 (its day, times and peak elevation); mention another pass only after it."
                                        % (res[0]["aos_local"], res[0]["max_elevation_deg"]))
    if len(matching) <= 60:
        vis = [p for p in matching if _detail(ctx, cat, i, p)["visible"]]
        s = "%d passes peaking above %g° in the next %g days, %d of them visible by eye" % (len(matching), thr, days, len(vis))
        if vis:
            b = min(vis, key=lambda p: p.get("peak_mag") if p.get("peak_mag") is not None else 99)
            hi = max(vis, key=lambda p: p["max_el"])
            s += ("; first visible pass rises %s; brightest visible pass rises %s (about magnitude %.1f at its brightest, peak %.0f°); highest visible pass rises %s (peak %.0f°)"
                  % (ctx.local(vis[0]["aos"]), ctx.local(b["aos"]), b.get("peak_mag") or 0, b["max_el"], ctx.local(hi["aos"]), hi["max_el"]))
        out["summary"] = s
    if len(matching) > len(res): out["shown"] = "the first %d of %d matching passes" % (len(res), len(matching))
    if res:
        age_d = ps[0]["tca"].tt - 69.184 / 86400 - jd_of(row["EPOCH"])
        if age_d > 3: out["drift_note"] = "The orbit elements are %.0f days old at the first pass; its times may shift by seconds to minutes as new elements arrive." % age_d
    if any(p["too_far"] for p in _passes(ctx, cat, i, t0, days, thr, 3)):
        out["too_faint_note"] = "%s is sunlit in a dark sky on some passes but its estimated brightness is too faint to see without a telescope." % name
    if not res:
        low = [p for p in allp if p["max_el"] < thr]
        if low and visible_only:
            lowvis = [p for p in low if _detail(ctx, cat, i, p)["visible"]]
            out["note"] = ("No visible pass peaks above %g°. %d visible lower passes peak below it (highest %.1f°, first rising %s); call next_passes again with min_max_elevation_deg=0 to get them." %
                           (thr, len(lowvis), max(p["max_el"] for p in lowvis), ctx.local(lowvis[0]["aos"])) if lowvis
                           else "No visible pass at any elevation in this window (%d lower passes, none sunlit in a dark sky)." % len(low))
        elif low: out["note"] = "%d lower passes in this window peak below %g° (highest %.1f°)." % (len(low), thr, max(p["max_el"] for p in low))
        elif not allp:
            inc = float(row["INCLINATION"]); h = (1440 / float(row["MEAN_MOTION"]) / 84.49) ** (2 / 3) * 6378 - 6378
            reach = inc + math.degrees(math.acos(6378 / (6378 + max(h, 100))))
            out["note"] = ("This orbit (inclination %.1f°, about %d km up) never rises above the horizon at latitude %.1f°." % (inc, h, abs(ctx.lat))
                           if abs(ctx.lat) > reach and inc < 90 else "It does not rise above the horizon in this window.")
    what = ("naked-eye visible " if visible_only else "") + ("pass" if len(matching) == 1 else "passes") + (" peaking above %g°" % thr if thr > 0 else "")
    shown = ("showing " + str(len(res)) + " of " + str(len(matching))) if len(matching) > len(res) else str(len(matching))
    return out, shown + " " + what + " of " + name + " in " + ("%g" % days) + " d" + ((", highest first: " if overhead_q else ", first ") + res[0]["aos_local"] if res else "")


def _remember(ctx, norad, ps):
    """Every pass a tool result showed in this question, so show_pass and the answer's drawn pass can find it."""
    hist = ctx.__dict__.setdefault("pass_hist", {}).setdefault(int(norad), [])
    for p in ps:
        if all(abs(p["aos"].tt - q["aos"].tt) > 1e-5 for q in hist): hist.append(p)


def _zone(ctx):
    try: return ZoneInfo(ctx.tz)
    except Exception: return timezone.utc


def _part_of_day(ctx, t):
    h = datetime.fromisoformat(t.utc_iso().replace("Z", "+00:00")).astimezone(_zone(ctx)).hour
    return "night" if h < 5 or h >= 22 else "morning" if h < 12 else "afternoon" if h < 17 else "evening"


def _asked_window(ctx):
    """The time the question asks about, other than tonight (handled on its own): (lo_tt, hi_tt, label) or None."""
    q = (ctx.question or "").lower()
    z = _zone(ctx)
    now = datetime.fromisoformat(ctx.t.utc_iso().replace("Z", "+00:00")).astimezone(z)
    day = lambda d, h=0: datetime(d.year, d.month, d.day, h, tzinfo=z)
    tm = now.date() + timedelta(days=1)
    named = {"christmas eve": (12, 24), "christmas day": (12, 25), "christmas": (12, 25), "new year's eve": (12, 31), "new years eve": (12, 31),
             "new year's day": (1, 1), "new years day": (1, 1)}
    mon = {m: k + 1 for k, m in enumerate(["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"])}
    md = next(((v, k) for k, v in named.items() if k in q), None)
    if md is None:
        m1 = re.search(r"\b(\d{1,2})(?:st|nd|rd|th)?\s+(?:of\s+)?(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\b", q)
        m2 = re.search(r"\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?\s+(\d{1,2})(?:st|nd|rd|th)?\b", q)
        if m1: md = ((mon[m1.group(2)], int(m1.group(1))), m1.group(0))
        elif m2: md = ((mon[m2.group(1)], int(m2.group(2))), m2.group(0))
    if md:
        (mm, dd), lab = md
        try:
            d = datetime(now.year + (1 if (mm, dd) < (now.month, now.day) else 0), mm, dd).date()
            if lab.endswith(" eve"):  # Christmas Eve is 24 Dec itself: a pass in the small hours of the 25th is Christmas morning, not the Eve
                return (ts.from_datetime(max(now, day(d))).tt, ts.from_datetime(day(d + timedelta(days=1))).tt,
                        lab + " (all of %s local, until midnight; a pass after midnight is on %s, not %s. People usually mean the evening: if the pass on %s is in the "
                        "morning (part_of_day), say it is early on the morning of %s and that there is none that evening, if none is)" % (
                            d.strftime("%d %b"), (d + timedelta(days=1)).strftime("%d %b"), lab, d.strftime("%d %b"), d.strftime("%d %b")))
            return ts.from_datetime(max(now, day(d))).tt, ts.from_datetime(day(d + timedelta(days=1))).tt, lab + " (the whole local day)"
        except ValueError:
            pass
    if re.search(r"\b(this week|within (a|one) week|next (7|seven) days|in the next week)\b", q):
        lo, hi, lab = now, now + timedelta(days=7), "this week (the next 7 days)"
    elif re.search(r"\bthis weekend\b", q):
        sat = now.date() + timedelta(days=(5 - now.weekday()) % 7)
        lo, hi, lab = max(now, day(sat)), day(sat + timedelta(days=2)), "this weekend"
    elif re.search(r"\btomorrow (morning|before dawn)\b", q) and now.hour < 5:
        # Asked in the small hours, "tomorrow morning" is the morning about to start (after the user's night), not the day after.
        lo, hi = max(now, day(now.date(), 4)), day(now.date(), 12)
        lab = "tomorrow morning (asked at %s, still night: the morning about to start, %s; say that date)" % (now.strftime("%H:%M"), now.strftime("%a %d %b"))
        ctx.__dict__["small_hours"] = now.strftime("%H:%M")
    elif re.search(r"\btomorrow (morning|before dawn)\b", q):
        lo, hi, lab = day(tm, 4), day(tm, 12), "tomorrow morning"
    elif re.search(r"\btomorrow (evening|night)\b", q):
        lo, hi, lab = day(tm, 17), day(tm, 17) + timedelta(hours=13), "tomorrow evening and night"
    elif re.search(r"\btomorrow\b", q):
        lo, hi, lab = day(tm), day(tm + timedelta(days=1)), "tomorrow"
    elif re.search(r"\btoday\b", q):
        lo, hi, lab = now, day(tm), "today"
    else:
        return None
    return ts.from_datetime(lo).tt, ts.from_datetime(hi).tt, lab


def _tonight(ctx, t0):
    """Tonight as a TT window: 17:00 to 06:00 local, the night that contains t0 or follows it."""
    z = _zone(ctx)
    d = datetime.fromisoformat(t0.utc_iso().replace("Z", "+00:00")).astimezone(z)
    day = d.date() - timedelta(days=1) if d.hour < 6 else d.date()
    lo = datetime(day.year, day.month, day.day, 17, 0, tzinfo=z)
    hi = lo + timedelta(hours=13)
    return ts.from_datetime(lo).tt, ts.from_datetime(hi).tt


def _station_night(ctx, cat, t, n_here):
    """For a night question: the ISS and CSS naked-eye passes that night, worked out here so the answer can compare them."""
    lo, hi = _tonight(ctx, t)
    if "station_night" not in ctx.__dict__:
        found = []
        for norad in (25544, 48274):
            i = cat.by_norad.get(norad)
            if i is None: continue
            start = max(lo, ctx.t.tt)  # passes already over tonight are not something to look for
            got = _passes(ctx, cat, i, ts.tt_jd(start), max(hi - start, 1 / 1440), 10.0, 5, True)
            if got:  # so show_pass can draw exactly these passes
                ctx.passes.setdefault(norad, got)
                hist = ctx.__dict__.setdefault("pass_hist", {}).setdefault(norad, [])
                for p in got:
                    if all(abs(p["aos"].tt - q["aos"].tt) > 1e-5 for q in hist): hist.append(p)
            for p in got:
                if lo <= p["aos"].tt <= hi and p.get("peak_mag") is not None and p.get("vis_from") is not None:
                    found.append({"norad": norad, "name": cat.rows[i]["OBJECT_NAME"], "rises_local": ctx.local(p["aos"]), "visible_from_local": ctx.local(p["vis_from"]),
                                  "visible_until_local": ctx.local(p["vis_to"]), "estimated_magnitude_at_brightest": round(p["peak_mag"], 1) + 0.0,
                                  "max_elevation_deg": round(p["max_el"], 1), **({"dark_sky_needed": dark_sky_note(p["peak_mag"])} if dark_sky_note(p["peak_mag"]) else {})})
        ctx.__dict__["station_night"] = sorted(found, key=lambda x: x["estimated_magnitude_at_brightest"])
    sn = ctx.__dict__["station_night"]
    return {"space_station_visible_passes_tonight": sn,
            **({"to_draw": {"norad": sn[0]["norad"], "rises_local": sn[0]["rises_local"]}} if sn else {}),
            "tonight_note": ("At %s exactly %d satellites are bright enough to see: report that count for this moment as given. " % (ctx.local(t), n_here))
                            + ("For the whole night, also give space_station_visible_passes_tonight: the brightest of those (lowest magnitude) is brighter than anything in brightest; "
                               "name it first with its visible times and magnitude (it is drawn from your answer)." if sn else
                               "The ISS and the Chinese space station have no naked-eye pass tonight; say so.")}


def _night_start(ctx, t):
    """17:00 local of the night t falls in, as an ISO local time without offset."""
    lo, _ = _tonight(ctx, t)
    return datetime.fromisoformat(ts.tt_jd(lo).utc_iso().replace("Z", "+00:00")).astimezone(_zone(ctx)).strftime("%Y-%m-%dT%H:%M")


def at_time(ctx, time: str = "", offset_minutes: float = 0):
    if offset_minutes: return ts.tt_jd(ctx.t.tt + float(offset_minutes) / 1440)
    return parse_time(ctx, time)


def t_whats_overhead(ctx, cat, min_elevation_deg: float = 10, limit: int = 12, time: str = "", offset_minutes: float = 0, group: str = ""):
    min_elevation_deg = 10.0 if min_elevation_deg is None else max(0.0, float(min_elevation_deg))
    t = at_time(ctx, time, offset_minutes)
    el, rng = look_all(cat, ctx, t, with_range=True)
    if group in GROUPS:
        el = np.where(np.array([g == group for g in cat.groups]), el, -90.0)
    closest = None
    near = np.where(el >= min_elevation_deg)[0]
    if len(near):
        for i in near[np.argsort(rng[near])][:5]:  # refine the few nearest with Skyfield
            alt, az, dist = (cat.sat(int(i)) - ctx.topos).at(t).altaz()
            if alt.degrees >= min_elevation_deg and (closest is None or dist.km < closest["range_km"]):
                closest = {"norad": int(cat.rows[i]["NORAD_CAT_ID"]), "name": cat.rows[i]["OBJECT_NAME"], "group": cat.groups[i],
                           "elevation_deg": round(alt.degrees, 1), "direction": compass(az.degrees), "range_km": round(dist.km)}
    cand = np.where(el > min_elevation_deg - 2)[0]
    rows = []
    for i in cand[np.argsort(-el[cand])][:120]:
        alt, az, dist = (cat.sat(int(i)) - ctx.topos).at(t).altaz()
        if alt.degrees >= min_elevation_deg:
            rows.append((alt.degrees, az.degrees, dist.km, int(i)))
    rows.sort(reverse=True)
    counts = defaultdict(int)
    for i in np.where(el >= min_elevation_deg)[0]: counts[cat.groups[i]] += 1
    top = [{"norad": int(cat.rows[i]["NORAD_CAT_ID"]), "name": cat.rows[i]["OBJECT_NAME"], "group": cat.groups[i],
            "elevation_deg": round(a, 1), "direction": compass(z), "range_km": round(d)} for a, z, d, i in rows[:max(1, min(int(limit or 12), 40))]]
    if ctx.client != "web" and top:  # mark the highest ones on the headset's globe so they can be tapped
        ctx.actions.append({"type": "highlight", "norads": [x["norad"] for x in top[:12]], "label": "Highest in your sky"})
    return {"time_local": ctx.local(t), "above_elevation_deg": min_elevation_deg, "count_by_group": dict(counts),
            "total": int(sum(counts.values())), "highest": top, "closest": closest,
            "note": "highest = highest in the sky, not nearest; closest = shortest distance from the observer"}, \
        str(int(sum(counts.values()))) + " objects above " + ("%g" % min_elevation_deg) + "° elevation"


AFTER_SUNSET = re.compile(r"after (the )?sun ?set|after dark|after it gets dark|when it gets dark|\bdusk\b|twilight|nightfall|\bsunset\b|"
                          r"nach (dem )?sonnenuntergang|dämmerung|apr[eè]s le coucher du soleil|cr[eé]puscule|despu[eé]s de la puesta del sol|al atardecer|"
                          r"crep[uú]sculo|dopo il tramonto|depois do p[oô]r do sol", re.I)


def _sun_track(ctx, d):
    """The Sun's elevation every 3 minutes from 12:00 local on date d to 12:00 the next day."""
    z = _zone(ctx)
    noon = datetime(d.year, d.month, d.day, 12, tzinfo=z)
    tt = ts.from_datetimes([noon + timedelta(minutes=3 * k) for k in range(481)])
    return tt, (EARTH + ctx.topos).at(tt).observe(SUN).apparent().altaz()[0].degrees


def _crossings(tt, alt, level, down=True):
    ks = [k for k in range(1, len(alt)) if (alt[k - 1] > level >= alt[k] if down else alt[k - 1] < level <= alt[k])]
    return [tt[k] for k in ks]


def _evening(ctx, t):
    """Sunset and the ends of civil, nautical and astronomical twilight on the evening of t's local date (the next evening once
    that one's twilight is over). None where the Sun never gets that low."""
    now = datetime.fromisoformat(t.utc_iso().replace("Z", "+00:00")).astimezone(_zone(ctx))
    out = None
    for add in (0, 1):
        d = now.date() + timedelta(days=add)
        tt, alt = _sun_track(ctx, d)
        first = lambda level: (_crossings(tt, alt, level) or [None])[0]
        out = {"date": d, "sunset": first(-0.833), "civil": first(-6.0), "nautical": first(-12.0), "astro": first(-18.0),
               "checks": [x for x in (first(-6.5), first(-9.5), first(-13.0)) if x is not None]}
        if add == 0 and out["checks"] and t.tt > out["checks"][-1].tt: continue  # this evening's twilight is over: use tomorrow's
        break
    return out


def _night_moments(ctx, t):
    """For "tonight": the evening twilight (Sun 7° and 11° down), the middle of the night and the morning twilight (11° and 7° down),
    when low satellites are sunlit against a dark sky. The night that contains t (before 06:00 local: the one that started the day before)."""
    now = datetime.fromisoformat(t.utc_iso().replace("Z", "+00:00")).astimezone(_zone(ctx))
    d = now.date() - timedelta(days=1) if now.hour < 6 else now.date()
    tt, alt = _sun_track(ctx, d)
    ev = lambda level: (_crossings(tt, alt, level, True) or [None])[0]
    mo = lambda level: (_crossings(tt, alt, level, False) or [None])[0]
    e7, e11, m11, m7 = ev(-7.0), ev(-11.0), mo(-11.0), mo(-7.0)
    mid = None
    if e11 is not None and m11 is not None: mid = ts.tt_jd((e11.tt + m11.tt) / 2)
    elif e7 is not None and m7 is not None: mid = ts.tt_jd((e7.tt + m7.tt) / 2)
    out = [(lab, x) for lab, x in (("evening twilight", e7), ("evening twilight", e11), ("middle of the night", mid),
                                   ("morning twilight", m11), ("morning twilight", m7)) if x is not None and x.tt >= t.tt - 10 / 1440]
    # Asked after the evening twilight: the sky right now is part of tonight too.
    sun_now = (EARTH + ctx.topos).at(t).observe(SUN).apparent().altaz()[0].degrees
    if sun_now < -6.5 and all(abs(x.tt - t.tt) > 20 / 1440 for _, x in out) and (m7 is None or t.tt < m7.tt):
        out = sorted(out + [("now", t)], key=lambda o: o[1].tt)
    return ev(-0.833), mo(-0.833), out


def _checks_at(ctx, cat, moments, min_elevation_deg):
    """brightest_now at each moment, compact."""
    out = []
    ctx.__dict__["in_evening_checks"] = True
    try:
        for lab, x in moments:
            r, _ = t_brightest_now(ctx, cat, min_elevation_deg, 3, time=datetime.fromisoformat(x.utc_iso().replace("Z", "+00:00")).astimezone(_zone(ctx)).strftime("%Y-%m-%dT%H:%M:%S"))
            c = {k: r.get(k) for k in ("time_local", "sun_elevation_deg", "eye_limit_magnitude", "visible_count", "visible_by_group", "sunlit_but_too_faint_by_group",
                                        "brightest", "dark_sky_note") if r.get(k) is not None}
            if lab: c = {"when": lab, **c}
            out.append(c)
    finally:
        ctx.__dict__["in_evening_checks"] = False
    return out


SEE_Q = re.compile(r"\b(see|seen|spot|watch|visible|naked[- ]eye|by eye)\b|\b(sehen|sichtbar|voir|visible|ver|vedere|visibile)\b", re.I)
TONIGHT_Q = re.compile(r"\b(tonight|tonite|this evening|overnight)\b|heute (abend|nacht)|ce soir|cette nuit|esta noche|stanotte|stasera|hoje à noite|esta noite", re.I)


def t_brightest_now(ctx, cat, min_elevation_deg: float = 10, limit: int = 8, time: str = "", offset_minutes: float = 0):
    """Objects above the observer that the naked eye could pick out: sunlit, sky dark enough, estimated magnitude under the limit."""
    min_elevation_deg = 10.0 if min_elevation_deg is None else max(0.0, float(min_elevation_deg))
    loc = lambda x: ctx.local(x) if x is not None else None
    if AFTER_SUNSET.search(ctx.question or "") and not ctx.__dict__.get("in_evening_checks"):
        # "After sunset": the model does not know when the Sun sets here, and guessed times miss the twilight window, when
        # satellites are still sunlit against a darkening sky. Check the moments just after civil dusk, mid twilight and its end.
        ev = _evening(ctx, ctx.t)
        checks = _checks_at(ctx, cat, [("", x) for x in ev["checks"]], min_elevation_deg)
        res = {"after_sunset": {"sunset_local": loc(ev["sunset"]), "civil_twilight_ends_local": loc(ev["civil"]), "nautical_twilight_ends_local": loc(ev["nautical"]),
                                "astronomical_twilight_ends_local": loc(ev["astro"]), "checks": checks},
               "note": ("The user asked about after sunset. These checks are the evening's best window for satellites: just after civil twilight ends (Sun 6.5° below the horizon, "
                        "the sky first dark enough), mid twilight (9.5°) and as nautical twilight ends (13°), when low satellites are still sunlit. Give the sunset time, then for each "
                        "check its time, how many are visible and the brightest with its magnitude. Do not call brightest_now again for other times." if checks else
                        "The Sun does not get 6.5° below the horizon here that evening, so the sky never gets dark enough to see satellites by eye: say so.")}
        if ctx.client != "web":
            top = [b["norad"] for c in checks for b in c.get("brightest", [])][:12]
            if top: ctx.actions.append({"type": "highlight", "norads": top, "label": "Bright after sunset"})
        return res, "after sunset: " + ", ".join("%s %d visible" % (c["time_local"][-9:].strip(), c.get("visible_count", 0)) for c in checks)
    if TONIGHT_Q.search(ctx.question or "") and not ctx.__dict__.get("in_evening_checks") and not ctx.__dict__.get("night_done") \
            and not re.search(r"\b\d{1,2}(:\d{2})?\s*(am|pm|h)\b|\b\d{1,2}[:.]\d{2}\b|\b(at|um|à|a las) \d{1,2}\b", ctx.question or "", re.I):
        # "Tonight": satellites are seen mostly in the evening and morning twilight, when they are still sunlit; at midnight few are.
        # Check those moments here instead of letting the model guess three clock times (which missed the twilight).
        ctx.__dict__["night_done"] = True
        sunset, sunrise, moments = _night_moments(ctx, ctx.t)
        checks = _checks_at(ctx, cat, moments, min_elevation_deg)
        allb = sorted((b for c in checks for b in c.get("brightest", [])), key=lambda b: b["estimated_magnitude"])
        res = {"night_checks": checks, "sunset_local": loc(sunset), "sunrise_local": loc(sunrise),
               **({"brightest_of_the_night_checks": dict(allb[0], at_local=next(c["time_local"] for c in checks if allb[0] in c.get("brightest", [])))} if allb else {}),
               "note": ("Tonight checked at the moments satellites are easiest to see: evening twilight, the middle of the night and morning twilight (Sun 7° and 11° below "
                        "the horizon). Answer from night_checks: for each moment, its time, how many are visible (visible_by_group for a group question, and how many more "
                        "sunlit_but_too_faint_by_group counts) and the brightest with its magnitude. These are sample moments, not the whole night: never say none at all are "
                        "visible all night. Do not call brightest_now again for other times." if checks else
                        "The Sun does not get 7° below the horizon here tonight, so the sky never gets dark enough to see satellites by eye: say so.")}
        if re.search(r"brightest|\bbest\b|anything|worth|what (can|could) i see|what'?s visible|what is visible", ctx.question or "", re.I) \
                and not re.search(r"starlink|oneweb|gps|iridium|galileo|glonass|beidou|kuiper", ctx.question or "", re.I):
            res.update(_station_night(ctx, cat, ctx.t, sum(c.get("visible_count", 0) for c in checks[:1])))
            res["tonight_note"] = ("Also give space_station_visible_passes_tonight: a visible ISS or CSS pass is brighter than anything in night_checks; name it first with its "
                                   "visible times and magnitude (it is drawn from your answer)." if res.get("space_station_visible_passes_tonight") else
                                   "The ISS and the Chinese space station have no naked-eye pass tonight; say so.")
        if ctx.client != "web":
            top = [b["norad"] for b in allb][:12]
            if top: ctx.actions.append({"type": "highlight", "norads": top, "label": "Bright tonight"})
        return res, "tonight: " + ", ".join("%s %d" % (c["time_local"][-9:].strip(), c.get("visible_count", 0)) for c in checks) + " visible"
    t = at_time(ctx, time, offset_minutes)
    sun_alt = (EARTH + ctx.topos).at(t).observe(SUN).apparent().altaz()[0].degrees
    lim = eye_limit(sun_alt)
    if lim is None:
        return {"time_local": ctx.local(t), "sun_elevation_deg": round(sun_alt, 1), "visible": [],
                "note": "The sky is too bright: no satellite can be seen by eye until the Sun is 6° below the horizon.",
                **(_station_night(ctx, cat, t, 0) if re.search(r"\b(tonight|tonite|this evening|overnight)\b", ctx.question or "", re.I)
                   and re.search(r"brightest|\bbest\b|anything|worth|what (can|could) i see|what'?s visible|what is visible", ctx.question or "", re.I)
                   and not re.search(r"starlink|oneweb|gps|iridium|galileo|glonass|beidou|kuiper", ctx.question or "", re.I) else {})}, "sky too bright"
    el = look_all(cat, ctx, t)
    obs = ctx.topos.at(t).position.km; sun = EARTH.at(t).observe(SUN).position.km
    rows, lit = [], 0
    lit_group = defaultdict(int)
    for i in np.where(el >= min_elevation_deg - 1)[0]:
        sat = cat.sat(int(i)); g = sat.at(t)
        if not g.is_sunlit(eph): continue
        alt, az, dist = (sat - ctx.topos).at(t).altaz()
        if alt.degrees < min_elevation_deg: continue
        lit += 1
        lit_group[cat.groups[int(i)]] += 1
        m = magnitude(cat.rows[i]["NORAD_CAT_ID"], g.position.km, obs, sun) + extinction(alt.degrees)
        if m <= lim and alt.degrees >= VIS_MIN_EL: rows.append((m, alt.degrees, az.degrees, dist.km, int(i)))
    rows.sort()
    by_group = defaultdict(int)
    for r in rows: by_group[cat.groups[r[4]]] += 1
    top = [{"norad": int(cat.rows[i]["NORAD_CAT_ID"]), "name": cat.rows[i]["OBJECT_NAME"], "estimated_magnitude": round(m, 1),
            "elevation_deg": round(a, 1), "direction": compass(z), "range_km": round(d), **({"faint_needs_dark_sky": True} if m > DARK_SKY_MAG else {})}
           for m, a, z, d, i in rows[:max(1, min(int(limit or 8), 20))]]
    if ctx.client != "web" and top and not ctx.__dict__.get("in_evening_checks"):
        ctx.actions.append({"type": "highlight", "norads": [x["norad"] for x in top], "label": "Bright enough to see now"})
    return {"time_local": ctx.local(t), "sun_elevation_deg": round(sun_alt, 1), "eye_limit_magnitude": lim,
            "sunlit_above_elevation": lit, "visible_count": len(rows), "visible_by_group": dict(by_group), "sunlit_but_too_faint_by_group": {g: n - by_group.get(g, 0) for g, n in lit_group.items() if n - by_group.get(g, 0) > 0}, "brightest": top,
            **({"dark_sky_note": "Entries with faint_needs_dark_sky are fainter than magnitude %.1f: visible only from a dark site away from city lights. Say so for any you name; "
                                 "visible_count assumes a dark site." % DARK_SKY_MAG} if any(x.get("faint_needs_dark_sky") for x in top) else {}),
            "method": "estimated magnitude from published photometry or radar size, range, phase and atmospheric extinction; not a measurement",
            "moment_checked": "this is one moment only (" + ctx.local(t) + "), not a whole night",
            **(_station_night(ctx, cat, t, len(rows)) if re.search(r"\b(tonight|tonite|this evening|overnight)\b", ctx.question or "", re.I)
               and re.search(r"brightest|\bbest\b|anything|worth|what (can|could) i see|what'?s visible|what is visible", ctx.question or "", re.I)
               and not re.search(r"starlink|oneweb|gps|iridium|galileo|glonass|beidou|kuiper", ctx.question or "", re.I) else {})}, \
        str(len(rows)) + " bright enough to see (of " + str(lit) + " sunlit)"


def _cross_fine(tt, alt, level, down=True, after=None):
    """The first moment the Sun crosses this elevation (interpolated between the 3-minute samples), after the given TT."""
    for k in range(1, len(alt)):
        if after is not None and tt[k].tt <= after: continue
        if (alt[k - 1] > level >= alt[k]) if down else (alt[k - 1] < level <= alt[k]):
            f = (level - alt[k - 1]) / (alt[k] - alt[k - 1])
            return ts.tt_jd(tt[k - 1].tt + f * (tt[k].tt - tt[k - 1].tt))
    return None


def t_sun_times(ctx, cat, date: str = ""):
    """Sunset, the ends of twilight and sunrise at the observer: when the sky is dark enough to see satellites by eye."""
    z = _zone(ctx)
    now = datetime.fromisoformat(ctx.t.utc_iso().replace("Z", "+00:00")).astimezone(z)
    if date:
        d = datetime.fromisoformat(parse_local(ctx, date[:10] + "T12:00").utc_iso().replace("Z", "+00:00")).astimezone(z).date()
    else:
        d = now.date()
        if now.hour < 12:  # before this morning's sunrise: the night that is ending, and its dawn
            tt, alt = _sun_track(ctx, d - timedelta(days=1))
            rise = _cross_fine(tt, alt, -0.833, False, after=ctx.t.tt - 0.5)
            if rise is None or rise.tt > ctx.t.tt: d = d - timedelta(days=1)
    tt, alt = _sun_track(ctx, d)
    hm = lambda x: ctx.local(x) if x is not None else None
    ev = {lv: _cross_fine(tt, alt, lv, True) for lv in (-0.833, -6.0, -12.0, -18.0)}
    mo = {lv: _cross_fine(tt, alt, lv, False, after=(ev[-0.833].tt if ev[-0.833] is not None else None)) for lv in (-18.0, -12.0, -6.0, -0.833)}
    sun_now = float((EARTH + ctx.topos).at(ctx.t).observe(SUN).apparent().altaz()[0].degrees)
    res = {"observer": ctx.name, "now_local": ctx.local(ctx.t), "sun_elevation_now_deg": round(sun_now, 1),
           "dark_enough_for_bright_satellites_now": sun_now < -6, "night_of": d.strftime("%a %d %b"),
           "sunset_local": hm(ev[-0.833]), "civil_twilight_ends_local": hm(ev[-6.0]), "nautical_twilight_ends_local": hm(ev[-12.0]),
           "astronomical_twilight_ends_local": hm(ev[-18.0]), "astronomical_dawn_local": hm(mo[-18.0]), "nautical_dawn_local": hm(mo[-12.0]),
           "civil_dawn_local": hm(mo[-6.0]), "sunrise_local": hm(mo[-0.833]),
           "note": ("Bright satellites (the ISS, magnitude about 3 or brighter) can be seen by eye from the end of civil twilight (Sun 6° below the horizon) "
                    "until civil dawn; fainter ones need the end of nautical twilight (Sun 12° below). Low satellites such as the ISS are sunlit, and so visible, "
                    "mainly in the first hours after dusk and the last hours before dawn. Answer with these times: when it gets dark enough (civil_twilight_ends_local, "
                    "and nautical_twilight_ends_local for fainter satellites), and until when in the morning (civil_dawn_local). If the user asks about one satellite, "
                    "also give its next visible pass from next_passes with visible_only=true.")}
    if float(np.max(alt)) < -0.833: res["polar_night"] = "The Sun does not rise here on this date (polar night); say so."
    if ev[-6.0] is None:
        res["note"] = ("The Sun does not get 6° below the horizon here on this night, so the sky never gets dark enough to see satellites by eye; say so."
                       if float(np.min(alt)) > -6 else "The Sun stays more than 6° below the horizon here all day: it is dark enough the whole time; say so.")
    return res, "sunset %s, dark enough from %s" % ((res["sunset_local"] or "none")[-9:].strip(), (res["civil_twilight_ends_local"] or "never")[-9:].strip())


def t_highlight(ctx, cat, norads: list, label: str = ""):
    ns = [int(n) for n in norads if int(n) in cat.by_norad][:40]
    ctx.actions.append({"type": "highlight", "norads": ns, "label": label})
    return {"ok": True, "highlighted": len(ns)}, "highlighted " + str(len(ns)) + (" · " + label if label else "")


def t_filter_groups(ctx, cat, groups: list):
    ok = [g for g in groups if g in GROUPS]
    ctx.actions.append({"type": "groups", "groups": ok})
    return {"ok": True, "showing": ok or "all"}, "showing " + (", ".join(ok) if ok else "all groups")


def t_set_time(ctx, cat, iso: str = "", offset_minutes: float = 0, rate: float = 1):
    t = parse_time(ctx, iso) if iso else ts.tt_jd(ctx.t.tt + float(offset_minutes or 0) / 1440)
    ctx.t = t
    rate = max(1.0, min(float(rate or 1), 600.0))
    ctx.actions.append({"type": "set_time", "iso": t.utc_iso(), "rate": rate})
    return {"ok": True, "sim_time_local": ctx.local(t), "rate": rate}, "clock → " + ctx.local(t) + (" ×" + str(int(rate)) if rate > 1 else "")


def t_set_observer(ctx, cat, place: str):
    m = re.fullmatch(r"\s*([-+]?\d+(?:\.\d+)?)\s*°?\s*([NS])?\s*[, ]\s*([-+]?\d+(?:\.\d+)?)\s*°?\s*([EW])?\s*", place or "", re.I)
    if m:  # coordinates: "60.2, 24.9" or "60.2N 24.9E"
        lat = float(m.group(1)) * (-1 if (m.group(2) or "").upper() == "S" else 1)
        lon = float(m.group(3)) * (-1 if (m.group(4) or "").upper() == "W" else 1)
        # The model sometimes drops the hemisphere letters the user wrote ("33.9S 18.4E" -> "33.9, 18.4"): take them from the question.
        for qm in re.finditer(r"(\d+(?:\.\d+)?)\s*°?\s*([NS])\b[\s,]*(\d+(?:\.\d+)?)\s*°?\s*([EW])\b", getattr(ctx, "question", "") or "", re.I):
            if abs(float(qm.group(1)) - abs(lat)) < 1e-6 and abs(float(qm.group(3)) - abs(lon)) < 1e-6:
                lat = abs(lat) * (-1 if qm.group(2).upper() == "S" else 1)
                lon = abs(lon) * (-1 if qm.group(4).upper() == "W" else 1)
        if not (-90 <= lat <= 90 and -180 <= lon <= 180): return {"error": "coordinates out of range"}, "bad coordinates"
        try:
            tz = httpx.get("https://api.open-meteo.com/v1/forecast", params={"latitude": lat, "longitude": lon, "timezone": "auto"},
                           headers=UA, timeout=15).json().get("timezone") or "UTC"
        except Exception:
            tz = "UTC"
        label = "%.2f°%s, %.2f°%s" % (abs(lat), "S" if lat < 0 else "N", abs(lon), "W" if lon < 0 else "E")
        ctx.name, ctx.lat, ctx.lon, ctx.tz, ctx.passes = label, lat, lon, tz, {}
        ctx.actions.append({"type": "set_observer", "name": label, "lat": lat, "lon": lon, "tz": tz})
        return {"ok": True, "observer": label, "lat": lat, "lon": lon, "timezone": tz, "local_time_now": ctx.local(ctx.t)}, "observer → " + label
    # "oslo (59.9N)": a half coordinate or a bracket next to a name; geocode the name alone
    clean = re.sub(r"\([^)]*\)", " ", place or "")
    clean = re.sub(r"-?\d+(?:\.\d+)?\s*°?\s*[NSEWnsew]\b", " ", clean).strip(" ,;?")
    if clean and re.search(r"[^\W\d_]", clean): place = clean
    # regions the geocoder only knows as small namesakes ("Svalbard" -> Svalbardseyri, Iceland): use their main settlement
    REGIONS = {"svalbard": "Longyearbyen", "greenland": "Nuuk", "faroe islands": "Tórshavn", "the faroes": "Tórshavn",
               "lapland": "Rovaniemi", "patagonia": "Punta Arenas", "siberia": "Novosibirsk", "outback": "Alice Springs"}
    if _norm(place or "") in {_norm(k) for k in REGIONS}:
        place = next(v for k, v in REGIONS.items() if _norm(k) == _norm(place))
    pole = re.fullmatch(r"\s*(?:the\s+)?(?:geographic(?:al)?\s+)?(north|south)\s+pole\s*", place or "", re.I)
    if pole:  # the geocoder knows the town of North Pole, Alaska, not the pole itself
        north = pole.group(1).lower() == "north"
        label = "the North Pole (90°N)" if north else "the South Pole (90°S)"
        ctx.name, ctx.lat, ctx.lon, ctx.tz, ctx.passes = label, 90.0 if north else -90.0, 0.0, "UTC" if north else "Antarctica/South_Pole", {}
        ctx.actions.append({"type": "set_observer", "name": label, "lat": ctx.lat, "lon": 0.0, "tz": ctx.tz})
        return {"ok": True, "observer": label, "lat": ctx.lat, "lon": 0.0, "timezone": ctx.tz, "local_time_now": ctx.local(ctx.t),
                "note": "The geographic pole, not the town of North Pole, Alaska (ask for 'North Pole, Alaska' for that)." if north else ""}, "observer → " + label
    # Open-Meteo matches a name only in the language asked for, so "Ciudad de México" needs es. Try the usual ones.
    # A bare name means its best-known place: "Tokio" is Tokyo, not Tokio, North Dakota. English results can lack the big
    # city ("Tokio" is not its English name), so ask in every language at once and take the most populous hit.
    def _geo(lang):
        try:
            r = httpx.get("https://geocoding-api.open-meteo.com/v1/search", params={"name": place, "count": 10, "language": lang}, headers=UA, timeout=15)
            return lang, r.json().get("results") or []
        except Exception:
            return lang, []
    with ThreadPoolExecutor(6) as ex:
        found = dict(ex.map(_geo, ("en", "es", "fr", "de", "pt", "it")))
    order = [h for lang in ("en", "es", "fr", "de", "pt", "it") for h in found[lang]]
    # Open-Meteo returns loose and tiny matches for anything ("Narnia" -> a hamlet in Bangladesh, "Narania"). Only a real
    # match counts: the name itself (accents ignored) or a big place known by it ("NYC" -> New York, "Munchen" -> Munich).
    # A same-name hamlet with no population on record counts only when the user named its country or region too.
    q0, qual = (place.split(",", 1) + [""])[:2]
    qual = _fold(qual)
    def _qual_ok(h): return bool(qual) and any(qual == _fold(h.get(k) or "") for k in ("country", "admin1", "admin2", "country_code"))
    def _solid(h):
        exact, pop = _fold(h.get("name") or "") == _fold(q0), h.get("population") or 0
        if pop > 0: return exact or pop >= 100000 or _qual_ok(h)
        return exact and (_qual_ok(h) or not (h.get("feature_code") or "PPL").startswith("PPL"))  # a named mountain or park: Mauna Kea
    solid = [h for h in order if _solid(h)]
    exact = [h for h in solid if _fold(h.get("name") or "") == _fold(q0)]
    hits = sorted(exact or solid, key=lambda h: -(h.get("population") or 0))[:1]
    if not hits and order:
        small = []
        for h in order:
            s = ", ".join(x for x in (h.get("name"), h.get("admin1"), h.get("country")) if x)
            if s not in small: small.append(s)
        return {"error": "place not found: no known place is called '%s'. The geocoder has only loose matches or tiny namesakes with no population on record (%s), "
                         "so it is not a real match. Tell the user plainly you could not find that place (if it is a fictional place, say so) and answer for no place. "
                         "Do not pick one of these or a similar-sounding place yourself, and do not retry with another spelling unless the name is clearly a misspelling or "
                         "a non-English name of a real place you know (Peking is Beijing). The user can name the country to use a namesake." % (place, "; ".join(small[:3]))}, \
            "no real match for " + place + " (only tiny namesakes)"
    if hits and hits[0] not in found["en"]:  # give the English name and country of the place picked in another language
        en = next((h for h in found["en"] if h.get("id") == hits[0].get("id")), None)
        if en is None:
            try:
                en = httpx.get("https://geocoding-api.open-meteo.com/v1/get", params={"id": hits[0]["id"], "language": "en"}, headers=UA, timeout=15).json()
            except Exception:
                en = None
        if en and en.get("name"): hits = [dict(hits[0], name=en["name"], country=en.get("country", hits[0].get("country")), admin1=en.get("admin1", hits[0].get("admin1")))]
    if not hits:
        return {"error": "place not found: the geocoder has no match for '%s'. If the name is in another language or script, "
                         "call set_observer again with its English name. Otherwise tell the user you could not find that place; "
                         "never answer for the previous observer instead." % place}, "no match for " + place
    h = hits[0]
    same, seen_ids = [], set()
    for x in order:
        if x.get("id") in seen_ids or _fold(x.get("name", "")) != _fold(place.split(",")[0]): continue
        seen_ids.add(x.get("id")); same.append(x)
    others = [x for x in same if x.get("id") != hits[0].get("id") and (x.get("population") or 0) >= 0.05 * max(hits[0].get("population") or 1, 1)]
    amb = None
    if h.get("admin1") and _norm(h["admin1"]) != _norm(h["name"]) and (others or h.get("country_code") in ("US", "CA", "AU", "BR", "MX", "IN")):
        h = dict(h, name=h["name"] + ", " + h["admin1"])
    if others and "," not in place:
        amb = ("Several places are called %s (also %s). This is the most populous one, %s. Say which one you used and that the user can name "
               "another (for example '%s, %s')." % (place.strip(), "; ".join("%s, %s" % (x.get("admin1") or "", x.get("country") or "") for x in others[:3]),
                                                     h["name"] + (", " + h["country"] if h.get("country") else ""), place.strip(), others[0].get("admin1") or others[0].get("country") or ""))
    ctx.name = h["name"] + (", " + h["country"] if h.get("country") else "")
    ctx.lat, ctx.lon, ctx.tz = float(h["latitude"]), float(h["longitude"]), h.get("timezone") or "UTC"
    ctx.passes = {}
    ctx.actions.append({"type": "set_observer", "name": h["name"], "lat": ctx.lat, "lon": ctx.lon, "tz": ctx.tz})
    out = {"ok": True, "observer": ctx.name, "lat": round(ctx.lat, 4), "lon": round(ctx.lon, 4), "timezone": ctx.tz, "local_time_now": ctx.local(ctx.t)}
    if amb: out["ambiguous_place_note"] = amb
    return out, "observer → " + ctx.name + " (Open-Meteo geocoding" + (", most populous of several" if amb else "") + ")"


def _elements(r):
    """The mean elements the pass was computed from, so the headset can check it with its own SGP4 on the same data."""
    return {"epoch_jd": jd_of(r["EPOCH"]), "mean_motion": r["MEAN_MOTION"], "eccentricity": r["ECCENTRICITY"], "inclination": r["INCLINATION"],
            "raan": r["RA_OF_ASC_NODE"], "arg_perigee": r["ARG_OF_PERICENTER"], "mean_anomaly": r["MEAN_ANOMALY"], "bstar": r["BSTAR"]}


def t_show_pass(ctx, cat, norad: int, pass_index: int = 0, rises_local: str = ""):
    i = cat.by_norad.get(int(norad))
    if i is None: return {"error": "unknown NORAD id"}, "unknown NORAD id"
    cat.fresh(i)
    ps = ctx.passes[int(norad)] if int(norad) in ctx.passes else _passes(ctx, cat, i, ctx.t, 2, 10, 5)
    ctx.passes[int(norad)] = ps
    if not ps: return {"error": "no pass to draw: call next_passes and pick one it returned"}, "no pass to show"
    p = ps[max(0, min(int(pass_index or 0), len(ps) - 1))]
    if rises_local:  # draw exactly the pass the answer describes, from any next_passes call in this conversation
        want = re.sub(r"\s+", " ", rises_local.strip())
        hm = re.search(r"\d{1,2}:\d{2}", want)
        day = re.search(r"\d{1,2} [A-Z][a-z]{2}", want)
        cands = [q for q in ctx.__dict__.get("pass_hist", {}).get(int(norad), [])
                 if ctx.local(q["aos"]) == want or (hm and hm.group(0).zfill(5) in ctx.local(q["aos"]) and (not day or day.group(0) in ctx.local(q["aos"])))]
        if cands: p = min(cands, key=lambda q: q["aos"].tt)
    return _draw_pass(ctx, cat, i, p)


def _draw_pass(ctx, cat, i, p):
    """Draw this pass (one show_pass action, replacing any earlier one) and describe it for the model."""
    norad = int(cat.rows[i]["NORAD_CAT_ID"])
    _detail(ctx, cat, i, p)
    ctx.actions[:] = [a for a in ctx.actions if a.get("type") != "show_pass"]
    ctx.actions.append({"type": "show_pass", "norad": int(norad), "name": cat.rows[i]["OBJECT_NAME"], "aos": p["aos"].utc_iso(), "tca": p["tca"].utc_iso(),
                        "los": p["los"].utc_iso(), "max_el": round(p["max_el"], 1), "track": _track(ctx, cat, i, p),
                        "elements": _elements(cat.rows[i])})
    drawn = {"rises_local": ctx.local(p["aos"]), "highest_local": ctx.local(p["tca"]), "sets_local": ctx.local(p["los"]),
             "max_elevation_deg": round(p["max_el"], 1), "rises_in": compass(p["aos_az"]), "sets_in": compass(p["los_az"]),
             "naked_eye_visible": p["visible"], "range_at_peak_km": round(p["peak_range_km"])}
    if p.get("peak_mag") is not None: drawn["estimated_magnitude_at_brightest"] = round(p["peak_mag"], 1)
    if p["too_far"]: drawn["too_faint_to_see"] = True
    age = p["tca"].tt - 69.184 / 86400 - jd_of(cat.rows[i]["EPOCH"])
    if age > 30:  # too far past the orbit data for its times to mean anything
        return {"ok": True, "drawn_in_room": True, "drawn_pass": {"illustration_only": True, "days_past_orbit_data": int(age)},
                "note": "Drawn only to show the kind of path it takes. Do not give any time, elevation or magnitude for it: say passes this far ahead cannot be predicted reliably, and to ask again within two weeks of the date."}, "drew an illustrative pass (too far ahead to time)"
    return {"ok": True, "drawn_in_room": True, "drawn_pass": drawn,
            "note": "Your answer must describe this drawn pass, with these times."}, "drew the " + ctx.local(p["aos"]) + " pass" + (" across the room" if ctx.client != "web" else " on the sky chart")


GROUPS = ["station", "starlink", "oneweb", "kuiper", "gps", "gnss", "iridium", "other"]

TOOLS = {
    "search_catalog": (t_search_catalog, "Search the CelesTrak catalogue of active satellites by name, NORAD id or common name (ISS, Hubble, Tiangong), optionally within a group. Returns NORAD ids.",
        {"query": {"type": "string"}, "group": {"type": "string", "enum": [""] + GROUPS, "description": "gps = the US GPS (NAVSTAR) satellites; gnss = the other navigation systems (Galileo, GLONASS, BeiDou, QZSS)"}, "limit": {"type": "integer"}}, []),
    "get_state": (t_get_state, "Current (or given-time) position of one satellite via SGP4: subpoint, altitude, speed, sunlit, and elevation/azimuth from the observer. Also selects it on the globe.",
        {"norad": {"type": "integer"}, "offset_minutes": {"type": "number", "description": "minutes after the app clock"}, "time": {"type": "string", "description": "ISO local time of the observer without offset; default = app clock"}}, ["norad"]),
    "next_passes": (t_next_passes, "Upcoming passes of one satellite over the observer (Skyfield): rise/culmination/set in local time, max elevation, directions, naked-eye visibility. Says which elevation threshold it used and notes lower passes or an orbit that never rises here.",
        {"norad": {"type": "integer"}, "days": {"type": "number", "description": "search window, up to 10"}, "min_max_elevation_deg": {"type": "number", "description": "only passes peaking above this elevation; default 10, 0 = every pass above the horizon"}, "limit": {"type": "integer"}, "visible_only": {"type": "boolean", "description": "only passes where the satellite is sunlit against a dark sky (naked-eye visible)"}, "start": {"type": "string", "description": "start of the search window, ISO local time of the observer without offset (e.g. tonight 18:00 -> 2026-12-05T18:00); default = app clock"}, "look_back": {"type": "boolean", "description": "search the past instead: passes that rose in the `days` before now, most recent first (for 'when did it last pass')"}}, ["norad"]),
    "whats_overhead": (t_whats_overhead, "Every catalogued object above an elevation over the observer right now (or at a time): counts by group and the highest ones.",
        {"min_elevation_deg": {"type": "number"}, "limit": {"type": "integer"}, "group": {"type": "string", "enum": [""] + GROUPS, "description": "only this group"},
         "offset_minutes": {"type": "number", "description": "minutes after the app clock (fast-forward, 'in 90 minutes')"}, "time": {"type": "string", "description": "ISO local time of the observer without offset; prefer offset_minutes for relative times"}}, []),
    "brightest_now": (t_brightest_now, "The satellites bright enough to see by eye right now (or at a time) over the observer, brightest first, with estimated magnitudes. Use for 'what can I see now', 'brightest satellite', 'is anything visible'.",
        {"min_elevation_deg": {"type": "number"}, "limit": {"type": "integer"},
         "offset_minutes": {"type": "number", "description": "minutes after the app clock"}, "time": {"type": "string", "description": "ISO local time of the observer without offset"}}, []),
    "sun_times": (t_sun_times, "Sunset, the ends of civil, nautical and astronomical twilight, dawn and sunrise at the observer: when the sky is dark enough to see satellites by eye.",
        {"date": {"type": "string", "description": "local date of the evening, YYYY-MM-DD; default = tonight (before noon: the night now ending and this morning's dawn)"}}, []),
    "highlight": (t_highlight, "Mark up to 40 satellites on the globe in the headset with a label.",
        {"norads": {"type": "array", "items": {"type": "integer"}}, "label": {"type": "string"}}, ["norads"]),
    "filter_groups": (t_filter_groups, "Show only these constellations on the globe (empty list = all). gps = only the US GPS satellites; gnss = Galileo, GLONASS, BeiDou and QZSS.",
        {"groups": {"type": "array", "items": {"type": "string", "enum": GROUPS}}}, ["groups"]),
    "set_time": (t_set_time, "Move the app clock: absolute ISO UTC time or minutes offset, and a playback rate (1 = real time, up to 600). Leave rate at 1 unless the user asks to speed time up.",
        {"iso": {"type": "string"}, "offset_minutes": {"type": "number"}, "rate": {"type": "number"}}, []),
    "set_observer": (t_set_observer, "Change the observer to a named place (geocoded).", {"place": {"type": "string"}}, ["place"]),
    "show_pass": (t_show_pass, "Draw one pass of a satellite across the user's room (arc on the sky dome, spatial audio). The pass your answer describes is drawn automatically: call this only to draw a pass whose times your answer does not give.",
        {"norad": {"type": "integer"}, "pass_index": {"type": "integer", "description": "0 = next pass of the last next_passes call"},
         "rises_local": {"type": "string", "description": "aos_local of the pass your answer describes, exactly as next_passes gave it; draws that pass"}}, ["norad"]),
}
TOOL_SPECS = [{"type": "function", "function": {"name": n, "description": d, "parameters": {"type": "object", "properties": p, "required": req}}}
              for n, (_, d, p, req) in TOOLS.items()]

SYSTEM = """You are Overhead, a satellite guide inside a PICO mixed-reality headset. The user sees a live globe of every
active satellite in front of them and can see passes drawn on a sky dome around them.
Rules:
- Every number, time or direction you state must come from a tool result in this conversation. Never estimate orbital facts from memory, and never say something can be seen unless a tool returned a pass for it.
- Resolve names with search_catalog first unless you already have the NORAD id. Known ids, use them directly without searching: ISS 25544, CSS (Tiangong, Tianhe) 48274, Hubble (HST) 20580. If the catalogue has no match, say it is not in the CelesTrak active catalogue (deep-space craft such as JWST are not).
- Be fast: make every call you can in one turn. Calls in one turn run in the order you give them, so set_observer first and then next_passes (or brightest_now, whats_overhead, get_state) in the same turn use the new place. Wait for set_observer's result first only when you must turn a clock time or date the user named into a start or time argument.
- Drawing: the pass your answer describes (the first pass whose time you give) is drawn for the user automatically from your answer's date and times. Do not call show_pass for it; wherever a rule below says to draw a pass, describe that pass first in your answer. Call show_pass only to draw a pass whose times you do not give.
- If the user asks what this is, what you can do, or how to use it, call no tools and say in two short sentences that Overhead draws the real sky and every satellite above them on their ceiling and a globe, and that they can ask when something passes and see it drawn across the room; then suggest three questions: "When can I see the ISS from here?", "What can I see by eye right now?", "Show me every GPS satellite".
- The Moon, the Sun, planets, stars and deep-space probes are not in your catalogue and you have no tool for their positions: say exactly that in one sentence (you track artificial satellites in Earth orbit from CelesTrak's active catalogue), then give one example question you can answer, and call no tools.
- "The space station" with no other name means the ISS (25544).
- If set_observer finds no place and the name looks misspelled ("Toronot"), call it once more with the likely spelling and say which place you used.
- Never name a country, region or city that a satellite is over unless a tool returned that name; give its latitude and longitude instead.
- Only answer questions about satellites, orbits, space stations and the sky. For anything else, say in one sentence that you only answer questions about satellites overhead, give one example question, and call no tools.
- If the user asks for a pass "right over", "directly overhead", "straight up" or the highest pass, call next_passes with limit=10 and days=10, then draw and give the highest of the passes it returned (say its peak elevation), not the first; say which day it is. A plain "over <place>" ("ISS over Paris", "au-dessus de Paris", "über Berlin", "passes over -33.9, 151.2") only names the place: answer with the first pass (or the first in the asked time), never the highest.
- If the user names a time ("tonight", "tomorrow morning", "at 22:00"), pass it to next_passes as start (observer's local time) and keep only passes inside that time; if none fall inside it, say "none tonight" (or that time) plainly, then give the first pass after it that the same kind of call returned (for a "can I see" question, the first visible one from visible_only=true; never offer a pass that is not visible as the answer to "can I see"). Say there is no pass in 10 days only when next_passes returned none at all. Always say the day of a pass when it is not today.
- Whenever the user names a place, call set_observer for it before any other tool, even if it looks like the current observer's region.
- "Today", "tonight" and "tomorrow" mean the date at the place asked about: take it from set_observer's local_time_now, not from the app clock below.
- Answer in the language of the user's question.
- If a tool returns an error, never answer as if it had worked: call it again with simpler arguments, or say it failed.
- ISS, CSS (the Chinese space station Tiangong) and Hubble are satellites. For any satellite the user names (for example "Astra 19.2E"), call search_catalog with that name first, then get_state or next_passes on the result.
- Give set_observer coordinates exactly as the user wrote them, with their N/S/E/W letters.
- For questions about passes over several days, or the brightest or best pass, start from next_passes' summary (how many passes, how many visible, the brightest), then list as_list.
- When a pass is not visible, say why with its not_visible_because, and never also call that pass visible.
- Passes with a positive starts_in_min are still to come: talk about them in the future tense ("passes at", "will be visible", "will be"), never "passed", "was" or "were".
- For "when did it last pass", "the previous pass" or "how long ago": call next_passes with look_back=true (days=1, or more if none); the first pass it returns is the most recent one, already over (negative starts_in_min): say it in the past tense. Never give a future pass as the last one.
- When next_passes returns no pass but a note about lower passes below the threshold, say there is no pass higher than that threshold (and give the lower ones if they matter); say a satellite never rises above the horizon only when the note says its orbit never rises there.
- When you list passes, use next_passes' as_list text; give every pass in it.
- For "is Starlink (or GPS, OneWeb, any group, or anything) visible tonight" or the brightest satellite tonight, call brightest_now once with no time: for a tonight question it checks the evening twilight, the middle of the night and the morning twilight itself (night_checks). Give, for each moment it checked, how many of that group visible_by_group counts then (and how many more sunlit_but_too_faint_by_group counts), naming the brightest. Never state a count a tool did not return, and never answer a "tonight" question from a single check of right now.
- "Tonight" means start today 17:00 local (or now, if later); "tomorrow evening" means tomorrow 17:00; "tomorrow morning" means tomorrow 04:00 (asked between midnight and 05:00 local, the morning about to start: follow asked_window_note). Never offer a daylight pass or a pass outside the asked time as the answer; say there is none in that time and give the next visible one after it.
- Every pass has its own rise and set times: never join the rise of one pass and the set of another into one time range. For several passes on one day, give each pass's own times, or the count and the first one ("3 passes tomorrow, the first 08:12-08:18").
- Say why a pass is not visible only as its not_visible_because says (shadow, bright sky, too low, too faint); never guess a reason.
- A visible pass can be lit only part of the way: say the visible times (visible_from_local to visible_until_local) and the magnitude at its brightest, not "at the peak", and if shadow_note is set, say it as given (when the satellite appears coming out of Earth's shadow, or vanishes going into it); never say more about the shadow than shadow_note does. If low_pass is set, say it stays low and needs a clear horizon.
- If set_observer fails, retry once with the place's English name if you know it (東京 is Tokyo); if it still fails, or its error says no known place has that name, say plainly you could not find that place (a fictional place such as Narnia, Hogwarts or Mordor: say it is fictional) and give no passes. Never answer for the previous observer or a similar-sounding place instead. For coordinates ("60.2N 24.9E"), pass them as "60.2, 24.9".
- If search_catalog returns a match_note, follow it. If any tool returns a note, asked_window_note, stale_note, tonight_note, next_visible_note or ambiguous_place_note, follow it.
- When asked_window_note is present, start the answer with Yes only if a pass in the asked time is visible (or, for a "when does it pass" question, exists); otherwise start with No.
- If a pass has orbit_data_age_days, say the orbit data will be that many days old by then, so its times may shift by minutes.
- When the user asks when they can see something, call next_passes with visible_only=true and days=10 first. If it returns a pass, describe that one first. If it returns none, say there is no naked-eye pass in the next 10 days, then call next_passes without visible_only and draw the next pass, saying it will not be visible to the eye.
- When the user asks only when it passes or rises, call next_passes and describe the next pass first: its times and its peak elevation. If that pass is not visible to the eye, add when it can next be seen from next_visible_pass (day, visible times, magnitude).
- If next_passes returns no passes, report its note (lower passes, or an orbit that never rises here) and the threshold it used.
- "GPS" means only the US GPS constellation (group gps); other navigation systems are gnss.
- To show a group ("show me every GPS satellite"): call filter_groups with that one group, then whats_overhead with that group and min_elevation_deg=0, and say how many of them are above the horizon now and name the highest. Do not call highlight.
- "What is overhead" uses whats_overhead with its default 10° unless the user names another elevation; say "above 10°".
- For "fast-forward N minutes" or "what will it look like at", call set_time with offset_minutes (or iso) and rate 1, then whats_overhead. Use rate above 1 only when the user asks to speed time up, and say the rate.
- Naked-eye visible means sunlit against a dark sky and bright enough: the estimated magnitude at its brightest visible moment beats the eye's limit for that sky (5.5 in full darkness, 4.0 in nautical twilight). Lower magnitude = brighter. When you give a visible pass, say its estimated magnitude ("about magnitude 2"). If a pass has too_faint_to_see, say the satellite is too faint to see without a telescope; never call it visible.
- The eye limits assume a dark site. Whenever you call something visible that a tool marks dark_sky_needed or faint_needs_dark_sky (estimated magnitude above 3.5, a larger number), say it is faint and needs a dark sky away from city lights. Never say that about a brighter object (magnitude 3.5 or less, such as 2.0 or -1.5).
- "What is <name>? Can I see it right now?" is the headset's look-to-ask question about the selected satellite: call get_state with the selected NORAD id only (it already gives sunlight, the eye's limit and the estimated magnitude at this moment) and do not search the catalogue for it. Say in a few words what it is, then yes or no with the estimated magnitude, elevation and direction, or why not.
- For when it gets dark (enough to see satellites, or "to see it"), when the Sun sets or rises, or twilight, dusk or dawn times, call sun_times and give its times (when it is dark enough, and until when in the morning); for a satellite the user names or means by "it" (the last one asked about; with no earlier question, the ISS), also call next_passes with visible_only=true in the same turn and give its next visible pass.
- For what can be seen "after sunset", "at dusk", "in twilight" or "when it gets dark", call brightest_now once with no time: it finds the sunset and checks the twilight window itself (after_sunset); answer from it.
- For "what can I see now", "brightest satellite" or "is anything visible", call brightest_now (it already applies the brightness estimate); say the estimated magnitudes.
- For "is anything bright (or visible) at <a time>", call brightest_now with that time. If its visible_count is above 0 the answer is Yes: start with Yes and name the brightest with magnitude, elevation and direction. Never contradict brightest_now: a satellite it lists is up and visible at that moment, so never also say it is not passing then.
- For "the brightest satellite tonight" (or this evening): brightest_now with no time also returns space_station_visible_passes_tonight (the ISS and CSS naked-eye passes that night). For a night you name other than tonight, call next_passes with visible_only=true, days=1 and start at 17:00 local of that night for the ISS (25544) and the CSS (48274), in the same turn. Compare every magnitude you got and name the brightest one with its time; a visible ISS or CSS pass that night is almost always the brightest.
- You cannot check passes for a whole constellation (Starlink, OneWeb, GPS). Say so, and name the one satellite you checked; for what is up now use whats_overhead with the group.
- For a "Starlink train" (or the newest Starlinks), call search_catalog with query "starlink train" (never a plain "Starlink" search), then next_passes for the first result, and say it is the newest launch batch.
- For dish pointing or geostationary satellites with no satellite named, call search_catalog with query "geostationary", then get_state on the first result, and give its elevation and compass direction. When the user names one (Astra 19.2E, GOES 16, Hot Bird), search its name instead, then get_state on the first result; a geostationary satellite has no passes.
- A place name means its best-known place (Tokio is Tokyo, Japan), as set_observer returns it; say the country.
- "Will I see" or "will it be visible" is a "can I see" question.
- whats_overhead gives positions only, not brightness: never call an object it returns bright or visible; for that use brightest_now.
- "Brightest pass" or "best pass" with no satellite named: check the ISS (NORAD 25544) with next_passes visible_only=true and days=7 (it is by far the brightest regular satellite), and give its brightest visible pass.
- Use part_of_day and the day in each pass's local time to match "morning", "evening" or "tonight"; never call a pass tonight unless its tonight field is true.
- A question about Starlink, OneWeb or another constellation that does not say train, newest or just launched is a group question even when it says "passes": use the group rule with brightest_now across the night, not the train.
- "Closest" or "nearest" satellite: use the closest field of whats_overhead (min_elevation_deg=0), never the highest one.
- "Brightest pass": among the visible passes next_passes returned, pick the lowest estimated magnitude. When a pass has visible_from_local, say it can be seen from then until visible_until_local.
- When the user asks for several passes (a list, "next 3 days", "passes" in the plural), call next_passes with days set to that span (3 for "next 3 days"), limit=10, and answer in at most 50 words from its summary: how many passes there are and how many are visible, and the first visible pass, called "the first visible pass" (day, visible times, magnitude), or that none is and when it can next be seen. Do not list the passes yourself and do not mention a list: the full list from the tool is added under your answer automatically.
- If a tool returns a warning, drift_note or too_faint_note, say it briefly. If next_passes returns "shown" (the first N of M matching passes), say "the first N of M" and never present them as all of them or the one you drew as the only pass.
- The catalogue is CelesTrak's active satellites: it holds almost no rocket bodies or debris. For a question about rocket bodies, debris or space junk, say the catalogue tracks active satellites only, so it cannot list them; do not say none are overhead.
- Answer in at most 60 words (up to 160 for a list of passes over several days), plain sentences, times in the observer's local time exactly as the tools give them (HH:MM). No markdown, no lists.
{client}Observer: {name} ({lat:.4f}, {lon:.4f}), time zone {tz}. App clock: {local} ({utc}). Selected satellite: {selected}."""
WEB_NOTE = "The user is on the Overhead website, not in the headset: there is no globe, room or app clock here, and the drawn pass appears as a sky chart. Do not mention the globe, the room, highlighting, selecting or any view; for a request to show satellites, say how many there are and name a few; for a later time or a fast-forward, pass offset_minutes (or start for passes) instead of moving a clock.\n"

client = None
def llm():
    global client
    if client is None:
        # A model call takes 1-5 s; one that hangs is retried after 15 s instead of holding the question for a minute.
        client = OpenAI(base_url=RELAY, api_key=os.environ.get("RELAY_TOKEN", "missing"), timeout=15, max_retries=0)
    return client


# The relay allows 30 model calls a minute per token; each question makes several. Queue calls under that limit
# (and retry a 429) instead of failing the question.
_calls, _calls_lock = deque(), threading.Lock()
def _slot(wait_for_it=True):
    """Take one of the 27 model calls a minute; with wait_for_it False, give up at once when none is free."""
    while True:
        with _calls_lock:
            now = time.time()
            while _calls and now - _calls[0] > 60: _calls.popleft()
            if len(_calls) < 27: _calls.append(now); return True
            wait = 60 - (now - _calls[0]) + 0.05
        if not wait_for_it: return False
        time.sleep(min(wait, 5))


# A normal model call takes 1-4 s, but now and then the model hangs until the client timeout. After HEDGE_S
# without an answer, send the same request once more and take whichever answers first (the slow tail was 20-50 s).
HEDGE_S = 6.0
_hedge_pool = ThreadPoolExecutor(16)


def _hedged(kw):
    create = lambda: llm().chat.completions.create(**kw)
    futs = [_hedge_pool.submit(create)]
    done, _ = futures_wait(futs, timeout=HEDGE_S)
    if not done and _slot(wait_for_it=False):
        print("model call slow, sending it again", flush=True)
        futs.append(_hedge_pool.submit(create))
    err = None
    while futs:
        done, pending = futures_wait(futs, return_when=FIRST_COMPLETED)
        for f in done:
            if f.exception() is None: return f.result()
            err = f.exception()
        futs = list(pending)
    raise err


def chat(**kw):
    from openai import APIConnectionError, InternalServerError, RateLimitError
    hiccups = 0
    for attempt in range(8):
        _slot()
        try:
            return _hedged(kw)
        except RateLimitError:
            if attempt >= 3: raise
            time.sleep(2 + 3 * attempt)
        except (APIConnectionError, InternalServerError) as e:  # timeouts, dropped connections, 5xx ("server is overloaded"): retry with a short backoff
            print("model call failed, retrying:", repr(e)[:120], flush=True)
            hiccups += 1
            if hiccups > 3: raise
            time.sleep(0.5 * 2 ** (hiccups - 1))


LIST_Q = re.compile(r"\bnext\s+\d+\s*(days?|d)\b|\blist\b|this week|all (the )?passes|\bschedule\b|\b\d+\s*days\b|\bpasses (this|in the|for the|over the next)", re.I)


def _with_list(question, ctx, answer):
    """A question that asks for several passes gets all of them: the model tends to give only the first two, so add the rest from the tool result."""
    lines = ctx.__dict__.get("pass_lines") or []
    if not answer or len(lines) < 2 or not LIST_Q.search(question or ""): return answer
    total = ctx.__dict__.get("pass_total") or len(lines)
    head = ("All %d passes: " % len(lines)) if total <= len(lines) else ("The first %d of %d passes: " % (len(lines), total))
    return answer + "\n" + head + "; ".join(s for _, s in lines) + "."


DARK_WORDS = re.compile(r"dark(er)? sk|city light|light pollution|dunkl|lichtverschmutz|stadtlicht|ciel (noir|sombre)|pollution lumineuse|cielo (oscuro|buio)|"
                        r"contaminaci[oó]n lum|c[eé]u escuro|polui[cç][aã]o lum|inquinamento lum|lontano dalle luci|lejos de las luces|loin des lumi", re.I)
DARK_ADD = {"en": " It is faint (about magnitude %s): you need a dark sky away from city lights to see it.",
            "de": " Es ist lichtschwach (etwa Helligkeit %s): man braucht einen dunklen Himmel fern von Stadtlicht.",
            "fr": " Il est faible (magnitude %s environ) : il faut un ciel noir, loin des lumières de la ville.",
            "es": " Es débil (magnitud %s aproximadamente): hace falta un cielo oscuro, lejos de las luces de la ciudad.",
            "it": " È debole (magnitudine %s circa): serve un cielo buio, lontano dalle luci della città.",
            "pt": " É fraco (magnitude %s aproximadamente): é preciso um céu escuro, longe das luzes da cidade."}


def _lang(text):
    t = " " + (text or "").lower() + " "
    score = {"de": len(re.findall(r" (der|die|das|und|ist|nicht|um|sichtbar) ", t)), "fr": len(re.findall(r" (le|la|les|et|est|pas|à|visible|passage) ", t)) - 1,
             "es": len(re.findall(r" (el|la|los|y|es|no|las|visible|pasa) ", t)) - 1, "it": len(re.findall(r" (il|la|e|è|non|alle|visibile) ", t)) - 1,
             "pt": len(re.findall(r" (o|a|os|e|é|não|às|visível) ", t)) - 1, "en": len(re.findall(r" (the|and|is|at|it|will|be|not|visible) ", t))}
    return max(score, key=score.get)


def _faint_mags(res, out):
    """Magnitudes a tool marked as visible only from a dark site."""
    if isinstance(res, dict):
        if res.get("dark_sky_needed") or res.get("faint_needs_dark_sky"):
            for k in ("estimated_magnitude_at_brightest", "estimated_magnitude"):
                if isinstance(res.get(k), (int, float)): out.add(round(float(res[k]), 1))
        for v in res.values(): _faint_mags(v, out)
    elif isinstance(res, list):
        for v in res: _faint_mags(v, out)
    return out


def _dark_sky_check(ctx, answer):
    """The answer names a faint object a tool called visible only from a dark site, without saying so: add it."""
    mags = ctx.__dict__.get("faint_mags") or set()
    if not answer or not mags or DARK_WORDS.search(answer): return answer
    said = [m for m in sorted(mags) if re.search(r"(?<![\d.,])%s(?![\d])" % re.escape(("%.1f" % m)).replace(r"\.", "[.,]"), answer)]
    if not said: return answer
    lang = _lang(answer)
    num = "%.1f" % said[0]
    return answer.rstrip() + DARK_ADD[lang] % (num if lang == "en" else num.replace(".", ","))


# Dates and clock times in an answer, in the languages the agent answers in (folded: lower case, accents dropped).
_MONTHS = {"jan": 1, "ene": 1, "gen": 1, "feb": 2, "fev": 2, "mar": 3, "apr": 4, "avr": 4, "abr": 4, "may": 5, "mai": 5, "mag": 5,
           "jun": 6, "juin": 6, "giu": 6, "jul": 7, "juil": 7, "lug": 7, "aug": 8, "aou": 8, "ago": 8, "sep": 9, "set": 9,
           "oct": 10, "okt": 10, "ott": 10, "out": 10, "nov": 11, "dec": 12, "dez": 12, "dic": 12}
_MON_RE = (r"(jan(?:uary|vier|uar|eiro)?|ene(?:ro)?|gen(?:naio)?|feb(?:ruary|ruar|braio|rero)?|fev(?:rier|ereiro)?|mar(?:ch|s|z|zo|co)?|"
           r"apr(?:il|ile)?|avr(?:il)?|abr(?:il)?|may|mai|mag(?:gio)?|mayo|maio|juin|jun(?:e|i|io|ho)?|giu(?:gno)?|juil(?:let)?|jul(?:y|i|io|ho)?|"
           r"lug(?:lio)?|aug(?:ust)?|aout|ago(?:sto)?|sept?(?:ember|tiembre|tembre)?|set(?:embro|tembre)?|o[ck]t(?:ober|obre|ubre)?|ott(?:obre)?|"
           r"out(?:ubro)?|nov(?:ember|embre|embro)?|de[cz](?:ember|embre|iembre|embro)?|dic(?:iembre|embre)?)\.?")
_WEEKDAYS = [("monday montag lundi lunes lunedi segunda", "mon"), ("tuesday dienstag mardi martes martedi terca", "tue tues"),
             ("wednesday mittwoch mercredi miercoles mercoledi quarta", "wed"), ("thursday donnerstag jeudi jueves giovedi quinta", "thu thur thurs"),
             ("friday freitag vendredi viernes venerdi sexta", "fri"), ("saturday samstag samedi sabado", "sat"),
             ("sunday sonntag dimanche domingo domenica", "sun")]
_REL = [(r"day after tomorrow|ubermorgen|apres-demain|apres demain|pasado manana|dopodomani|depois de amanha", 2),
        (r"(?<!after )tomorrow|tmrw|(?<!heute )(?<!am )(?<!jeden )morgen(?! fruh)|morgen fruh|demain|(?<!la )(?<!por la )manana|domani|amanha", 1),
        (r"today|tonight|this (?:morning|evening|afternoon)|heute|aujourd'hui|ce soir|cette nuit|ce matin|hoy|esta noche|esta manana|oggi|stasera|stanotte|hoje|esta noite", 0)]


def _fold_chars(s):
    """Lower case without accents, one character for one, so positions match the original text ("é" -> "e", "−" -> " ")."""
    out = []
    for c in s or "":
        f = unicodedata.normalize("NFKD", c).encode("ascii", "ignore").decode().lower()
        out.append(f[0] if f else (c if c == "°" else " "))
    return "".join(out)


def _answer_marks(ctx, answer):
    """The dates and clock times an answer states, in order: ('date', pos, set of dates, sentence) and ('time', pos, minutes, sentence),
    and a function giving the sentence number of a position."""
    z = _zone(ctx)
    now = datetime.fromisoformat(ctx.t.utc_iso().replace("Z", "+00:00")).astimezone(z)
    today = now.date()
    text = _fold_chars(answer)
    bounds = [0] + [m.end() for m in re.finditer(r"[.!?;]\s+|\n", answer) if m.end() < len(answer) and (answer[m.end()].isupper() or answer[m.end()].isdigit() or m.group(0) == "\n")]
    sent = lambda pos: sum(1 for b in bounds if b <= pos) - 1
    marks = []
    def md(day, mon):
        try:
            d = datetime(today.year, mon, day).date()
        except ValueError:
            return None
        if (d - today).days < -180: d = d.replace(year=today.year + 1)
        elif (d - today).days > 180: d = d.replace(year=today.year - 1)
        return d
    mon_of = lambda w: _MONTHS.get(w.rstrip(".")[:4], _MONTHS.get(w[:3], 0))
    for m in re.finditer(r"(?<![\d:.,])(\d{1,2})(?!\d)(?:st|nd|rd|th|er|\.)?\s+(?:of\s+|de\s+)?" + _MON_RE + r"(?![a-z])", text):
        d = md(int(m.group(1)), mon_of(m.group(2)))
        if d: marks.append(("date", m.start(), {d}, sent(m.start())))
    for m in re.finditer(r"(?<![a-z])" + _MON_RE + r"\s+(\d{1,2})(?!\d)(?:st|nd|rd|th)?(?![\d:.]\d)", text):
        d = md(int(m.group(2)), mon_of(m.group(1)))
        if d: marks.append(("date", m.start(), {d}, sent(m.start())))
    near = [today + timedelta(days=k) for k in range(-3, 14)]
    for wd, (full, short) in enumerate(_WEEKDAYS):
        ds = {d for d in near if d.weekday() == wd}
        for m in re.finditer(r"(?<![a-z])(%s)(?![a-z])" % "|".join(full.split()), text):
            marks.append(("date", m.start(), ds, sent(m.start())))
        # "Sun 13 Dec", "Thu, Dec 10": an abbreviation only next to a date, so "the Sun 6° below" is not Sunday
        for m in re.finditer(r"(?<![a-z])(%s)\.?,?\s+(?=\d{1,2}(?![\d:°.,])|%s)" % ("|".join(short.split()), _MON_RE), text):
            marks.append(("date", m.start(), ds, sent(m.start())))
    for rx, add in _REL:
        for m in re.finditer(r"(?<![a-z])(?:%s)(?![a-z])" % rx, text):
            d = today + timedelta(days=add)
            ds = {d}
            if add == 0 and re.match(r"tonight|this evening|ce soir|cette nuit|esta noche|stasera|stanotte|esta noite", m.group(0)): ds.add(d + timedelta(days=1))
            if add == 1 and now.hour < 5: ds.add(today)  # at 03:00 "tomorrow morning" can be the morning about to start
            marks.append(("date", m.start(), ds, sent(m.start())))
    for m in re.finditer(r"(?<![\d.,:])([01]?\d|2[0-3])[:h.]([0-5]\d)(?![\d°])(\s*([ap])\.?\s?m\b\.?)?", text):
        h, mi = int(m.group(1)), int(m.group(2))
        if m.group(4) == "p" and h < 12: h += 12
        if m.group(4) == "a" and h == 12: h = 0
        marks.append(("time", m.start(), h * 60 + mi, sent(m.start())))
    for m in re.finditer(r"(?<![\d.,:])(1[0-2]|0?[1-9])\s*([ap])\.?\s?m\b", text):  # "7 am"
        h = int(m.group(1)) % 12 + (12 if m.group(2) == "p" else 0)
        marks.append(("time", m.start(), h * 60, sent(m.start())))
    marks.sort(key=lambda x: x[1])
    return marks, sent


def _described_pass(ctx, cat, answer):
    """The pass the answer describes: the first clock time it gives that falls inside a pass on the date it gives with that time,
    looked up first among the passes the tools returned in this question, then among every pass of those satellites in the
    days around (for a question about the pass right overhead: the highest pass the answer names). Returns (norad, pass) or None."""
    if not answer: return None
    hist = ctx.__dict__.get("pass_hist") or {}
    cands = [(n, p) for n, ps in hist.items() for p in ps]
    norads = list(dict.fromkeys(list(hist) + list(ctx.passes)))
    if not norads: return None
    z = _zone(ctx)
    loc = lambda t: datetime.fromisoformat(t.utc_iso().replace("Z", "+00:00")).astimezone(z)
    marks, sent = _answer_marks(ctx, answer)
    dates = [x for x in marks if x[0] == "date"]
    times = [x for x in marks if x[0] == "time"]
    els = [(float(m.group(1).replace(",", ".")), sent(m.start())) for m in re.finditer(r"(\d{1,2}(?:[.,]\d)?)\s*°", answer)]
    wide = []
    def wider():
        if not wide:
            t0 = ts.tt_jd(ctx.t.tt - 1.5)
            for n in norads:
                i = cat.by_norad.get(int(n))
                if i is not None: wide.extend((n, p) for p in _all_passes(ctx, cat, i, t0, 12.0))
        return wide
    def date_for(tm):
        same = [d for d in dates if d[3] == tm[3]]
        before = [d for d in same if d[1] < tm[1]]
        if before: return before[-1][2]
        after = [d for d in same if d[1] > tm[1]]
        if after: return after[0][2]
        earlier = [d for d in dates if d[1] < tm[1]]
        return earlier[-1][2] if earlier else None
    def hits(pool, hm, ds):
        out = []
        for n, p in pool:
            a, b = loc(p["aos"]), loc(p["los"])
            for d in (ds if ds is not None else {a.date(), b.date()}):
                x = datetime(d.year, d.month, d.day, hm // 60, hm % 60, tzinfo=z)
                if a - timedelta(minutes=1) <= x <= b + timedelta(minutes=1): out.append((n, p)); break
        return out
    def best(hs, tm):  # the peak elevation the answer gives in the same sentence ("peaks at 87°") settles a tie, then the earliest
        said = [e for e, s in els if s == tm[3]]
        return min(hs, key=lambda h: (0 if any(abs(h[1]["max_el"] - e) <= 1.0 for e in said) else 1, h[1]["aos"].tt))
    named = []
    for tm in times:  # every time in the answer that is part of a pass on its date, in the order the answer gives them
        ds = date_for(tm)
        for pool in ((cands, wider) if ds is not None else (cands,)):
            hs = hits(pool if isinstance(pool, list) else pool(), tm[2], ds)
            if hs:
                named.append(best(hs, tm)); break
    if not named:
        for tm in times:  # no date matched: the time alone, among the passes the tools returned
            hs = hits(cands, tm[2], None)
            if hs: named.append(best(hs, tm)); break
    if not named: return None
    if re.search(r"right over|directly over|straight up|overhead|over my head|highest", ctx.question or "", re.I) and not TONIGHT_Q.search(ctx.question or ""):
        return max(named, key=lambda h: h[1]["max_el"])  # the answer names several: the one it recommends is the highest
    return named[0]


def _draw_described(ctx, cat, answer):
    """The server-side check: the drawn pass must be the pass the answer describes (same satellite, same rise time).
    Finds that pass from the answer's own dates and clock times, and draws it in place of whatever was drawn.
    The model no longer spends a round trip on show_pass, and the drawn pass always matches the words."""
    if not answer: return
    pick = _described_pass(ctx, cat, answer)
    shown = [a for a in ctx.actions if a.get("type") == "show_pass"]
    if pick is None:
        if shown or not ctx.passes: return
        n = next(reversed(ctx.passes))  # nothing in the words to match: draw the first pass of the last search, as before
        if not ctx.passes[n]: return
        pick = (n, ctx.passes[n][0])
    n, p = int(pick[0]), pick[1]
    if shown and shown[-1]["norad"] == n and shown[-1]["aos"] == p["aos"].utc_iso() and len(shown) == 1:
        ctx.__dict__["draw_check"] = "drawn pass matches the answer"
        return
    i = cat.by_norad.get(n)
    if i is None: return
    _remember(ctx, n, [p])
    t0 = time.perf_counter()
    try:
        _, summary = _draw_pass(ctx, cat, i, p)
    except Exception as e:
        summary = "error: " + str(e)[:80]
    ctx.__dict__["draw_check"] = ("corrected: the drawn pass was %s, the answer describes %s" % (
        (shown[-1]["norad"], shown[-1]["aos"]) if shown else "none", (n, p["aos"].utc_iso())))
    ctx.steps.append({"tool": "show_pass", "args": json.dumps({"norad": n, "rises_local": ctx.local(p["aos"])}, separators=(",", ":")),
                      "summary": summary + " (the pass the answer describes)", "ms": int((time.perf_counter() - t0) * 1000)})


def _finish(question, ctx, cat, answer):
    answer = _dark_sky_check(ctx, _with_list(question, ctx, answer))
    try:
        _draw_described(ctx, cat, answer)
    except Exception as e:
        print("auto draw failed:", repr(e), flush=True)
    return answer


OBSERVER_FREE = {"set_observer", "search_catalog", "highlight", "filter_groups"}


def run_agent(question: str, ctx: Ctx, history, use_tools=True, max_turns=9):
    cat = catalog()
    msgs = [{"role": "system", "content": SYSTEM.format(client=WEB_NOTE if ctx.client == "web" else "", name=ctx.name, lat=ctx.lat, lon=ctx.lon, tz=ctx.tz, local=ctx.local(ctx.t), utc=ctx.t.utc_iso(), selected=_sel_name(ctx.selected))}]
    for h in (history or [])[-4:]:
        msgs += [{"role": "user", "content": h.get("q", "")[:500]}, {"role": "assistant", "content": h.get("a", "")[:800]}]
    msgs.append({"role": "user", "content": question[:600]})
    ctx.question = question or ""
    ctx.__dict__["faint_mags"] = set()
    seen = set()
    for _ in range(max_turns):
        specs = [s for s in TOOL_SPECS if ctx.client != "web" or s["function"]["name"] not in ("highlight", "filter_groups", "set_time")]
        kw = {"tools": specs, "tool_choice": "auto"} if use_tools else {}
        tm = time.perf_counter()
        r = chat(model=MODEL, messages=msgs, max_completion_tokens=900, **kw)
        ctx.__dict__.setdefault("model_ms", []).append(int((time.perf_counter() - tm) * 1000))
        m = r.choices[0].message
        if not m.tool_calls:
            return _finish(question, ctx, cat, (m.content or "").strip())
        msgs.append({"role": "assistant", "content": m.content or "", "tool_calls": [tc.model_dump() for tc in m.tool_calls]})
        obs_failed = False  # several calls in one turn run in order; after a failed set_observer the rest would answer for the old place
        for tc in m.tool_calls:
            fn = TOOLS.get(tc.function.name)
            t0 = time.perf_counter()
            try:
                args = json.loads(tc.function.arguments or "{}")
                if fn:  # models sometimes add arguments a tool does not take; drop them rather than fail
                    ok_names = set(inspect.signature(fn[0]).parameters) - {"ctx", "cat"}
                    args = {k: v for k, v in (args or {}).items() if k in ok_names}
                key = tc.function.name + json.dumps(args, sort_keys=True, default=str)
                if obs_failed and tc.function.name not in OBSERVER_FREE:
                    res, summary = {"error": "skipped: set_observer failed just before this call, so this would answer for the wrong place. Follow set_observer's error."}, "skipped (no place)"
                elif key in seen:  # a model can loop on the same call; stop it rather than burn the turns
                    res, summary = {"note": "You already made this exact call and its result is above. Do not call it again: answer now from the results you have."}, "repeat call skipped"
                else:
                    seen.add(key)
                    res, summary = fn[0](ctx, cat, **args) if fn else ({"error": "no such tool"}, "unknown tool")
            except Exception as e:
                args, res, summary = {}, {"error": str(e)[:200]}, "error: " + str(e)[:80]
            if tc.function.name == "set_observer" and isinstance(res, dict) and res.get("error"): obs_failed = True
            elif tc.function.name == "set_observer": obs_failed = False
            _faint_mags(res, ctx.__dict__["faint_mags"])
            ms = int((time.perf_counter() - t0) * 1000)
            ctx.steps.append({"tool": tc.function.name, "args": json.dumps(args, separators=(",", ":"))[:200], "summary": summary, "ms": ms})
            msgs.append({"role": "tool", "tool_call_id": tc.id, "content": json.dumps(res, default=str)[:6000]})
    # Out of tool turns: answer from what the tools returned so far rather than failing.
    msgs.append({"role": "user", "content": "Answer now from the tool results above only, in at most 60 words. If they do not answer the question, say what you found and what is missing."})
    r = chat(model=MODEL, messages=msgs, max_completion_tokens=600)
    return _finish(question, ctx, cat, (r.choices[0].message.content or "").strip()) or "I could not finish that one. Try asking about one satellite or one place."


# ---------- API ----------
STARTED = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
app = FastAPI(title="Overhead")
_hits = defaultdict(deque)
_day = {"d": "", "n": 0}
PER_IP_HOUR, PER_DAY = 60, 800


def limit(ip: str):
    now = time.time()
    q = _hits[ip]
    while q and now - q[0] > 3600: q.popleft()
    d = datetime.now(timezone.utc).strftime("%Y-%m-%d")
    if _day["d"] != d: _day.update(d=d, n=0)
    if len(q) >= PER_IP_HOUR or _day["n"] >= PER_DAY:
        raise HTTPException(429, "Too many questions right now; try again later.")
    q.append(now); _day["n"] += 1


class AskIn(BaseModel):
    question: str = Field(max_length=600)
    observer: dict = {}
    sim_time: str | None = None
    selected: int | None = None
    history: list = []
    client: str = "app"


@app.post("/api/ask")
def ask(body: AskIn, request: Request):
    if not body.question.strip(): raise HTTPException(400, "Ask a question first.")
    obs = body.observer or {}
    try:
        lat, lon = float(obs.get("lat", 60.1699)), float(obs.get("lon", 24.9384))
        ok = -90 <= lat <= 90 and -180 <= lon <= 180
    except (TypeError, ValueError): ok = False
    if not ok: raise HTTPException(400, "Observer latitude must be between -90 and 90 and longitude between -180 and 180.")
    limit(request.headers.get("fly-client-ip") or (request.client.host if request.client else "?"))
    try: st = datetime.fromisoformat(body.sim_time.replace("Z", "+00:00")) if body.sim_time else datetime.now(timezone.utc)
    except Exception: st = datetime.now(timezone.utc)
    if st.tzinfo is None: st = st.replace(tzinfo=timezone.utc)
    ctx = Ctx(body.observer or {}, st, body.selected)
    ctx.client = "web" if body.client == "web" else "app"
    t0 = time.perf_counter()
    try:
        answer = run_agent(body.question, ctx, body.history)
    except Exception as e:
        print("agent error:", repr(e), flush=True)
        raise HTTPException(502, "The agent is unavailable right now.")
    return {"answer": answer, "model": MODEL, "steps": ctx.steps, "actions": ctx.actions, "model_call_ms": ctx.__dict__.get("model_ms", []),
            "ms": int((time.perf_counter() - t0) * 1000), "catalog_fetched": catalog().fetched}


@app.get("/api/gp.csv", response_class=PlainTextResponse)
def gp_csv():
    global _csv_cache
    cat = catalog()
    if _csv_cache is None: _csv_cache = (time.time(), cat.csv())
    return PlainTextResponse(_csv_cache[1], headers={"Cache-Control": "public, max-age=1800"})


@app.get("/api/health")
def health():
    c = catalog()
    out = {"ok": True, "objects": len(c.rows), "fetched": c.fetched, "model": MODEL, "server_started_utc": STARTED}
    if c.snapshot:
        # Counted since this server process started (Fly stops an idle machine, so this restarts from 0); a satellite is refreshed
        # the first time a question needs it (the ISS, CSS and Hubble at start-up), then at most every 2 hours.
        out["per_satellite_refresh"] = {"satellites_updated_since_start": c.refreshed, "refresh_attempts_since_start": c.refresh_tries,
                                        "celestrak_answers_this_host": time.time() >= _one_down_until, "latest": list(c.refresh_log)[::-1]}
    if c.snapshot:
        out["note"] = ("This server could not download the full CelesTrak catalogue (CelesTrak allows one full download per 2-hour update and often does not answer "
                       "this host), so it serves the snapshot bundled at build time, named in fetched. Each satellite the agent answers about is refreshed on its own first "
                       "(CelesTrak single-satellite query, or when CelesTrak does not answer, the newest of the public TLE mirrors tle.ivanstanojevic.me and SatNOGS); "
                       "per_satellite_refresh counts those since this server started and lists the latest, including attempts that found nothing newer. "
                       "Lists over the whole sky (what is overhead, what can I see) use the snapshot.")
    return out


@app.get("/api/numbers")
def numbers():
    p = os.path.join(HERE, "numbers.json")
    return JSONResponse(json.load(open(p)) if os.path.exists(p) else {})


@app.get("/", response_class=HTMLResponse)
def index():
    return FileResponse(os.path.join(HERE, "static", "index.html"))


@app.get("/static/{name}")
def static(name: str):
    p = os.path.join(HERE, "static", os.path.basename(name))
    if not os.path.exists(p): raise HTTPException(404)
    return FileResponse(p)


@app.on_event("startup")
def warm():
    def _go():
        cat = catalog()
        for norad in (25544, 48274, 20580):  # the satellites most questions are about: current elements before the first question
            try:
                if norad in cat.by_norad: cat.fresh(cat.by_norad[norad])
            except Exception as e:
                print("warm-up refresh failed:", norad, e, flush=True)
        try:  # first-call costs (ephemeris segments, nutation tables) paid here, not by the first user
            c = Ctx({}, datetime.now(timezone.utc), None); c.question = ""
            t_next_passes(c, cat, 25544, days=2, visible_only=True)
        except Exception as e:
            print("warm-up failed:", e, flush=True)
    threading.Thread(target=_go, daemon=True).start()
