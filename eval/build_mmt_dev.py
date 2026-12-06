#!/usr/bin/env python3
"""Build a DEV (calibration) set of MMT-9 standard magnitudes from tracks BEFORE the held-out test night.

Run with python3 -I. Stages (resumable; state lives in OUT/state/):
  search  - one POST name-search per class keyword on http://mmt.favor2.info/satellites (returns all matches with
            internal id, NORAD, name, type, launch, latest-track date, ntracks); saved as compact JSON.
  select  - choose objects: the 54 held-out NORAD ids first, then a broad class sample (recently observed first).
  fetch   - per object: satellite page (track list) -> pick most recent tracks starting before 2026-11-26T00:00Z
            -> download each track, keep Filter=Clear & Penumbra=0 samples, per-track median StdMag; raw file deleted.
  build   - write mmt_stdmag_dev.csv (+ mmt_stdmag_dev_meta.csv).
Politeness: one request at a time, 0.4-0.8 s apart, hard cap on total requests.
"""
import sys, os, re, json, time, random, csv, statistics as st, datetime as dt, urllib.request, urllib.parse, html

OUT = os.path.dirname(os.path.abspath(__file__))
EVAL = os.path.dirname(OUT)
STATE = OUT + '/state'
RAW = OUT + '/raw'
BASE = 'http://mmt.favor2.info'
LIST_URL = BASE + '/satellites'
UA = 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36'
CUTOFF = dt.datetime(2026, 11, 26, 0, 0, 0)   # HARD RULE: nothing starting on/after this (UTC)
MAX_REQ = 2900
os.makedirs(STATE, exist_ok=True); os.makedirs(RAW, exist_ok=True)

_reqfile = STATE + '/request_count.txt'
def nreq():
    return int(open(_reqfile).read()) if os.path.exists(_reqfile) else 0
def fetch(url, referer, data=None, tries=3):
    n = nreq()
    if n >= MAX_REQ: raise SystemExit('request cap reached: %d' % n)
    hdr = {'User-Agent': UA, 'Referer': referer, 'Accept': 'text/html,text/plain,*/*'}
    body = urllib.parse.urlencode(data).encode() if data else None
    for i in range(tries):
        c = nreq() + 1
        with open(_reqfile, 'w') as fh: fh.write(str(c))
        try:
            with urllib.request.urlopen(urllib.request.Request(url, data=body, headers=hdr), timeout=180) as r:
                txt = r.read().decode('utf-8', 'replace')
            time.sleep(random.uniform(0.4, 0.8))
            return txt
        except Exception as e:
            print('  fetch error', url, repr(e)[:120], flush=True)
            time.sleep(5 * (i + 1))
    return None

# ---------------------------------------------------------------- search
SEARCHES = ['STARLINK', 'ONEWEB', 'HULIANWANG', 'GUOWANG', 'QIANFAN', 'G60', 'KUIPER', 'GLOBALSTAR', 'IRIDIUM',
            'R/B', 'OBJECT', 'DEB', 'YAOGAN', 'NOAA', 'DMSP', 'ORBCOMM', 'LANDSAT', 'SENTINEL', 'ISS', 'TIANHE',
            'HST', 'CHINASAT', 'IRS', 'MIDAS', 'ITOS']
ROW = re.compile(r'<tr>\s*<td><a href="/satellites/(\d+)">\s*(?:<span class="glyphicon ([\w-]+)"></span>)?\s*(\S+)</a>\s*</td>'
                 r'.*?<td>([^<]*)</td>\s*<td>([^<]*?)\s*(?:<span.*?)?</td>\s*<td>\s*<span title="[^"]*">([^<]*)</span>\s*</td>'
                 r'\s*<td>([^<]*)</td>\s*<td>([^<]*)</td>\s*<td>([^<]*)</td>\s*<td>(.*?)</td>', re.S)
def parse_search(txt):
    out = []
    for m in ROW.finditer(txt):
        iid, icon, cat, intl, name, typ, launch, latest, ntr, magcell = m.groups()
        med = re.search(r'Median = ([-\d.]+)', magcell)
        out.append(dict(internal=iid, norad_icon=icon or '', norad=cat.strip(), intl=intl.strip(), name=html.unescape(name.strip()),
                        type=typ.strip(), launched=launch.strip(), latest=latest.strip(), ntracks=int(ntr.strip() or 0),
                        page_median_alltime=float(med.group(1)) if med else None))
    return out
