package fi.toukoursin.overhead.orbit

import kotlin.math.PI
import kotlin.math.sqrt

enum class SatGroup(val label: String) {
    STATION("Crewed stations"), STARLINK("Starlink"), ONEWEB("OneWeb"), KUIPER("Kuiper"),
    GPS("GPS"), GNSS("Other navigation (Galileo, GLONASS, BeiDou)"), IRIDIUM("Iridium"), OTHER("Everything else");

    companion object {
        fun parse(s: String) = when (s) {
            "station" -> STATION; "starlink" -> STARLINK; "oneweb" -> ONEWEB; "kuiper" -> KUIPER
            "gps" -> GPS; "gnss" -> GNSS; "iridium" -> IRIDIUM; else -> OTHER
        }
    }
}

class SatInfo(val index: Int, val el: GpElements, val group: SatGroup, val intlDes: String) {
    val norad get() = el.noradId
    val name get() = el.name
}

/** The whole GP catalogue, initialised for SGP4. */
class Catalog(val sats: List<SatInfo>, val recs: Array<Satrec>, val sourceLine: String) {
    private val byNorad = HashMap<Int, SatInfo>(sats.size * 2).apply { sats.forEach { put(it.norad, it) } }
    fun byNorad(id: Int): SatInfo? = byNorad[id]

    /** Median element-set age in hours at the given time. */
    fun medianAgeHours(jd: Double): Double {
        if (sats.isEmpty()) return 0.0
        val ages = sats.map { (jd - it.el.epochJd) * 24.0 }.sorted()
        return ages[ages.size / 2]
    }

    companion object {
        /** CSV made by tools/prepare_assets.py or the backend's /api/gp.csv. */
        fun parse(text: String): Catalog {
            val sats = ArrayList<SatInfo>(20000)
            val recs = ArrayList<Satrec>(20000)
            var source = ""
            for (line in text.lineSequence()) {
                if (line.isBlank()) continue
                if (line.startsWith("#")) { source = line.removePrefix("#").trim(); continue }
                val f = line.split(',')
                if (f.size < 12) continue
                val el = GpElements(
                    noradId = f[0].toInt(), name = f[1].trim(), epochJd = f[2].toDouble(),
                    meanMotion = f[3].toDouble(), eccentricity = f[4].toDouble(), inclinationDeg = f[5].toDouble(),
                    raanDeg = f[6].toDouble(), argPerigeeDeg = f[7].toDouble(), meanAnomalyDeg = f[8].toDouble(),
                    bstar = f[9].toDouble(),
                )
                val rec = Satrec.from(el)
                if (rec.error != 0) continue
                val n = el.name.uppercase()
                val group = if (n.startsWith("NAVSTAR") || n.startsWith("GPS ")) SatGroup.GPS else SatGroup.parse(f[10])
                sats.add(SatInfo(sats.size, el, group, f[11]))
                recs.add(rec)
            }
            return Catalog(sats, recs.toTypedArray(), source)
        }
    }
}

/** Handy derived numbers for the satellite card. */
object OrbitFacts {
    fun periodMin(el: GpElements) = 1440.0 / el.meanMotion
    fun semiMajorKm(el: GpElements): Double {
        val n = el.meanMotion * 2 * PI / 86400.0
        return Math.cbrt(398600.4418 / (n * n))
    }
    fun perigeeKm(el: GpElements) = semiMajorKm(el) * (1 - el.eccentricity) - 6378.137
    fun apogeeKm(el: GpElements) = semiMajorKm(el) * (1 + el.eccentricity) - 6378.137
    fun speedKmS(s: StateTeme) = sqrt(s.vx * s.vx + s.vy * s.vy + s.vz * s.vz)
}
