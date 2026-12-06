package fi.toukoursin.overhead.orbit

/** One pass of a satellite over an observer (times as Julian dates, UTC). */
class Pass(
    val norad: Int, val aosJd: Double, val tcaJd: Double, val losJd: Double,
    val maxElDeg: Double, val aosAzDeg: Double, val tcaAzDeg: Double, val losAzDeg: Double,
    /** Satellite sunlit while the observer's sky is dark (Sun below -6 deg) at culmination, and bright enough to see. */
    val visible: Boolean,
    /** Distance from the observer at culmination. */
    val peakRangeKm: Double = 0.0,
    /** Estimated apparent magnitude at culmination (see [Brightness]); NaN when not sunlit. */
    val peakMag: Double = Double.NaN,
) {
    val sunlitInDarkSky get() = visible || tooFar
    /** Sunlit in a dark sky but estimated too faint to see without a telescope. */
    var tooFar: Boolean = false
}

/** Beyond this range at culmination even large satellites are far too faint for the naked eye. */
const val NAKED_EYE_MAX_RANGE_KM = 2000.0

class TrackPoint(val jd: Double, val azDeg: Double, val elDeg: Double, val sunlit: Boolean)

object Passes {
    private val tmp = DoubleArray(3)

    fun lookAt(rec: Satrec, obs: Observer, jd: Double): Look? {
        val st = Sgp4.propagateJd(rec, jd) ?: return null
        val e = DoubleArray(3)
        Astro.temeToEcef(st.rx, st.ry, st.rz, Sgp4.gstime(jd), e)
        return Astro.look(obs, e)
    }

    private fun el(rec: Satrec, obs: Observer, jd: Double) = lookAt(rec, obs, jd)?.elDeg ?: -90.0

    /** Next passes with culmination at or above [minMaxEl], searching [days] from [startJd]. */
    fun find(rec: Satrec, obs: Observer, startJd: Double, days: Double = 2.0, minMaxEl: Double = 10.0, limit: Int = 6): List<Pass> {
        val out = ArrayList<Pass>()
        val step = 30.0 / 86400.0
        var t = startJd
        var prev = el(rec, obs, t)
        // If we start mid-pass, back up to its start so the pass is reported whole.
        if (prev > 0) {
            var b = t
            while (el(rec, obs, b) > 0 && t - b < 0.05) b -= step
            t = b; prev = el(rec, obs, t)
        }
        val end = startJd + days
        while (t < end && out.size < limit) {
            val t2 = t + step
            val e2 = el(rec, obs, t2)
            if (prev <= 0 && e2 > 0) {
                val aos = bisect(rec, obs, t, t2)
                var u = t2
                while (el(rec, obs, u) > 0 && u - aos < 0.1) u += step
                val los = bisect(rec, obs, u - step, u)
                val tca = golden(rec, obs, aos, los)
                val lt = lookAt(rec, obs, tca)
                val maxEl = lt?.elDeg ?: 0.0
                if (maxEl >= minMaxEl) {
                    val st = Sgp4.propagateJd(rec, tca)
                    val sun = Astro.sunDir(tca)
                    val lim = Brightness.limit(Astro.sunElevation(obs, tca))
                    val lit = st != null && lim != null && Astro.sunlit(st.rx, st.ry, st.rz, sun)
                    val range = lt?.rangeKm ?: 0.0
                    var mag = Double.NaN
                    if (lit && st != null) {
                        val g = Sgp4.gstime(tca); val se = DoubleArray(3); val sn = DoubleArray(3)
                        Astro.temeToEcef(st.rx, st.ry, st.rz, g, se); Astro.temeToEcef(sun[0], sun[1], sun[2], g, sn)
                        val o = obs.ecef
                        mag = Brightness.apparent(rec.noradId, se[0], se[1], se[2], o[0], o[1], o[2], sn)
                    }
                    val bright = lit && lim != null && mag <= lim
                    out.add(Pass(rec.noradId, aos, tca, los, maxEl, lookAt(rec, obs, aos)?.azDeg ?: 0.0,
                        lt?.azDeg ?: 0.0, lookAt(rec, obs, los)?.azDeg ?: 0.0, bright, range, mag)
                        .also { it.tooFar = lit && !bright })
                }
                t = u; prev = el(rec, obs, t)
                continue
            }
            t = t2; prev = e2
        }
        return out
    }

    private fun bisect(rec: Satrec, obs: Observer, a0: Double, b0: Double): Double {
        var a = a0; var b = b0
        val ea = el(rec, obs, a)
        repeat(30) {
            val m = (a + b) / 2
            if ((el(rec, obs, m) > 0) == (ea > 0)) a = m else b = m
        }
        return (a + b) / 2
    }

    private fun golden(rec: Satrec, obs: Observer, a0: Double, b0: Double): Double {
        var a = a0; var b = b0
        val g = 0.6180339887
        var c = b - g * (b - a); var d = a + g * (b - a)
        repeat(40) {
            if (el(rec, obs, c) > el(rec, obs, d)) b = d else a = c
            c = b - g * (b - a); d = a + g * (b - a)
        }
        return (a + b) / 2
    }

    fun track(rec: Satrec, obs: Observer, aos: Double, los: Double, n: Int = 64): List<TrackPoint> {
        val pts = ArrayList<TrackPoint>(n)
        for (i in 0 until n) {
            val jd = aos + (los - aos) * i / (n - 1)
            val st = Sgp4.propagateJd(rec, jd) ?: continue
            Astro.temeToEcef(st.rx, st.ry, st.rz, Sgp4.gstime(jd), tmp)
            val lk = Astro.look(obs, tmp.copyOf())
            pts.add(TrackPoint(jd, lk.azDeg, lk.elDeg, Astro.sunlit(st.rx, st.ry, st.rz, Astro.sunDir(jd))))
        }
        return pts
    }
}