def do_search():
    allrows = json.load(open(STATE + '/search.json')) if os.path.exists(STATE + '/search.json') else {}
    form = dict(action='search', var_nonvariable='on', var_variable='on', var_periodic='on',
                **{'type_%d' % i: 'on' for i in range(8)})
    for q in SEARCHES:
        if q in allrows: continue
        txt = fetch(LIST_URL, LIST_URL, data=dict(form, name=q))
        if txt is None: print('search failed', q); continue
        rows = parse_search(txt)
        cnt = re.search(r'-\s*(\d+)\s*object\(s\)', txt)
        print('search', q, 'rows', len(rows), 'site count', cnt.group(1) if cnt else '?', flush=True)
        allrows[q] = rows
        json.dump(allrows, open(STATE + '/search.json', 'w'))

# ---------------------------------------------------------------- classify / select
def obj_class(name, typ, launched):
    n = name.upper()
    for k, c in [('STARLINK', 'starlink'), ('ONEWEB', 'oneweb'), ('KUIPER', 'kuiper'), ('QIANFAN', 'qianfan'), ('G60', 'qianfan'),
                 ('HULIANWANG', 'guowang'), ('GUOWANG', 'guowang'), ('GLOBALSTAR', 'globalstar'), ('IRIDIUM', 'iridium')]:
        if k in n and 'R/B' not in n and 'DEB' not in n: return c
    if 'R/B' in n or typ == 'R/B' or 'PKM' in n:
        for k, c in [('FALCON 9', 'rb_falcon9'), ('CZ-', 'rb_cz'), ('H-2A', 'rb_h2a_h3'), ('H-3', 'rb_h2a_h3'), ('H-IIA', 'rb_h2a_h3'),
                     ('ATLAS', 'rb_atlas'), ('CENTAUR', 'rb_atlas'), ('DELTA', 'rb_delta'), ('ARIANE', 'rb_ariane'), ('SL-', 'rb_sl')]:
            if k in n: return c
        return 'rb_other'
    if 'DEB' in n or 'DEB' in typ: return 'debris'
    if n.startswith('OBJECT '):
        y = launched[:4]
        if launched.endswith('PRC') and y >= '2024': return 'cn_constellation_object'
        return 'unidentified_object'
    return 'other_payload'

QUOTA = {'starlink': 150, 'oneweb': 60, 'guowang': 40, 'cn_constellation_object': 30, 'qianfan': 40, 'kuiper': 35,
         'globalstar': 30, 'iridium': 30, 'rb_falcon9': 30, 'rb_cz': 40, 'rb_h2a_h3': 20, 'rb_atlas': 20, 'rb_delta': 25,
         'rb_ariane': 20, 'rb_sl': 20, 'rb_other': 20, 'debris': 30, 'other_payload': 50, 'unidentified_object': 0}

def do_select():
    allrows = json.load(open(STATE + '/search.json'))
    by_norad = {}
    for q, rows in allrows.items():
        for r in rows:
            if r['norad_icon'] != 'glyphicon-ok-sign' or not r['norad'].isdigit(): continue   # NORAD-identified only
            by_norad.setdefault(r['norad'], r)
    test = sorted({r['norad'] for r in csv.DictReader(open(EVAL + '/heldout.csv'))})
    tl = {t['norad']: t for t in json.load(open(EVAL + '/raw/tracklist.json'))}
    sel = []
    for n in test:
        r = by_norad.get(n) or dict(internal=tl[n]['internal'], norad=n, name=tl[n]['name'], type=tl[n]['type'],
                                    launched=tl[n]['launched'], latest=tl[n]['latest'], ntracks=int(tl[n]['ntracks']))
        r = dict(r, internal=tl[n]['internal'], is_test=1, cls=obj_class(r['name'], r['type'], r['launched']), max_tracks=5)
        sel.append(r)
    seen = set(test)
    pools = {}
    for n, r in by_norad.items():
        if n in seen: continue
        if not r['latest'] or r['latest'] >= '2026-11-26' or r['ntracks'] < 1: continue
        c = obj_class(r['name'], r['type'], r['launched'])
        pools.setdefault(c, []).append(r)
    rng = random.Random(20261206)
    for c, pool in pools.items():
        q = QUOTA.get(c, 0)
        # recency first: objects seen since 2025-06 preferred; within that a seeded shuffle so we are not all one launch
        recent = [r for r in pool if r['latest'] >= '2025-06-01']; older = [r for r in pool if r['latest'] < '2025-06-01']
        rng.shuffle(recent); older.sort(key=lambda r: r['latest'], reverse=True)
        if c.startswith('rb_') or c in ('debris', 'other_payload'):
            recent.sort(key=lambda r: -r['ntracks'])   # well-observed first for heterogeneous classes
        for r in (recent + older)[:q]:
            mt = 3 if c == 'starlink' else 2   # Starlink tracks are short (5-20 s)
            sel.append(dict(r, is_test=0, cls=c, max_tracks=mt))
    json.dump(sel, open(STATE + '/selection.json', 'w'), indent=0)
    from collections import Counter
    print('selected', len(sel), Counter(s['cls'] for s in sel), 'pool sizes', {c: len(p) for c, p in pools.items()})

