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

        /** CelesTrak's own CSV (gp.php?GROUP=active&FORMAT=csv), fetched straight from the headset. */
        fun parseCelestrak(text: String, source: String): Catalog {
            val lines = text.lineSequence().filter { it.isNotBlank() }.iterator()
            if (!lines.hasNext()) return Catalog(emptyList(), emptyArray(), source)
            val h = splitCsv(lines.next().removePrefix("\uFEFF")).withIndex().associate { it.value.trim() to it.index }
            fun ix(k: String) = h[k] ?: error("missing column $k")
            val iName = ix("OBJECT_NAME"); val iId = ix("OBJECT_ID"); val iEp = ix("EPOCH"); val iMm = ix("MEAN_MOTION")
            val iE = ix("ECCENTRICITY"); val iI = ix("INCLINATION"); val iR = ix("RA_OF_ASC_NODE"); val iW = ix("ARG_OF_PERICENTER")
            val iM = ix("MEAN_ANOMALY"); val iN = ix("NORAD_CAT_ID"); val iB = ix("BSTAR")
            val sats = ArrayList<SatInfo>(20000)
            val recs = ArrayList<Satrec>(20000)
            while (lines.hasNext()) {
                val f = splitCsv(lines.next())
                runCatching {
                    val el = GpElements(
                        noradId = f[iN].trim().toInt(), name = f[iName].trim(), epochJd = jdOf(f[iEp].trim()),
                        meanMotion = f[iMm].toDouble(), eccentricity = f[iE].toDouble(), inclinationDeg = f[iI].toDouble(),
                        raanDeg = f[iR].toDouble(), argPerigeeDeg = f[iW].toDouble(), meanAnomalyDeg = f[iM].toDouble(),
                        bstar = f[iB].toDouble(),
                    )
                    val rec = Satrec.from(el)
                    if (rec.error == 0) { sats.add(SatInfo(sats.size, el, groupOf(el.name), f[iId].trim())); recs.add(rec) }
                }
            }
            return Catalog(sats, recs.toTypedArray(), source)
        }

        private fun splitCsv(line: String): List<String> {
            if ('"' !in line) return line.split(',')
            val out = ArrayList<String>(); val sb = StringBuilder(); var q = false
            for (c in line) when {
                c == '"' -> q = !q
                c == ',' && !q -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(c)
            }
            out.add(sb.toString()); return out
        }

        private fun jdOf(epoch: String): Double {
            val t = java.time.LocalDateTime.parse(epoch).toInstant(java.time.ZoneOffset.UTC)
            return (t.epochSecond + t.nano / 1e9) / 86400.0 + 2440587.5
        }

        /** Same grouping as the backend's group_of. */
        fun groupOf(name: String): SatGroup {
            val u = name.uppercase()
            return when {
                u.startsWith("ISS (ZARYA)") || u.startsWith("CSS (TIANHE)") || u.startsWith("ISS ") || "TIANGONG" in u -> SatGroup.STATION
                u.startsWith("STARLINK") -> SatGroup.STARLINK
                u.startsWith("ONEWEB") -> SatGroup.ONEWEB
                u.startsWith("KUIPER") -> SatGroup.KUIPER
                u.startsWith("NAVSTAR") || u.startsWith("GPS ") || ("GPS" in u && "BIIR" in u) -> SatGroup.GPS
                (u.startsWith("COSMOS 2") || u.startsWith("GLONASS")) && "GLONASS" in u -> SatGroup.GNSS
                listOf("GSAT0", "GALILEO", "BEIDOU", "QZS", "IRNSS").any { u.startsWith(it) } -> SatGroup.GNSS
                u.startsWith("IRIDIUM") -> SatGroup.IRIDIUM
                else -> SatGroup.OTHER
            }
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
