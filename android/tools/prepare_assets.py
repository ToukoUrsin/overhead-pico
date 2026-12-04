
import json, math, struct, wave, sys, re
from PIL import Image
W, A = sys.argv[1], sys.argv[2]
im = Image.open(W + '/dl/bmng.jpg').convert('RGB').resize((2048, 1024), Image.LANCZOS)
im.save(A + '/earth.jpg', quality=88)
recs = json.load(open(W + '/data/active.json'))
def group(n):
    u = n.upper()
    if u.startswith('ISS (ZARYA)') or u.startswith('CSS (TIANHE)') or u.startswith('ISS ') or 'TIANGONG' in u: return 'station'
    if u.startswith('STARLINK'): return 'starlink'
    if u.startswith('ONEWEB'): return 'oneweb'
    if u.startswith('KUIPER') : return 'kuiper'
    if re.match(r'^(NAVSTAR|GPS )', u) or 'GPS' in u and 'BIIR' in u: return 'gnss'
    if u.startswith(('COSMOS 2', 'GLONASS')) and ('GLONASS' in u): return 'gnss'
    if u.startswith(('GSAT0', 'GALILEO', 'BEIDOU', 'QZS', 'IRNSS')): return 'gnss'
    if u.startswith('IRIDIUM'): return 'iridium'
    return 'other'
from datetime import datetime, timezone
def jd(s):
    dt = datetime.fromisoformat(s).replace(tzinfo=timezone.utc)
    return dt.timestamp() / 86400.0 + 2440587.5
rows = []
from collections import Counter
c = Counter()
for r in recs:
    g = group(r['OBJECT_NAME']); c[g] += 1
    rows.append('%d,%s,%.8f,%r,%r,%r,%r,%r,%r,%r,%s,%s' % (r['NORAD_CAT_ID'], r['OBJECT_NAME'].replace(',', ' '), jd(r['EPOCH']),
        r['MEAN_MOTION'], r['ECCENTRICITY'], r['INCLINATION'], r['RA_OF_ASC_NODE'], r['ARG_OF_PERICENTER'], r['MEAN_ANOMALY'], r['BSTAR'], g, r['OBJECT_ID']))
open(A + '/gp_active.csv', 'w').write('# CelesTrak GP data, GROUP=active, fetched ' + open(W + '/data/active.fetched').read().strip() + ' from https://celestrak.org/NORAD/elements/gp.php?GROUP=active&FORMAT=json\n' + '\n'.join(rows) + '\n')
# ping: two soft sine partials with exponential decay, 0.9 s, 48 kHz mono 16-bit (synthesised here)
sr = 48000; n = int(sr * 0.9)
frames = bytearray()
for i in range(n):
    t = i / sr
    env = min(1.0, t / 0.004) * math.exp(-t * 5.5)
    v = 0.55 * math.sin(2 * math.pi * 1318.5 * t) + 0.25 * math.sin(2 * math.pi * 1975.5 * t) + 0.12 * math.sin(2 * math.pi * 2637 * t)
    frames += struct.pack('<h', int(max(-1, min(1, v * env * 0.8)) * 32767))
w = wave.open(A + '/ping.wav', 'wb'); w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr); w.writeframes(bytes(frames)); w.close()
print(len(rows), dict(c))
