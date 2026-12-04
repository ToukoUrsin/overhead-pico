
import json, math, random, sys
from sgp4.api import Satrec, WGS72
from sgp4 import omm
import sgp4, os
out = open(sys.argv[1], 'w')
def emit(sat, name, times):
    out.write("S\t%d\t%r\t%r\t%r\t%r\t%r\t%r\t%r\t%r\t%s\n" % (sat.satnum, sat.jdsatepoch + sat.jdsatepochF,
        sat.no_kozai * 1440 / (2*math.pi), sat.ecco, math.degrees(sat.inclo), math.degrees(sat.nodeo),
        math.degrees(sat.argpo), math.degrees(sat.mo), sat.bstar, name))
    for t in times:
        e, r, v = sat.sgp4_tsince(t)
        out.write("P\t%r\t%d\t%r\t%r\t%r\t%r\t%r\t%r\n" % (t, e, *r, *v))
# 1) Vallado verification set shipped with python-sgp4
d = os.path.dirname(sgp4.__file__)
lines = open(os.path.join(d, 'SGP4-VER.TLE')).read().splitlines()
n_val = 0
i = 0
while i < len(lines):
    l = lines[i]
    if l.startswith('1 ') and i + 1 < len(lines) and lines[i+1].startswith('2 '):
        l2 = lines[i+1]
        sat = Satrec.twoline2rv(l, l2[:69], WGS72)
        parts = l2[69:].split()
        start, stop, step = (float(x) for x in parts[:3]) if len(parts) >= 3 else (0.0, 1440.0, 120.0)
        times = []
        t = start
        while t <= stop + 1e-9 and len(times) < 400:
            times.append(t); t += step
        if times[-1] != stop: times.append(stop)
        emit(sat, 'vallado', times); n_val += 1
        i += 2
    else:
        i += 1
# 2) random sample of the live CelesTrak active catalogue
recs = json.load(open(sys.argv[2]))
random.seed(42)
sample = random.sample(recs, 250)
for f in sample:
    sat = Satrec()
    omm.initialize(sat, f)
    emit(sat, 'active', [t * 90.0 for t in range(-16, 49)])
out.close()
print(n_val, len(sample))
