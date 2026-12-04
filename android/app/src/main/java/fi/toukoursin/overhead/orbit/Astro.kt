package fi.toukoursin.overhead.orbit

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Observer on the WGS-84 ellipsoid. */
data class Observer(val name: String, val latDeg: Double, val lonDeg: Double, val altKm: Double = 0.0, val tz: String = "UTC") {
    val ecef: DoubleArray by lazy { Astro.geodeticToEcef(latDeg, lonDeg, altKm) }
}

/** Topocentric look angles. */
class Look(val azDeg: Double, val elDeg: Double, val rangeKm: Double)

object Astro {
    private const val D2R = PI / 180.0
    private const val WGS84_A = 6378.137
    private const val WGS84_F = 1.0 / 298.257223563
    const val EARTH_RADIUS_KM = 6378.135

    fun jdFromMillis(ms: Long): Double = ms / 86_400_000.0 + 2440587.5
    fun millisFromJd(jd: Double): Long = ((jd - 2440587.5) * 86_400_000.0).toLong()

    /** TEME to Earth-fixed (pseudo-ECEF; polar motion ignored, about 10 m). */
    fun temeToEcef(rx: Double, ry: Double, rz: Double, gmst: Double, out: DoubleArray) {
        val c = cos(gmst); val s = sin(gmst)
        out[0] = c * rx + s * ry
        out[1] = -s * rx + c * ry
        out[2] = rz
    }

    fun geodeticToEcef(latDeg: Double, lonDeg: Double, altKm: Double): DoubleArray {
        val lat = latDeg * D2R; val lon = lonDeg * D2R
        val e2 = WGS84_F * (2 - WGS84_F)
        val n = WGS84_A / sqrt(1 - e2 * sin(lat) * sin(lat))
        return doubleArrayOf((n + altKm) * cos(lat) * cos(lon), (n + altKm) * cos(lat) * sin(lon), (n * (1 - e2) + altKm) * sin(lat))
    }

    /** Returns [latDeg, lonDeg, altKm] (WGS-84, iterative). */
    fun ecefToGeodetic(x: Double, y: Double, z: Double): DoubleArray {
        val e2 = WGS84_F * (2 - WGS84_F)
        val p = sqrt(x * x + y * y)
        var lat = atan2(z, p * (1 - e2))
        var n = WGS84_A
        repeat(5) {
            n = WGS84_A / sqrt(1 - e2 * sin(lat) * sin(lat))
            lat = atan2(z + e2 * n * sin(lat), p)
        }
        val alt = p / cos(lat) - n
        return doubleArrayOf(lat / D2R, atan2(y, x) / D2R, alt)
    }

    fun look(obs: Observer, satEcef: DoubleArray): Look {
        val o = obs.ecef
        val dx = satEcef[0] - o[0]; val dy = satEcef[1] - o[1]; val dz = satEcef[2] - o[2]
        val lat = obs.latDeg * D2R; val lon = obs.lonDeg * D2R
        val sl = sin(lat); val cl = cos(lat); val so = sin(lon); val co = cos(lon)
        val e = -so * dx + co * dy
        val n = -sl * co * dx - sl * so * dy + cl * dz
        val u = cl * co * dx + cl * so * dy + sl * dz
        val r = sqrt(dx * dx + dy * dy + dz * dz)
        var az = atan2(e, n) / D2R
        if (az < 0) az += 360.0
        return Look(az, asin(u / r) / D2R, r)
    }

    /** Unit vector to the Sun in the equatorial (TEME-like) frame. Low-precision almanac formula, ~0.01 deg. */
    fun sunDir(jd: Double): DoubleArray {
        val n = jd - 2451545.0
        val l = (280.460 + 0.9856474 * n) * D2R
        val g = (357.528 + 0.9856003 * n) * D2R
        val lam = l + (1.915 * sin(g) + 0.020 * sin(2 * g)) * D2R
        val eps = (23.439 - 0.0000004 * n) * D2R
        return doubleArrayOf(cos(lam), cos(eps) * sin(lam), sin(eps) * sin(lam))
    }

    /** Cylindrical Earth-shadow test for a satellite position in TEME km. */
    fun sunlit(rx: Double, ry: Double, rz: Double, sun: DoubleArray): Boolean {
        val d = rx * sun[0] + ry * sun[1] + rz * sun[2]
        if (d > 0) return true
        val px = rx - d * sun[0]; val py = ry - d * sun[1]; val pz = rz - d * sun[2]
        return sqrt(px * px + py * py + pz * pz) > EARTH_RADIUS_KM
    }

    /** Sun elevation (deg) for an observer. */
    fun sunElevation(obs: Observer, jd: Double): Double {
        val s = sunDir(jd)
        val g = Sgp4.gstime(jd)
        val e = DoubleArray(3)
        temeToEcef(s[0] * 1.496e8, s[1] * 1.496e8, s[2] * 1.496e8, g, e)
        return look(obs, e).elDeg
    }

    fun compass(azDeg: Double): String {
        val names = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
        return names[(((azDeg % 360) + 360) % 360 / 22.5 + 0.5).toInt() % 16]
    }
}
