"""Scores the app's brightness model on measured magnitudes it never saw.

Test set: eval/data/mmt_heldout.csv, 260 apparent magnitudes of 54 objects measured by the Mini-MegaTORTORA
wide-field camera on 2026-11-26 (picked mechanically before any model was run; see eval/data/MMT_SOURCES.md).
Geometry: SGP4 on CelesTrak elements (cached in eval/data/gp_heldout.json), the same low-precision Sun and the
same formula as the app (orbit/Brightness.kt):  m = m1000 + 5 log10(range/1000 km) - 2.5 log10(F(phase)),
F = (pi - a) cos a + sin a.
Compared with:
  v1   the submitted app: "sunlit, dark sky and closer than 2000 km" means visible to the eye (no magnitude);
  flat the same range and phase physics with one m1000 for every object, fitted on this test set itself
       (an oracle constant, the strongest one-number baseline).
Run anywhere with network access: python3 eval/brightness_eval.py  (writes eval/brightness_report.json)
"""
import csv, json, math, os, statistics, sys, urllib.request
from datetime import datetime, timezone

try:
    from sgp4.api import Satrec, jday
except ImportError:  # install next to the script so it imports whatever the site setup
    deps = os.path.join(os.path.expanduser("~"), ".overhead-eval-deps")
    os.system(sys.executable + " -m pip install -q --target " + deps + " sgp4")
    sys.path.insert(0, deps)
    from sgp4.api import Satrec, jday
from sgp4 import omm

HERE = os.path.dirname(os.path.abspath(__file__))
TEST = os.path.join(HERE, "data", "mmt_heldout.csv")
META = os.path.join(HERE, "data", "mmt_heldout_meta.csv")
TLE = os.path.join(HERE, "data", "gp_heldout.json")
MAG = os.path.join(HERE, "..", "android", "app", "src", "main", "assets", "mag.csv")
OUT = os.path.join(HERE, "brightness_report.json")
UNSEEN = os.path.join(HERE, "data", "mag_unseen.csv")
EYE = 5.5          # naked-eye limit under a dark sky, as in the app
V1_RANGE = 2000.0  # km, the submitted app's rule
RE = 6378.137

def load_tles(ids):
    """CelesTrak GP elements as OMM JSON (six-digit catalogue numbers do not fit in a TLE), cached for reruns."""
    els = json.load(open(TLE)) if os.path.exists(TLE) else {}
    missing = [n for n in ids if str(n) not in els]
    for n in missing:
        url = "https://celestrak.org/NORAD/elements/gp.php?CATNR=%d&FORMAT=JSON" % n
        try:
            j = json.loads(urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "overhead-eval"}), timeout=60).read().decode())
            if j: els[str(n)] = j[0]
        except Exception as ex:
            print("no elements for", n, ex, file=sys.stderr)
    if missing:
        json.dump(els, open(TLE, "w"), indent=0)
    out = {}
    for k, f in els.items():
        s = Satrec(); omm.initialize(s, f); out[int(k)] = s
    return out

def gmst(jd):  # radians, IAU 1982 (as in Vallado / the app's Sgp4.gstime)
    t = (jd - 2451545.0) / 36525.0
    g = -6.2e-6 * t ** 3 + 0.093104 * t ** 2 + (876600.0 * 3600 + 8640184.812866) * t + 67310.54841
    return math.radians((g % 86400) / 240.0) % (2 * math.pi)

def sun_dir(jd):  # unit vector, mean equator of date (the app's Astro.sunDir)
    n = jd - 2451545.0
    L = math.radians(280.460 + 0.9856474 * n); g = math.radians(357.528 + 0.9856003 * n)
    lam = L + math.radians(1.915) * math.sin(g) + math.radians(0.020) * math.sin(2 * g)
    eps = math.radians(23.439 - 0.0000004 * n)
    return (math.cos(lam), math.cos(eps) * math.sin(lam), math.sin(eps) * math.sin(lam))

def ecef_obs(lat, lon, h_km):
    a, f = 6378.137, 1 / 298.257223563
    e2 = f * (2 - f); la, lo = math.radians(lat), math.radians(lon)
    N = a / math.sqrt(1 - e2 * math.sin(la) ** 2)
    return ((N + h_km) * math.cos(la) * math.cos(lo), (N + h_km) * math.cos(la) * math.sin(lo), (N * (1 - e2) + h_km) * math.sin(la))

def rot(v, g):
    c, s = math.cos(g), math.sin(g)
    return (c * v[0] + s * v[1], -s * v[0] + c * v[1], v[2])