# ---------------------------------------------------------------- fetch
TRROW = re.compile(r'<a href="/satellites/track/(\d+)"><span[^>]*></span>\s*\d+</a></td>\s*<td>([^<]+)</td>\s*<td>([^<]*)</td>'
                   r'\s*<td>([^<]*)</td>\s*<td>([^<]*)</td>.*?glyphicon-eye-(open|close)', re.S)
def parse_tracks(txt):
    out = []
    for m in TRROW.finditer(txt):
        tid, start, dur, nrec, clear, eye = m.groups()
        cm = re.match(r'\s*([-\d.]+)', html.unescape(clear))
        out.append(dict(track=tid, start=start.strip(), dur=float(dur or 0), nrec=int(nrec or 0),
                        page_clear_mean=float(cm.group(1)) if cm else None, penumbral=(eye == 'close')))
    return out
def track_stats(txt, norad):
    hdr, vals = {}, []
    for line in txt.splitlines():
        if line.startswith('#'):
            if ':' in line: k, v = line[1:].split(':', 1); hdr[k.strip()] = v.strip()
            continue
        f = line.split()
        if len(f) < 9: continue
        try:
            ts = dt.datetime.strptime(f[0] + ' ' + f[1], '%Y-%m-%d %H:%M:%S.%f'); sm = float(f[2]); pen = int(f[5])
        except Exception:
            continue
        if ts >= CUTOFF: return dict(error='sample after cutoff')   # never happens for selected tracks; belt and braces
        if f[4] != 'Clear' or pen != 0 or sm != sm: continue
        vals.append(sm)
    sat = hdr.get('satellite', '').split()
    if not sat or sat[0] != norad: return dict(error='norad mismatch: %s' % hdr.get('satellite'))
    if len(vals) < 5: return dict(error='few Clear non-penumbral samples', n=len(vals))
    vals.sort()
    return dict(n=len(vals), median=st.median(vals), q25=vals[len(vals) // 4], q75=vals[(3 * len(vals)) // 4], vals=vals)

def get_track_list(o, sat_url):
    """The satellite page lists tracks 50 per page, oldest first. Start at the last page (from the search-row track
    count) and walk back until enough pre-cutoff tracks with Clear photometry are seen."""
    p = max(1, -(-int(o['ntracks']) // 50))
    out, seen = [], set()
    while p >= 1 and p not in seen:
        seen.add(p)
        txt = fetch(sat_url + ('?page=%d' % p if p > 1 else ''), LIST_URL)
        if txt is None: return None
        links = [int(x) for x in re.findall(r'href="/satellites/\d+\?page=(\d+)"', txt)]
        if links and max(links) > p and max(links) not in seen:   # more tracks than the search row said: jump to the real last page
            p = max(links); continue
        out += parse_tracks(txt)
        good = [t for t in out if t['start'] < '2026-11-26' and t['page_clear_mean'] is not None]
        if len(good) >= o['max_tracks'] + 1: break
        p -= 1
    return out

def do_fetch():
    sel = json.load(open(STATE + '/selection.json'))
    done_f = STATE + '/objects.jsonl'
    done = {json.loads(l)['norad'] for l in open(done_f)} if os.path.exists(done_f) else set()
    for i, o in enumerate(sel):
        if o['norad'] in done: continue
        if nreq() >= MAX_REQ - 6: print('stopping: near request cap'); break
        sat_url = '%s/satellites/%s' % (BASE, o['internal'])
        trs = get_track_list(o, sat_url)
        if trs is None: continue
        pre = [t for t in trs if dt.datetime.strptime(t['start'], '%Y-%m-%d %H:%M:%S') < CUTOFF and t['page_clear_mean'] is not None]
        pre.sort(key=lambda t: t['start'], reverse=True)
        # prefer non-penumbral tracks; keep the most recent ones
        cand = [t for t in pre if not t['penumbral']] + [t for t in pre if t['penumbral']]
        res = dict(norad=o['norad'], internal=o['internal'], name=o['name'], cls=o['cls'], is_test=o['is_test'], mmt_type=o['type'],
                   n_tracks_listed=len(trs), ntracks_total=o['ntracks'], n_tracks_pre_cutoff=len(pre), tracks=[])
        all_vals = []
        for t in cand:
            if len(res['tracks']) >= o['max_tracks']: break
            if sum(1 for x in res['tracks']) + sum(1 for x in res.get('failed', [])) >= o['max_tracks'] + 2: break
            tt = fetch('%s/satellites/track/%s/download' % (BASE, t['track']), sat_url)
            if tt is None: continue
            s = track_stats(tt, o['norad'])
            if 'error' in s:
                res.setdefault('failed', []).append(dict(track=t['track'], start=t['start'], error=s['error'])); continue
            all_vals += s.pop('vals')
            res['tracks'].append(dict(t, **s))
        if all_vals:
            all_vals.sort(); n = len(all_vals)
            res['pooled_q25'] = all_vals[n // 4]; res['pooled_q75'] = all_vals[(3 * n) // 4]
        with open(done_f, 'a') as fh: fh.write(json.dumps(res) + '\n')
        print('%d/%d %s %s tracks=%d pre=%d used=%d req=%d' % (i + 1, len(sel), o['norad'], o['name'], len(trs), len(pre),
              len(res['tracks']), nreq()), flush=True)

# ---------------------------------------------------------------- build
def do_build():
    rows, meta = [], []
    seen = set()
    for l in open(STATE + '/objects.jsonl'):
        o = json.loads(l)
        if o['norad'] in seen: continue
        seen.add(o['norad'])
        trs = o['tracks']
        for t in trs: assert dt.datetime.strptime(t['start'], '%Y-%m-%d %H:%M:%S') < CUTOFF
        meds = [t['median'] for t in trs]
        m = dict(norad=o['norad'], name=o['name'], object_class=o['cls'], is_test_object=o['is_test'], mmt_type=o['mmt_type'],
                 mmt_internal_id=o['internal'], ntracks_total_mmt=o.get('ntracks_total', o['n_tracks_listed']), n_tracks_seen=o['n_tracks_listed'], n_tracks_before_cutoff_seen=o['n_tracks_pre_cutoff'],
                 n_tracks_used=len(trs), track_ids=' '.join(t['track'] for t in trs),
                 track_medians=' '.join('%.3f' % x for x in meds),
                 track_page_clear_means=' '.join('%.2f' % t['page_clear_mean'] for t in trs),
                 track_median_spread=round(max(meds) - min(meds), 3) if meds else '',
                 failed_tracks=';'.join('%s:%s' % (f['track'], f['error']) for f in o.get('failed', [])))
        meta.append(m)
        if not trs: continue
        rows.append(dict(norad=o['norad'], name=o['name'], n_tracks=len(trs), n_samples=sum(t['n'] for t in trs),
                         stdmag_median=round(st.median(meds), 3), stdmag_iqr=round(o['pooled_q75'] - o['pooled_q25'], 3),
                         first_track_utc=min(t['start'] for t in trs).replace(' ', 'T') + 'Z',
                         last_track_utc=max(t['start'] for t in trs).replace(' ', 'T') + 'Z'))
    for r in rows: assert r['last_track_utc'] < '2026-11-26'
    rows.sort(key=lambda r: int(r['norad'])); meta.sort(key=lambda r: int(r['norad']))
    with open(OUT + '/mmt_stdmag_dev.csv', 'w', newline='') as fh:
        w = csv.DictWriter(fh, fieldnames=list(rows[0])); w.writeheader(); w.writerows(rows)
    with open(OUT + '/mmt_stdmag_dev_meta.csv', 'w', newline='') as fh:
        w = csv.DictWriter(fh, fieldnames=list(meta[0])); w.writeheader(); w.writerows(meta)
    from collections import Counter
    have = {r['norad'] for r in rows}
    print(json.dumps(dict(objects=len(rows), requests=nreq(),
        by_class=Counter(m['object_class'] for m in meta if m['norad'] in have),
        test_objects=sum(m['is_test_object'] for m in meta), test_with_tracks=sum(1 for m in meta if m['is_test_object'] and m['norad'] in have),
        test_without=[(m['norad'], m['name'], m['ntracks_total_mmt']) for m in meta if m['is_test_object'] and m['norad'] not in have]), indent=0))

if __name__ == '__main__':
    {'search': do_search, 'select': do_select, 'fetch': do_fetch, 'build': do_build}[sys.argv[1]]()
