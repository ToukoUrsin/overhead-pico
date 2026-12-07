"""The look-to-ask sounds of the headset app (app/Sfx.kt), with the same formulas, written to WAV.

Used to check the sounds and to put the exact same sounds into the demo film where the app logged them
("sfx rise|chime|land <epoch ms>" in logcat).  Usage: python eval/sfx.py OUT_DIR [RISE_MS]
"""
import math, os, struct, sys, wave

SR = 44100


def rise_pcm(ms):
    n = SR * ms // 1000
    f0, f1, ph, out = 330.0, 660.0, 0.0, []
    for i in range(n):
        t = i / n
        f = f0 * math.exp(math.log(f1 / f0) * t)
        ph += 2 * math.pi * f / SR
        env = (0.08 + 0.30 * t) * min(1.0, i / (0.03 * SR)) * min(1.0, (n - i) / (0.02 * SR))
        out.append(int(max(-32767, min(32767, (math.sin(ph) + 0.25 * math.sin(2 * ph)) * env * 32767 * 0.8))))
    return out


def bell_pcm(notes, decay, gain):
    length = int((max(s for s, _ in notes) + decay * 3) * SR)
    out = [0.0] * length
    for st, f in notes:
        s0 = int(st * SR)
        for i in range(length - s0):
            t = i / SR
            env = math.exp(-t / decay) * min(1.0, i / (0.004 * SR))
            out[s0 + i] += (math.sin(2 * math.pi * f * t) + 0.35 * math.sin(2 * math.pi * 2.76 * f * t) * math.exp(-t / (decay * 0.3))) * env * gain
    return [int(max(-32767, min(32767, v * 32767))) for v in out]


def chime_pcm():
    return bell_pcm([(0.0, 880.0), (0.09, 1318.5)], 0.35, 0.28)


def land_pcm():
    return bell_pcm([(0.0, 659.3), (0.11, 987.8), (0.22, 1318.5)], 0.5, 0.22)


def write(path, pcm):
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes(struct.pack("<%dh" % len(pcm), *pcm))


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else "."
    rise_ms = int(sys.argv[2]) if len(sys.argv) > 2 else 900
    os.makedirs(out, exist_ok=True)
    for name, pcm in (("rise", rise_pcm(rise_ms)), ("chime", chime_pcm()), ("land", land_pcm())):
        write(os.path.join(out, name + ".wav"), pcm)
        print(name, "%.2f s" % (len(pcm) / SR), "peak", max(abs(v) for v in pcm))
