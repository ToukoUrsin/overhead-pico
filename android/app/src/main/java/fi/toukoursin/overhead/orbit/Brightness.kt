package fi.toukoursin.overhead.orbit

import android.content.res.AssetManager
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How bright a satellite looks. Each object has a standard magnitude m1000 (its magnitude at 1000 km range and
 * 90 degree phase angle) from assets/mag.csv, built by eval/make_magnitudes.py from published photometry
 * (Starlink, OneWeb) or the object's radar cross-section. The apparent magnitude then follows from range and the
 * phase angle of a diffuse (Lambertian) sphere.
 */
object Brightness {
    @Volatile var assets: AssetManager? = null
    /** Unknown objects: a mid-sized satellite. */
    const val DEFAULT_M1000 = 8.0f

    private val table: Pair<IntArray, FloatArray> by lazy {
        val ids = ArrayList<Int>(40000); val ms = ArrayList<Float>(40000)
        runCatching {
            assets?.open("mag.csv")?.bufferedReader()?.useLines { seq ->
                seq.drop(1).forEach { l ->
                    val a = l.indexOf(','); val b = l.indexOf(',', a + 1)
                    if (a > 0 && b > a) { ids.add(l.substring(0, a).toInt()); ms.add(l.substring(a + 1, b).toFloat()) }
                }
            }
        }
        val order = ids.indices.sortedBy { ids[it] }
        IntArray(order.size) { ids[order[it]] } to FloatArray(order.size) { ms[order[it]] }
    }

    fun m1000(norad: Int): Float {
        val (ids, ms) = table
        val i = ids.binarySearch(norad)
        return if (i >= 0) ms[i] else DEFAULT_M1000
    }

    /**
     * Apparent magnitude. [cosPhase] is the cosine of the angle at the satellite between the Sun and the observer.
     */
    fun apparent(m1000: Float, rangeKm: Double, cosPhase: Double): Double {
        val a = acos(cosPhase.coerceIn(-1.0, 1.0))
        val f = ((PI - a) * cos(a) + sin(a)).coerceAtLeast(1e-4) // Lambertian phase function over its value at 90 deg
        return m1000 + 5 * log10(rangeKm / 1000.0) - 2.5 * log10(f)
    }

    /** Apparent magnitude from the satellite and observer positions (km) and the unit Sun direction, all in one frame. */
    fun apparent(norad: Int, sx: Double, sy: Double, sz: Double, ox: Double, oy: Double, oz: Double, sun: DoubleArray): Double {
        val dx = ox - sx; val dy = oy - sy; val dz = oz - sz
        val r = sqrt(dx * dx + dy * dy + dz * dz)
        return apparent(m1000(norad), r, (dx * sun[0] + dy * sun[1] + dz * sun[2]) / r)
    }

    /** Faintest magnitude the naked eye picks out for a given Sun elevation, or null in daylight and civil twilight. */
    fun limit(sunElDeg: Double): Double? = when { sunElDeg < -12 -> NAKED_EYE_MAG; sunElDeg < -6 -> 4.0; else -> null }

    /** Magnitudes the atmosphere takes away at an elevation with sine [sinAlt], relative to the zenith (Kasten-Young airmass, 0.25 mag per airmass); the backend uses the same. */
    fun extinction(sinAlt: Double): Double {
        val h = Math.toDegrees(kotlin.math.asin(sinAlt.coerceIn(-1.0, 1.0))).coerceAtLeast(0.5)
        val x = 1.0 / (sin(Math.toRadians(h)) + 0.50572 * Math.pow(h + 6.07995, -1.6364))
        return 0.25 * (x - 1.0)
    }

    /** Naked-eye limit under a dark suburban sky. */
    const val NAKED_EYE_MAG = 5.5
}
