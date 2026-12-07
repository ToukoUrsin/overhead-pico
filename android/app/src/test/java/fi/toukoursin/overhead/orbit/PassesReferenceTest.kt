package fi.toukoursin.overhead.orbit

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * Compares the headset's own pass finder (Kotlin SGP4 + Passes.find) with Skyfield's find_events on the same
 * elements: 40 satellites over six cities for two days, every pass above 0 deg. Vectors come from
 * tools/gen_pass_vectors.py. Writes the measured differences to out/passes-report.json.
 */
class PassesReferenceTest {
    private class Ref(val city: String, val lat: Double, val lon: Double, val aos: Double, val tca: Double, val los: Double, val maxEl: Double, val vis: Boolean)

    @Test
    fun matchesSkyfield() {
        val text = javaClass.classLoader!!.getResourceAsStream("pass_vectors.tsv")!!.bufferedReader().readText()
        var start = 0.0
        val sats = ArrayList<Pair<Satrec, ArrayList<Ref>>>()
        for (line in text.lineSequence()) {
            if (line.isEmpty()) continue
            val f = line.split('\t')
            when (f[0]) {
                "T" -> start = f[1].toDouble()
                "S" -> sats.add(Satrec.from(GpElements(noradId = f[1].toInt(), name = "", epochJd = f[2].toDouble(), meanMotion = f[3].toDouble(),
                    eccentricity = f[4].toDouble(), inclinationDeg = f[5].toDouble(), raanDeg = f[6].toDouble(),
                    argPerigeeDeg = f[7].toDouble(), meanAnomalyDeg = f[8].toDouble(), bstar = f[9].toDouble())) to ArrayList())
                "P" -> sats.last().second.add(Ref(f[1], f[2].toDouble(), f[3].toDouble(), f[4].toDouble(), f[5].toDouble(), f[6].toDouble(), f[7].toDouble(), f[8] == "1"))
            }
        }
        val dAos = ArrayList<Double>(); val dTca = ArrayList<Double>(); val dLos = ArrayList<Double>(); val dEl = ArrayList<Double>()
        var refN = 0; var matched = 0; var missed = 0; var missedAbove1 = 0; var extra = 0; var visAgree = 0; var geomAgree = 0; var tooFaint = 0
        for ((rec, refs) in sats) {
            for ((city, list) in refs.groupBy { it.city }) {
                val r0 = list.first()
                val mine = Passes.find(rec, Observer(city, r0.lat, r0.lon), start, days = 2.0, minMaxEl = 0.0, limit = 200)
                val used = HashSet<Int>()
                for (r in list) {
                    refN++
                    val k = mine.indices.filter { it !in used }.minByOrNull { abs(mine[it].tcaJd - r.tca) }
                    if (k == null || abs(mine[k].tcaJd - r.tca) * 86400 > 300) { missed++; if (r.maxEl >= 1.0) missedAbove1++; continue }
                    used.add(k); matched++
                    val p = mine[k]
                    dAos.add(abs(p.aosJd - r.aos) * 86400); dTca.add(abs(p.tcaJd - r.tca) * 86400); dLos.add(abs(p.losJd - r.los) * 86400)
                    dEl.add(abs(p.maxElDeg - r.maxEl)); if (p.visible == r.vis) visAgree++
                    if (p.sunlitInDarkSky == r.vis) geomAgree++; if (p.sunlitInDarkSky && !p.visible) tooFaint++
                }
                extra += mine.size - used.size
            }
        }
        fun med(x: List<Double>) = x.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
        fun p95(x: List<Double>) = x.sorted().let { if (it.isEmpty()) 0.0 else it[(it.size * 0.95).toInt().coerceAtMost(it.size - 1)] }
        val json = buildString {
            append("{\n")
            append("  \"reference\": \"Skyfield find_events on the same CelesTrak elements, every pass above 0 deg\",\n")
            append("  \"satellites\": ${sats.size},\n  \"cities\": 6,\n  \"days\": 2,\n")
            append("  \"reference_passes\": $refN,\n  \"matched\": $matched,\n  \"missed\": $missed,\n  \"missed_peaking_above_1_deg\": $missedAbove1,\n  \"extra\": $extra,\n")
            append("  \"rise_median_s\": ${med(dAos)},\n  \"rise_p95_s\": ${p95(dAos)},\n  \"rise_max_s\": ${dAos.maxOrNull() ?: 0.0},\n")
            append("  \"culmination_median_s\": ${med(dTca)},\n  \"culmination_max_s\": ${dTca.maxOrNull() ?: 0.0},\n")
            append("  \"set_median_s\": ${med(dLos)},\n  \"set_max_s\": ${dLos.maxOrNull() ?: 0.0},\n")
            append("  \"max_elevation_max_diff_deg\": ${dEl.maxOrNull() ?: 0.0},\n")
            append("  \"visibility_agree\": $visAgree,\n")
            append("  \"sunlit_dark_sky_agree\": $geomAgree,\n")
            append("  \"sunlit_but_too_faint\": $tooFaint\n")
            append("}\n")
        }
        println(json)
        File("../out").mkdirs()
        File("../out/passes-report.json").writeText(json)
        assertTrue("too many missed passes: $missedAbove1", missedAbove1 == 0)
        assertTrue("rise time off: " + med(dAos), med(dAos) < 5.0)
    }
}
