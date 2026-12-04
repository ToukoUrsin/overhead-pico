package fi.toukoursin.overhead.orbit

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Compares the Kotlin port against python-sgp4 2.27 (the reference C++ propagator it wraps),
 * on Vallado's 33 verification element sets and 250 random objects from a CelesTrak GP snapshot.
 * Vectors are produced by tools/gen_vectors.py. Writes the measured errors to out/sgp4-report.json.
 */
class Sgp4ReferenceTest {
    @Test
    fun matchesReference() {
        val text = javaClass.classLoader!!.getResourceAsStream("sgp4_vectors.tsv")!!.bufferedReader().readText()
        var sat: Satrec? = null
        var group = ""
        val maxPos = HashMap<String, Double>()
        val maxVel = HashMap<String, Double>()
        val points = HashMap<String, Int>()
        var errAgree = 0
        var errDisagree = 0
        var sats = 0
        var worst = ""
        var worstPos = 0.0
        var nanos = 0L
        for (line in text.lineSequence()) {
            if (line.isEmpty()) continue
            val f = line.split('\t')
            if (f[0] == "S") {
                group = f[10]
                sat = Satrec.from(
                    GpElements(
                        noradId = f[1].toInt(), name = "", epochJd = f[2].toDouble(), meanMotion = f[3].toDouble(),
                        eccentricity = f[4].toDouble(), inclinationDeg = f[5].toDouble(), raanDeg = f[6].toDouble(),
                        argPerigeeDeg = f[7].toDouble(), meanAnomalyDeg = f[8].toDouble(), bstar = f[9].toDouble(),
                    )
                )
                sats++
            } else {
                val s = sat!!
                val t = f[1].toDouble()
                val refErr = f[2].toInt()
                val t0 = System.nanoTime()
                val st = Sgp4.propagate(s, t)
                nanos += System.nanoTime() - t0
                if (refErr != 0 || st == null) {
                    if ((refErr != 0) == (st == null)) errAgree++ else errDisagree++
                    continue
                }
                val dx = st.rx - f[3].toDouble(); val dy = st.ry - f[4].toDouble(); val dz = st.rz - f[5].toDouble()
                val dvx = st.vx - f[6].toDouble(); val dvy = st.vy - f[7].toDouble(); val dvz = st.vz - f[8].toDouble()
                val dp = sqrt(dx * dx + dy * dy + dz * dz)
                val dv = sqrt(dvx * dvx + dvy * dvy + dvz * dvz)
                maxPos[group] = max(maxPos[group] ?: 0.0, dp)
                maxVel[group] = max(maxVel[group] ?: 0.0, dv)
                points[group] = (points[group] ?: 0) + 1
                if (dp > worstPos) { worstPos = dp; worst = "${s.noradId} t=$t" }
            }
        }
        val total = points.values.sum()
        val json = buildString {
            append("{\n")
            append("  \"reference\": \"python-sgp4 2.27 (Vallado C++ SGP4, WGS-72, improved mode)\",\n")
            append("  \"satellites\": $sats,\n")
            append("  \"points_compared\": $total,\n")
            for (g in points.keys.sorted()) {
                append("  \"$g\": {\"points\": ${points[g]}, \"max_position_error_km\": ${maxPos[g]}, \"max_velocity_error_km_s\": ${maxVel[g]}},\n")
            }
            append("  \"error_codes_agree\": $errAgree,\n")
            append("  \"error_codes_disagree\": $errDisagree,\n")
            append("  \"worst_case\": \"$worst\",\n")
            append("  \"mean_propagate_us_jvm\": ${nanos / 1000.0 / (total + errAgree + errDisagree)}\n")
            append("}\n")
        }
        println(json)
        File("../out").mkdirs()
        File("../out/sgp4-report.json").writeText(json)
        assertTrue("max position error $worstPos km at $worst", worstPos < 1e-3)
        assertTrue("error code mismatches: $errDisagree", errDisagree == 0)
    }
}