def sunlit(r, s):
    d = r[0] * s[0] + r[1] * s[1] + r[2] * s[2]
    if d > 0: return True
    p = [r[i] - d * s[i] for i in range(3)]
    return math.sqrt(sum(x * x for x in p)) > RE

def phase_f(cosa):
    a = math.acos(max(-1.0, min(1.0, cosa)))
    return max(1e-4, (math.pi - a) * math.cos(a) + math.sin(a))

def main():
    m1000 = {}; kind = {}
    for r in csv.DictReader(open(MAG)):
        m1000[int(r["norad"])] = float(r["m1000"]); kind[int(r["norad"])] = r["kind"]
    unseen = {}
    if os.path.exists(UNSEEN):
        for r in csv.DictReader(open(UNSEEN)): unseen[int(r["norad"])] = float(r["m1000"])
    meta = {(r["norad"], r["utc_iso"]): r for r in csv.DictReader(open(META))}
    rows = list(csv.DictReader(open(TEST)))
    ids = sorted({int(r["norad"]) for r in rows})
    tles = load_tles(ids)
    pts = []
    for r in rows:
        n = int(r["norad"])
        if n not in tles: continue
        sat = tles[n]
        t = datetime.strptime(r["utc_iso"].rstrip("Z"), "%Y-%m-%dT%H:%M:%S.%f").replace(tzinfo=timezone.utc)
        jd, fr = jday(t.year, t.month, t.day, t.hour, t.minute, t.second + t.microsecond / 1e6)
        e, pos, _ = sat.sgp4(jd, fr)
        if e != 0: continue
        g = gmst(jd + fr); s = sun_dir(jd + fr)
        pe = rot(pos, g); se = rot(s, g)
        o = ecef_obs(float(r["site_lat_deg"]), float(r["site_lon_deg"]), float(r["site_height_m"]) / 1000)
        d = [o[i] - pe[i] for i in range(3)]; rng = math.sqrt(sum(x * x for x in d))
        cosa = sum(d[i] * se[i] for i in range(3)) / rng
        geo = 5 * math.log10(rng / 1000) - 2.5 * math.log10(phase_f(cosa))
        k = meta.get((r["norad"], r["utc_iso"]), {})
        pts.append(dict(norad=n, mag=float(r["mag"]), geo=geo, rng=rng, lit=sunlit(pos, s), cls=k.get("object_class", "?"),
                        m1000=m1000.get(n, 8.0), kind=kind.get(n, "none"), m1000u=unseen.get(n, m1000.get(n, 8.0))))
    # oracle constant: the single m1000 that best fits the test set (median minimises absolute error)
    flat = statistics.median(p["mag"] - p["geo"] for p in pts)
    def score(pred):
        err = [pred(p) - p["mag"] for p in pts]
        tp = sum(1 for p in pts if pred(p) <= EYE and p["mag"] <= EYE); fp = sum(1 for p in pts if pred(p) <= EYE and p["mag"] > EYE)
        fn = sum(1 for p in pts if pred(p) > EYE and p["mag"] <= EYE); tn = len(pts) - tp - fp - fn
        return dict(mae=round(statistics.mean(abs(x) for x in err), 3), median_abs=round(statistics.median(abs(x) for x in err), 3),
                    bias=round(statistics.mean(err), 3), within_1mag=round(sum(1 for x in err if abs(x) <= 1) / len(err), 3),
                    eye_accuracy=round((tp + tn) / len(pts), 3), eye_tp=tp, eye_fp=fp, eye_fn=fn, eye_tn=tn)
    model = score(lambda p: p["m1000"] + p["geo"])
    flat_s = score(lambda p: flat + p["geo"])
    unseen_s = score(lambda p: p["m1000u"] + p["geo"]) if unseen else None
    v1 = [p["lit"] and p["rng"] <= V1_RANGE for p in pts]
    truth = [p["mag"] <= EYE for p in pts]
    v1_acc = sum(1 for a, b in zip(v1, truth) if a == b) / len(pts)
    v1_fp = sum(1 for a, b in zip(v1, truth) if a and not b); v1_fn = sum(1 for a, b in zip(v1, truth) if b and not a)
    # Bootstrap over objects (rows of one object move together), 2000 resamples, fixed seed.
    import random
    rnd = random.Random(7)
    objs = sorted({p["norad"] for p in pts}); by_obj = {o: [p for p in pts if p["norad"] == o] for o in objs}
    def diffs(sample):
        q = [p for o in sample for p in by_obj[o]]
        mae_m = statistics.mean(abs(p["m1000"] + p["geo"] - p["mag"]) for p in q)
        mae_f = statistics.mean(abs(flat + p["geo"] - p["mag"]) for p in q)
        acc_m = statistics.mean(1.0 if ((p["m1000"] + p["geo"] <= EYE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        acc_v1 = statistics.mean(1.0 if ((p["lit"] and p["rng"] <= V1_RANGE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        acc_f = statistics.mean(1.0 if ((flat + p["geo"] <= EYE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        mae_u = statistics.mean(abs(p["m1000u"] + p["geo"] - p["mag"]) for p in q)
        acc_u = statistics.mean(1.0 if ((p["m1000u"] + p["geo"] <= EYE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        return mae_f - mae_m, acc_m - acc_v1, acc_m - acc_f, mae_f - mae_u, acc_u - acc_v1
    bs = [diffs([rnd.choice(objs) for _ in objs]) for _ in range(2000)]
    ci = lambda k: [round(sorted(b[k] for b in bs)[50], 3), round(sorted(b[k] for b in bs)[1949], 3)]
    bootstrap = {"mae_gain_vs_flat": ci(0), "eye_accuracy_gain_vs_v1": ci(1), "eye_accuracy_gain_vs_flat": ci(2),
                 "unseen_mae_gain_vs_flat": ci(3), "unseen_eye_accuracy_gain_vs_v1": ci(4),
                 "method": "95% interval, 2000 resamples of the test objects"}
    by_cls = {}
    for c in sorted({p["cls"] for p in pts}):
        q = [p for p in pts if p["cls"] == c]
        by_cls[c] = dict(n=len(q), mae=round(statistics.mean(abs(p["m1000"] + p["geo"] - p["mag"]) for p in q), 3))
    # Payloads only (no rocket bodies or debris): the kind of object the app and agent talk about. The flat baseline is
    # refitted on this subset so it stays the strongest constant guess.
    pay = [p for p in pts if p["cls"] not in ("rocket_body", "debris")]
    flat_p = statistics.median(p["mag"] - p["geo"] for p in pay)
    def sc_sub(q, pred):
        err = [pred(p) - p["mag"] for p in q]
        acc = statistics.mean(1.0 if ((pred(p) <= EYE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        return dict(mae=round(statistics.mean(abs(x) for x in err), 3), eye_accuracy=round(acc, 3))
    pobjs = sorted({p["norad"] for p in pay}); pby = {o: [p for p in pay if p["norad"] == o] for o in pobjs}
    def pdiff(sample):
        q = [p for o in sample for p in pby[o]]
        mm = statistics.mean(abs(p["m1000"] + p["geo"] - p["mag"]) for p in q)
        mf = statistics.mean(abs(flat_p + p["geo"] - p["mag"]) for p in q)
        am = statistics.mean(1.0 if ((p["m1000"] + p["geo"] <= EYE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        av = statistics.mean(1.0 if ((p["lit"] and p["rng"] <= V1_RANGE) == (p["mag"] <= EYE)) else 0.0 for p in q)
        return mf - mm, am - av
    rnd2 = random.Random(11)
    pbs = [pdiff([rnd2.choice(pobjs) for _ in pobjs]) for _ in range(2000)]
    pci = lambda k: [round(sorted(b[k] for b in pbs)[50], 3), round(sorted(b[k] for b in pbs)[1949], 3)]
    payloads = dict(rows=len(pay), objects=len(pobjs), model=sc_sub(pay, lambda p: p["m1000"] + p["geo"]),
                    flat=sc_sub(pay, lambda p: flat_p + p["geo"]), flat_oracle_m1000=round(flat_p, 2),
                    v1_eye_accuracy=round(statistics.mean(1.0 if ((p["lit"] and p["rng"] <= V1_RANGE) == (p["mag"] <= EYE)) else 0.0 for p in pay), 3),
                    bootstrap={"mae_gain_vs_flat": pci(0), "eye_accuracy_gain_vs_v1": pci(1)},
                    note="no ISS or Tiangong in the test night; their m1000 comes from published values (eval/make_magnitudes.py)")
    rep = dict(test_rows=len(pts), test_objects=len({p["norad"] for p in pts}), eye_limit=EYE,
               measured_visible=sum(truth), model=model, model_unseen=unseen_s, flat_oracle_m1000=round(flat, 2), flat=flat_s,
               v1=dict(eye_accuracy=round(v1_acc, 3), eye_fp=v1_fp, eye_fn=v1_fn, rule="sunlit and range <= 2000 km"),
               geometry_sunlit=sum(1 for p in pts if p["lit"]), by_class=by_cls, bootstrap=bootstrap, payloads_only=payloads,
               tle_epochs="CelesTrak GP current at run time; measurements 2026-11-26", source="eval/data/MMT_SOURCES.md")
    json.dump(rep, open(OUT, "w"), indent=1)
    print(json.dumps(rep, indent=1))

if __name__ == "__main__":
    main()
