/*
 * SGP4/SDP4 orbit propagator in pure Kotlin.
 *
 * Port of the Python "sgp4" package's pure-Python propagation.py
 * (Copyright (c) 2012-2024 Brandon Rhodes, MIT License), which follows
 * David Vallado's reference implementation from "Revisiting Spacetrack
 * Report #3" (AIAA 2006-6753). See THIRD_PARTY_NOTICES.md.
 * Accuracy against the reference is measured in Sgp4ReferenceTest.
 */
package fi.toukoursin.overhead.orbit

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private const val TWOPI = 2.0 * PI
private const val DEG2RAD = PI / 180.0
private const val X2O3 = 2.0 / 3.0

/** Python's float modulo (result has the sign of the divisor). */
private fun pmod(a: Double, b: Double): Double {
    val r = a % b
    return if (r < 0.0) r + b else r
}

/** Gravity model constants (WGS-72, the model the GP element sets are fitted with). */
object Wgs72 {
    const val MU = 398600.8
    const val RADIUS_EARTH_KM = 6378.135
    val XKE = 60.0 / sqrt(RADIUS_EARTH_KM * RADIUS_EARTH_KM * RADIUS_EARTH_KM / MU)
    val TUMIN = 1.0 / XKE
    const val J2 = 0.001082616
    const val J3 = -0.00000253881
    const val J4 = -0.00000165597
    const val J3OJ2 = J3 / J2
}

/** Mean orbital elements of one object, as published in a CelesTrak GP (OMM) record. */
data class GpElements(
    val noradId: Int,
    val name: String,
    /** Epoch as a Julian date (UTC). */
    val epochJd: Double,
    /** Revolutions per day. */
    val meanMotion: Double,
    val eccentricity: Double,
    val inclinationDeg: Double,
    val raanDeg: Double,
    val argPerigeeDeg: Double,
    val meanAnomalyDeg: Double,
    val bstar: Double,
    /** rev/day^2 (already divided by 2, as in the TLE/OMM field). */
    val meanMotionDot: Double = 0.0,
    /** rev/day^3 (already divided by 6). */
    val meanMotionDdot: Double = 0.0,
)

/** Propagation state for one satellite (fields named as in Vallado's code). */
class Satrec private constructor() {
    var noradId = 0
    var error = 0
    var epochJd = 0.0
    internal var opsmode = 'i'
    internal var method = 'n'
    internal var init = 'y'
    internal var isimp = 0
    internal var irez = 0
    internal var aycof = 0.0; internal var con41 = 0.0; internal var cc1 = 0.0; internal var cc4 = 0.0
    internal var cc5 = 0.0; internal var d2 = 0.0; internal var d3 = 0.0; internal var d4 = 0.0
    internal var delmo = 0.0; internal var eta = 0.0; internal var argpdot = 0.0; internal var omgcof = 0.0
    internal var sinmao = 0.0; internal var t = 0.0; internal var t2cof = 0.0; internal var t3cof = 0.0
    internal var t4cof = 0.0; internal var t5cof = 0.0; internal var x1mth2 = 0.0; internal var x7thm1 = 0.0
    internal var mdot = 0.0; internal var nodedot = 0.0; internal var xlcof = 0.0; internal var xmcof = 0.0
    internal var nodecf = 0.0
    internal var d2201 = 0.0; internal var d2211 = 0.0; internal var d3210 = 0.0; internal var d3222 = 0.0
    internal var d4410 = 0.0; internal var d4422 = 0.0; internal var d5220 = 0.0; internal var d5232 = 0.0
    internal var d5421 = 0.0; internal var d5433 = 0.0; internal var dedt = 0.0; internal var del1 = 0.0
    internal var del2 = 0.0; internal var del3 = 0.0; internal var didt = 0.0; internal var dmdt = 0.0
    internal var dnodt = 0.0; internal var domdt = 0.0; internal var e3 = 0.0; internal var ee2 = 0.0
    internal var peo = 0.0; internal var pgho = 0.0; internal var pho = 0.0; internal var pinco = 0.0
    internal var plo = 0.0; internal var se2 = 0.0; internal var se3 = 0.0; internal var sgh2 = 0.0
    internal var sgh3 = 0.0; internal var sgh4 = 0.0; internal var sh2 = 0.0; internal var sh3 = 0.0
    internal var si2 = 0.0; internal var si3 = 0.0; internal var sl2 = 0.0; internal var sl3 = 0.0
    internal var sl4 = 0.0; internal var gsto = 0.0; internal var xfact = 0.0; internal var xgh2 = 0.0
    internal var xgh3 = 0.0; internal var xgh4 = 0.0; internal var xh2 = 0.0; internal var xh3 = 0.0
    internal var xi2 = 0.0; internal var xi3 = 0.0; internal var xl2 = 0.0; internal var xl3 = 0.0
    internal var xl4 = 0.0; internal var xlamo = 0.0; internal var zmol = 0.0; internal var zmos = 0.0
    internal var atime = 0.0; internal var xli = 0.0; internal var xni = 0.0
    internal var bstar = 0.0; internal var ecco = 0.0; internal var argpo = 0.0; internal var inclo = 0.0
    internal var mo = 0.0; internal var noKozai = 0.0; internal var nodeo = 0.0; internal var noUnkozai = 0.0
    /** Semi-major axis in Earth radii. */
    var a = 0.0
        internal set
    /** Orbital period in minutes. */
    val periodMinutes: Double get() = TWOPI / noUnkozai

    companion object {
        /** Initialise from GP elements (improved operation mode, WGS-72), like Satrec.twoline2rv. */
        fun from(el: GpElements): Satrec {
            val s = Satrec()
            s.noradId = el.noradId
            s.epochJd = el.epochJd
            val xpdotp = 1440.0 / TWOPI
            val noKozai = el.meanMotion / xpdotp
            Sgp4.init(
                s, el.epochJd - 2433281.5, el.bstar,
                el.eccentricity, el.argPerigeeDeg * DEG2RAD, el.inclinationDeg * DEG2RAD,
                el.meanAnomalyDeg * DEG2RAD, noKozai, el.raanDeg * DEG2RAD,
            )
            return s
        }
    }
}

/** Position (km) and velocity (km/s) in the TEME frame. */
class StateTeme(val rx: Double, val ry: Double, val rz: Double, val vx: Double, val vy: Double, val vz: Double)

object Sgp4 {

    /** Greenwich sidereal time (radians) for a UT1 Julian date, as in Vallado's gstime. */
    fun gstime(jdut1: Double): Double {
        val tut1 = (jdut1 - 2451545.0) / 36525.0
        var temp = -6.2e-6 * tut1 * tut1 * tut1 + 0.093104 * tut1 * tut1 +
            (876600.0 * 3600 + 8640184.812866) * tut1 + 67310.54841
        temp = pmod(temp * DEG2RAD / 240.0, TWOPI)
        if (temp < 0.0) temp += TWOPI
        return temp
    }

    /** Propagate to a Julian date (UTC). Returns null when the model reports an error. */
    fun propagateJd(s: Satrec, jd: Double): StateTeme? = propagate(s, (jd - s.epochJd) * 1440.0)

    private fun dpper(s: Satrec, init: Char, ep0: Double, inclp0: Double, nodep0: Double, argpp0: Double, mp0: Double, out: DoubleArray) {
        var ep = ep0; var inclp = inclp0; var nodep = nodep0; var argpp = argpp0; var mp = mp0
        val zns = 1.19459e-5; val zes = 0.01675; val znl = 1.5835218e-4; val zel = 0.05490
        var zm = s.zmos + zns * s.t
        if (init == 'y') zm = s.zmos
        var zf = zm + 2.0 * zes * sin(zm)
        var sinzf = sin(zf)
        var f2 = 0.5 * sinzf * sinzf - 0.25
        var f3 = -0.5 * sinzf * cos(zf)
        val ses = s.se2 * f2 + s.se3 * f3
        val sis = s.si2 * f2 + s.si3 * f3
        val sls = s.sl2 * f2 + s.sl3 * f3 + s.sl4 * sinzf
        val sghs = s.sgh2 * f2 + s.sgh3 * f3 + s.sgh4 * sinzf
        val shs = s.sh2 * f2 + s.sh3 * f3
        zm = s.zmol + znl * s.t
        if (init == 'y') zm = s.zmol
        zf = zm + 2.0 * zel * sin(zm)
        sinzf = sin(zf)
        f2 = 0.5 * sinzf * sinzf - 0.25
        f3 = -0.5 * sinzf * cos(zf)
        val sel = s.ee2 * f2 + s.e3 * f3
        val sil = s.xi2 * f2 + s.xi3 * f3
        val sll = s.xl2 * f2 + s.xl3 * f3 + s.xl4 * sinzf
        val sghl = s.xgh2 * f2 + s.xgh3 * f3 + s.xgh4 * sinzf
        val shll = s.xh2 * f2 + s.xh3 * f3
        var pe = ses + sel
        var pinc = sis + sil
        var pl = sls + sll
        var pgh = sghs + sghl
        var ph = shs + shll
        if (init == 'n') {
            pe -= s.peo; pinc -= s.pinco; pl -= s.plo; pgh -= s.pgho; ph -= s.pho
            inclp += pinc
            ep += pe
            val sinip = sin(inclp)
            val cosip = cos(inclp)
            if (inclp >= 0.2) {
                ph /= sinip
                pgh -= cosip * ph
                argpp += pgh
                nodep += ph
                mp += pl
            } else {
                val sinop = sin(nodep)
                val cosop = cos(nodep)
                var alfdp = sinip * sinop
                var betdp = sinip * cosop
                val dalf = ph * cosop + pinc * cosip * sinop
                val dbet = -ph * sinop + pinc * cosip * cosop
                alfdp += dalf
                betdp += dbet
                nodep %= TWOPI  // truncated modulo, as in the reference
                if (nodep < 0.0 && s.opsmode == 'a') nodep += TWOPI
                val xls = mp + argpp + pl + pgh + (cosip - pinc * sinip) * nodep
                val xnoh = nodep
                nodep = atan2(alfdp, betdp)
                if (nodep < 0.0 && s.opsmode == 'a') nodep += TWOPI
                if (abs(xnoh - nodep) > PI) {
                    if (nodep < xnoh) nodep += TWOPI else nodep -= TWOPI
                }
                mp += pl
                argpp = xls - mp - cosip * nodep
            }
        }
        out[0] = ep; out[1] = inclp; out[2] = nodep; out[3] = argpp; out[4] = mp
    }

    /** Outputs of dscom that dsinit needs and that are not stored on the Satrec. */
    private class Dscom {
        var sinim = 0.0; var cosim = 0.0; var em = 0.0; var emsq = 0.0
        var s1 = 0.0; var s2 = 0.0; var s3 = 0.0; var s4 = 0.0; var s5 = 0.0
        var ss1 = 0.0; var ss2 = 0.0; var ss3 = 0.0; var ss4 = 0.0; var ss5 = 0.0
        var sz1 = 0.0; var sz3 = 0.0; var sz11 = 0.0; var sz13 = 0.0; var sz21 = 0.0; var sz23 = 0.0
        var sz31 = 0.0; var sz33 = 0.0; var nm = 0.0
        var z1 = 0.0; var z3 = 0.0; var z11 = 0.0; var z13 = 0.0; var z21 = 0.0; var z23 = 0.0
        var z31 = 0.0; var z33 = 0.0
    }

    private fun dscom(epoch: Double, ep: Double, argpp: Double, tc: Double, inclp: Double, nodep: Double, np: Double, s: Satrec): Dscom {
        val d = Dscom()
        val zes = 0.01675; val zel = 0.05490; val c1ss = 2.9864797e-6; val c1l = 4.7968065e-7
        val zsinis = 0.39785416; val zcosis = 0.91744867; val zcosgs = 0.1945905; val zsings = -0.98088458
        val nm = np
        val em = ep
        val snodm = sin(nodep); val cnodm = cos(nodep)
        val sinomm = sin(argpp); val cosomm = cos(argpp)
        val sinim = sin(inclp); val cosim = cos(inclp)
        val emsq = em * em
        val betasq = 1.0 - emsq
        val rtemsq = sqrt(betasq)
        s.peo = 0.0; s.pinco = 0.0; s.plo = 0.0; s.pgho = 0.0; s.pho = 0.0
        val day = epoch + 18261.5 + tc / 1440.0
        val xnodce = pmod(4.5236020 - 9.2422029e-4 * day, TWOPI)
        val stem = sin(xnodce); val ctem = cos(xnodce)
        val zcosil = 0.91375164 - 0.03568096 * ctem
        val zsinil = sqrt(1.0 - zcosil * zcosil)
        val zsinhl = 0.089683511 * stem / zsinil
        val zcoshl = sqrt(1.0 - zsinhl * zsinhl)
        val gam = 5.8351514 + 0.0019443680 * day
        var zx = 0.39785416 * stem / zsinil
        val zy = zcoshl * ctem + 0.91744867 * zsinhl * stem
        zx = atan2(zx, zy)
        zx = gam + zx - xnodce
        val zcosgl = cos(zx); val zsingl = sin(zx)
        var zcosg = zcosgs; var zsing = zsings; var zcosi = zcosis; var zsini = zsinis
        var zcosh = cnodm; var zsinh = snodm
        var cc = c1ss
        val xnoi = 1.0 / nm
        var s1 = 0.0; var s2 = 0.0; var s3 = 0.0; var s4 = 0.0; var s5 = 0.0; var s6 = 0.0; var s7 = 0.0
        var z1 = 0.0; var z2 = 0.0; var z3 = 0.0; var z11 = 0.0; var z12 = 0.0; var z13 = 0.0
        var z21 = 0.0; var z22 = 0.0; var z23 = 0.0; var z31 = 0.0; var z32 = 0.0; var z33 = 0.0
        var ss1 = 0.0; var ss2 = 0.0; var ss3 = 0.0; var ss4 = 0.0; var ss5 = 0.0; var ss6 = 0.0; var ss7 = 0.0
        var sz1 = 0.0; var sz2 = 0.0; var sz3 = 0.0; var sz11 = 0.0; var sz12 = 0.0; var sz13 = 0.0
        var sz21 = 0.0; var sz22 = 0.0; var sz23 = 0.0; var sz31 = 0.0; var sz32 = 0.0; var sz33 = 0.0
        for (lsflg in 1..2) {
            val a1 = zcosg * zcosh + zsing * zcosi * zsinh
            val a3 = -zsing * zcosh + zcosg * zcosi * zsinh
            val a7 = -zcosg * zsinh + zsing * zcosi * zcosh
            val a8 = zsing * zsini
            val a9 = zsing * zsinh + zcosg * zcosi * zcosh
            val a10 = zcosg * zsini
            val a2 = cosim * a7 + sinim * a8
            val a4 = cosim * a9 + sinim * a10
            val a5 = -sinim * a7 + cosim * a8
            val a6 = -sinim * a9 + cosim * a10
            val x1 = a1 * cosomm + a2 * sinomm
            val x2 = a3 * cosomm + a4 * sinomm
            val x3 = -a1 * sinomm + a2 * cosomm
            val x4 = -a3 * sinomm + a4 * cosomm
            val x5 = a5 * sinomm
            val x6 = a6 * sinomm
            val x7 = a5 * cosomm
            val x8 = a6 * cosomm
            z31 = 12.0 * x1 * x1 - 3.0 * x3 * x3
            z32 = 24.0 * x1 * x2 - 6.0 * x3 * x4
            z33 = 12.0 * x2 * x2 - 3.0 * x4 * x4
            z1 = 3.0 * (a1 * a1 + a2 * a2) + z31 * emsq
            z2 = 6.0 * (a1 * a3 + a2 * a4) + z32 * emsq
            z3 = 3.0 * (a3 * a3 + a4 * a4) + z33 * emsq
            z11 = -6.0 * a1 * a5 + emsq * (-24.0 * x1 * x7 - 6.0 * x3 * x5)
            z12 = -6.0 * (a1 * a6 + a3 * a5) + emsq * (-24.0 * (x2 * x7 + x1 * x8) - 6.0 * (x3 * x6 + x4 * x5))
            z13 = -6.0 * a3 * a6 + emsq * (-24.0 * x2 * x8 - 6.0 * x4 * x6)
            z21 = 6.0 * a2 * a5 + emsq * (24.0 * x1 * x5 - 6.0 * x3 * x7)
            z22 = 6.0 * (a4 * a5 + a2 * a6) + emsq * (24.0 * (x2 * x5 + x1 * x6) - 6.0 * (x4 * x7 + x3 * x8))
            z23 = 6.0 * a4 * a6 + emsq * (24.0 * x2 * x6 - 6.0 * x4 * x8)
            z1 = z1 + z1 + betasq * z31
            z2 = z2 + z2 + betasq * z32
            z3 = z3 + z3 + betasq * z33
            s3 = cc * xnoi
            s2 = -0.5 * s3 / rtemsq
            s4 = s3 * rtemsq
            s1 = -15.0 * em * s4
            s5 = x1 * x3 + x2 * x4
            s6 = x2 * x3 + x1 * x4
            s7 = x2 * x4 - x1 * x3
            if (lsflg == 1) {
                ss1 = s1; ss2 = s2; ss3 = s3; ss4 = s4; ss5 = s5; ss6 = s6; ss7 = s7
                sz1 = z1; sz2 = z2; sz3 = z3; sz11 = z11; sz12 = z12; sz13 = z13
                sz21 = z21; sz22 = z22; sz23 = z23; sz31 = z31; sz32 = z32; sz33 = z33
                zcosg = zcosgl; zsing = zsingl; zcosi = zcosil; zsini = zsinil
                zcosh = zcoshl * cnodm + zsinhl * snodm
                zsinh = snodm * zcoshl - cnodm * zsinhl
                cc = c1l
            }
        }
        s.zmol = pmod(4.7199672 + 0.22997150 * day - gam, TWOPI)
        s.zmos = pmod(6.2565837 + 0.017201977 * day, TWOPI)
        s.se2 = 2.0 * ss1 * ss6
        s.se3 = 2.0 * ss1 * ss7
        s.si2 = 2.0 * ss2 * sz12
        s.si3 = 2.0 * ss2 * (sz13 - sz11)
        s.sl2 = -2.0 * ss3 * sz2
        s.sl3 = -2.0 * ss3 * (sz3 - sz1)
        s.sl4 = -2.0 * ss3 * (-21.0 - 9.0 * emsq) * zes
        s.sgh2 = 2.0 * ss4 * sz32
        s.sgh3 = 2.0 * ss4 * (sz33 - sz31)
        s.sgh4 = -18.0 * ss4 * zes
        s.sh2 = -2.0 * ss2 * sz22
        s.sh3 = -2.0 * ss2 * (sz23 - sz21)
        s.ee2 = 2.0 * s1 * s6
        s.e3 = 2.0 * s1 * s7
        s.xi2 = 2.0 * s2 * z12
        s.xi3 = 2.0 * s2 * (z13 - z11)
        s.xl2 = -2.0 * s3 * z2
        s.xl3 = -2.0 * s3 * (z3 - z1)
        s.xl4 = -2.0 * s3 * (-21.0 - 9.0 * emsq) * zel
        s.xgh2 = 2.0 * s4 * z32
        s.xgh3 = 2.0 * s4 * (z33 - z31)
        s.xgh4 = -18.0 * s4 * zel
        s.xh2 = -2.0 * s2 * z22
        s.xh3 = -2.0 * s2 * (z23 - z21)
        d.sinim = sinim; d.cosim = cosim; d.em = em; d.emsq = emsq
        d.s1 = s1; d.s2 = s2; d.s3 = s3; d.s4 = s4; d.s5 = s5
        d.ss1 = ss1; d.ss2 = ss2; d.ss3 = ss3; d.ss4 = ss4; d.ss5 = ss5
        d.sz1 = sz1; d.sz3 = sz3; d.sz11 = sz11; d.sz13 = sz13; d.sz21 = sz21; d.sz23 = sz23
        d.sz31 = sz31; d.sz33 = sz33; d.nm = nm
        d.z1 = z1; d.z3 = z3; d.z11 = z11; d.z13 = z13; d.z21 = z21; d.z23 = z23; d.z31 = z31; d.z33 = z33
        return d
    }

    private fun dsinit(s: Satrec, d: Dscom, tc: Double, xpidot: Double, eccsq: Double, inclm0: Double) {
        val q22 = 1.7891679e-6; val q31 = 2.1460748e-6; val q33 = 2.2123015e-7
        val root22 = 1.7891679e-6; val root44 = 7.3636953e-9; val root54 = 2.1765803e-9
        val rptim = 4.37526908801129966e-3; val root32 = 3.7393792e-7; val root52 = 1.1428639e-7
        val znl = 1.5835218e-4; val zns = 1.19459e-5
        val cosim = d.cosim; val sinim = d.sinim
        var emsq = d.emsq
        var em = d.em
        val nm = d.nm
        val inclm = inclm0
        s.irez = 0
        if (0.0034906585 < nm && nm < 0.0052359877) s.irez = 1
        if (8.26e-3 <= nm && nm <= 9.24e-3 && em >= 0.5) s.irez = 2
        val ses = d.ss1 * zns * d.ss5
        val sis = d.ss2 * zns * (d.sz11 + d.sz13)
        val sls = -zns * d.ss3 * (d.sz1 + d.sz3 - 14.0 - 6.0 * emsq)
        val sghs = d.ss4 * zns * (d.sz31 + d.sz33 - 6.0)
        var shs = -zns * d.ss2 * (d.sz21 + d.sz23)
        if (inclm < 5.2359877e-2 || inclm > PI - 5.2359877e-2) shs = 0.0
        if (sinim != 0.0) shs /= sinim
        val sgs = sghs - cosim * shs
        s.dedt = ses + d.s1 * znl * d.s5
        s.didt = sis + d.s2 * znl * (d.z11 + d.z13)
        s.dmdt = sls - znl * d.s3 * (d.z1 + d.z3 - 14.0 - 6.0 * emsq)
        val sghl = d.s4 * znl * (d.z31 + d.z33 - 6.0)
        var shll = -znl * d.s2 * (d.z21 + d.z23)
        if (inclm < 5.2359877e-2 || inclm > PI - 5.2359877e-2) shll = 0.0
        s.domdt = sgs + sghl
        s.dnodt = shs
        if (sinim != 0.0) {
            s.domdt -= cosim / sinim * shll
            s.dnodt += shll / sinim
        }
        val dndt = 0.0
        val theta = pmod(s.gsto + tc * rptim, TWOPI)
        // em/inclm/argpm/nodem/mm advance by t = 0 at init, so they are unchanged here.
        if (s.irez != 0) {
            val aonv = (nm / s.xke).pow(X2O3)
            if (s.irez == 2) {
                val cosisq = cosim * cosim
                val emo = em
                em = s.ecco
                val emsqo = emsq
                emsq = eccsq
                val eoc = em * emsq
                val g201 = -0.306 - (em - 0.64) * 0.440
                val g211: Double; val g310: Double; val g322: Double; val g410: Double; val g422: Double; val g520: Double
                if (em <= 0.65) {
                    g211 = 3.616 - 13.2470 * em + 16.2900 * emsq
                    g310 = -19.302 + 117.3900 * em - 228.4190 * emsq + 156.5910 * eoc
                    g322 = -18.9068 + 109.7927 * em - 214.6334 * emsq + 146.5816 * eoc
                    g410 = -41.122 + 242.6940 * em - 471.0940 * emsq + 313.9530 * eoc
                    g422 = -146.407 + 841.8800 * em - 1629.014 * emsq + 1083.4350 * eoc
                    g520 = -532.114 + 3017.977 * em - 5740.032 * emsq + 3708.2760 * eoc
                } else {
                    g211 = -72.099 + 331.819 * em - 508.738 * emsq + 266.724 * eoc
                    g310 = -346.844 + 1582.851 * em - 2415.925 * emsq + 1246.113 * eoc
                    g322 = -342.585 + 1554.908 * em - 2366.899 * emsq + 1215.972 * eoc
                    g410 = -1052.797 + 4758.686 * em - 7193.992 * emsq + 3651.957 * eoc
                    g422 = -3581.690 + 16178.110 * em - 24462.770 * emsq + 12422.520 * eoc
                    g520 = if (em > 0.715) -5149.66 + 29936.92 * em - 54087.36 * emsq + 31324.56 * eoc
                    else 1464.74 - 4664.75 * em + 3763.64 * emsq
                }
                val g533: Double; val g521: Double; val g532: Double
                if (em < 0.7) {
                    g533 = -919.22770 + 4988.6100 * em - 9064.7700 * emsq + 5542.21 * eoc
                    g521 = -822.71072 + 4568.6173 * em - 8491.4146 * emsq + 5337.524 * eoc
                    g532 = -853.66600 + 4690.2500 * em - 8624.7700 * emsq + 5341.4 * eoc
                } else {
                    g533 = -37995.780 + 161616.52 * em - 229838.20 * emsq + 109377.94 * eoc
                    g521 = -51752.104 + 218913.95 * em - 309468.16 * emsq + 146349.42 * eoc
                    g532 = -40023.880 + 170470.89 * em - 242699.48 * emsq + 115605.82 * eoc
                }
                val sini2 = sinim * sinim
                val f220 = 0.75 * (1.0 + 2.0 * cosim + cosisq)
                val f221 = 1.5 * sini2
                val f321 = 1.875 * sinim * (1.0 - 2.0 * cosim - 3.0 * cosisq)
                val f322 = -1.875 * sinim * (1.0 + 2.0 * cosim - 3.0 * cosisq)
                val f441 = 35.0 * sini2 * f220
                val f442 = 39.3750 * sini2 * sini2
                val f522 = 9.84375 * sinim * (sini2 * (1.0 - 2.0 * cosim - 5.0 * cosisq) +
                    0.33333333 * (-2.0 + 4.0 * cosim + 6.0 * cosisq))
                val f523 = sinim * (4.92187512 * sini2 * (-2.0 - 4.0 * cosim + 10.0 * cosisq) +
                    6.56250012 * (1.0 + 2.0 * cosim - 3.0 * cosisq))
                val f542 = 29.53125 * sinim * (2.0 - 8.0 * cosim + cosisq * (-12.0 + 8.0 * cosim + 10.0 * cosisq))
                val f543 = 29.53125 * sinim * (-2.0 - 8.0 * cosim + cosisq * (12.0 + 8.0 * cosim - 10.0 * cosisq))
                val xno2 = nm * nm
                val ainv2 = aonv * aonv
                var temp1 = 3.0 * xno2 * ainv2
                var temp = temp1 * root22
                s.d2201 = temp * f220 * g201
                s.d2211 = temp * f221 * g211
                temp1 *= aonv
                temp = temp1 * root32
                s.d3210 = temp * f321 * g310
                s.d3222 = temp * f322 * g322
                temp1 *= aonv
                temp = 2.0 * temp1 * root44
                s.d4410 = temp * f441 * g410
                s.d4422 = temp * f442 * g422
                temp1 *= aonv
                temp = temp1 * root52
                s.d5220 = temp * f522 * g520
                s.d5232 = temp * f523 * g532
                temp = 2.0 * temp1 * root54
                s.d5421 = temp * f542 * g521
                s.d5433 = temp * f543 * g533
                s.xlamo = pmod(s.mo + s.nodeo + s.nodeo - theta - theta, TWOPI)
                s.xfact = s.mdot + s.dmdt + 2.0 * (s.nodedot + s.dnodt - rptim) - s.noUnkozai
                em = emo
                emsq = emsqo
            }
            if (s.irez == 1) {
                val g200 = 1.0 + emsq * (-2.5 + 0.8125 * emsq)
                val g310 = 1.0 + 2.0 * emsq
                val g300 = 1.0 + emsq * (-6.0 + 6.60937 * emsq)
                val f220 = 0.75 * (1.0 + cosim) * (1.0 + cosim)
                val f311 = 0.9375 * sinim * sinim * (1.0 + 3.0 * cosim) - 0.75 * (1.0 + cosim)
                var f330 = 1.0 + cosim
                f330 = 1.875 * f330 * f330 * f330
                s.del1 = 3.0 * nm * nm * aonv * aonv
                s.del2 = 2.0 * s.del1 * f220 * g200 * q22
                s.del3 = 3.0 * s.del1 * f330 * g300 * q33 * aonv
                s.del1 = s.del1 * f311 * g310 * q31 * aonv
                s.xlamo = pmod(s.mo + s.nodeo + s.argpo - theta, TWOPI)
                s.xfact = s.mdot + xpidot - rptim + s.dmdt + s.domdt + s.dnodt - s.noUnkozai
            }
            s.xli = s.xlamo
            s.xni = s.noUnkozai
            s.atime = 0.0
        }
        @Suppress("UNUSED_VARIABLE") val unused = dndt
    }

    /** Deep-space secular and resonance terms. Returns [em, argpm, inclm, mm, nodem, nm]. */
    private fun dspace(s: Satrec, t: Double, tc: Double, em0: Double, argpm0: Double, inclm0: Double, mm0: Double, nodem0: Double, nm0: Double, out: DoubleArray) {
        val fasx2 = 0.13130908; val fasx4 = 2.8843198; val fasx6 = 0.37448087
        val g22 = 5.7686396; val g32 = 0.95240898; val g44 = 1.8014998; val g52 = 1.0508330; val g54 = 4.4108898
        val rptim = 4.37526908801129966e-3
        val stepp = 720.0; val stepn = -720.0; val step2 = 259200.0
        var dndt: Double
        val theta = pmod(s.gsto + tc * rptim, TWOPI)
        val em = em0 + s.dedt * t
        val inclm = inclm0 + s.didt * t
        val argpm = argpm0 + s.domdt * t
        val nodem = nodem0 + s.dnodt * t
        var mm = mm0 + s.dmdt * t
        var nm = nm0
        var ft = 0.0
        if (s.irez != 0) {
            if (s.atime == 0.0 || t * s.atime <= 0.0 || abs(t) < abs(s.atime)) {
                s.atime = 0.0
                s.xni = s.noUnkozai
                s.xli = s.xlamo
            }
            val delt = if (t > 0.0) stepp else stepn
            var iretn = 381
            var xndt = 0.0; var xldot = 0.0; var xnddt = 0.0
            while (iretn == 381) {
                if (s.irez != 2) {
                    xndt = s.del1 * sin(s.xli - fasx2) + s.del2 * sin(2.0 * (s.xli - fasx4)) +
                        s.del3 * sin(3.0 * (s.xli - fasx6))
                    xldot = s.xni + s.xfact
                    xnddt = s.del1 * cos(s.xli - fasx2) + 2.0 * s.del2 * cos(2.0 * (s.xli - fasx4)) +
                        3.0 * s.del3 * cos(3.0 * (s.xli - fasx6))
                    xnddt *= xldot
                } else {
                    val xomi = s.argpo + s.argpdot * s.atime
                    val x2omi = xomi + xomi
                    val x2li = s.xli + s.xli
                    xndt = s.d2201 * sin(x2omi + s.xli - g22) + s.d2211 * sin(s.xli - g22) +
                        s.d3210 * sin(xomi + s.xli - g32) + s.d3222 * sin(-xomi + s.xli - g32) +
                        s.d4410 * sin(x2omi + x2li - g44) + s.d4422 * sin(x2li - g44) +
                        s.d5220 * sin(xomi + s.xli - g52) + s.d5232 * sin(-xomi + s.xli - g52) +
                        s.d5421 * sin(xomi + x2li - g54) + s.d5433 * sin(-xomi + x2li - g54)
                    xldot = s.xni + s.xfact
                    xnddt = s.d2201 * cos(x2omi + s.xli - g22) + s.d2211 * cos(s.xli - g22) +
                        s.d3210 * cos(xomi + s.xli - g32) + s.d3222 * cos(-xomi + s.xli - g32) +
                        s.d5220 * cos(xomi + s.xli - g52) + s.d5232 * cos(-xomi + s.xli - g52) +
                        2.0 * (s.d4410 * cos(x2omi + x2li - g44) + s.d4422 * cos(x2li - g44) +
                            s.d5421 * cos(xomi + x2li - g54) + s.d5433 * cos(-xomi + x2li - g54))
                    xnddt *= xldot
                }
                if (abs(t - s.atime) >= stepp) {
                    iretn = 381
                } else {
                    ft = t - s.atime
                    iretn = 0
                }
                if (iretn == 381) {
                    s.xli = s.xli + xldot * delt + xndt * step2
                    s.xni = s.xni + xndt * delt + xnddt * step2
                    s.atime += delt
                }
            }
            nm = s.xni + xndt * ft + xnddt * ft * ft * 0.5
            val xl = s.xli + xldot * ft + xndt * ft * ft * 0.5
            if (s.irez != 1) {
                mm = xl - 2.0 * nodem + 2.0 * theta
            } else {
                mm = xl - nodem - argpm + theta
            }
            dndt = nm - s.noUnkozai
            nm = s.noUnkozai + dndt
        }
        out[0] = em; out[1] = argpm; out[2] = inclm; out[3] = mm; out[4] = nodem; out[5] = nm
    }

    internal fun init(
        s: Satrec, epoch: Double, xbstar: Double, xecco: Double, xargpo: Double,
        xinclo: Double, xmo: Double, xnoKozai: Double, xnodeo: Double,
    ) {
        val temp4 = 1.5e-12
        s.opsmode = 'i'
        s.bstar = xbstar; s.ecco = xecco; s.argpo = xargpo; s.inclo = xinclo; s.mo = xmo
        s.noKozai = xnoKozai; s.nodeo = xnodeo
        s.error = 0
        val radius = Wgs72.RADIUS_EARTH_KM
        val ss = 78.0 / radius + 1.0
        val qzms2ttemp = (120.0 - 78.0) / radius
        val qzms2t = qzms2ttemp * qzms2ttemp * qzms2ttemp * qzms2ttemp
        s.init = 'y'
        s.t = 0.0

        // initl
        val eccsq = s.ecco * s.ecco
        val omeosq = 1.0 - eccsq
        val rteosq = sqrt(omeosq)
        val cosio = cos(s.inclo)
        val cosio2 = cosio * cosio
        val ak = (s.xke / s.noKozai).pow(X2O3)
        val d1 = 0.75 * s.j2 * (3.0 * cosio2 - 1.0) / (rteosq * omeosq)
        var del = d1 / (ak * ak)
        val adel = ak * (1.0 - del * del - del * (1.0 / 3.0 + 134.0 * del * del / 81.0))
        del = d1 / (adel * adel)
        s.noUnkozai = s.noKozai / (1.0 + del)
        val ao = (s.xke / s.noUnkozai).pow(X2O3)
        val sinio = sin(s.inclo)
        val po = ao * omeosq
        val con42 = 1.0 - 5.0 * cosio2
        s.con41 = -con42 - cosio2 - cosio2
        val posq = po * po
        val rp = ao * (1.0 - s.ecco)
        s.method = 'n'
        s.gsto = gstime(epoch + 2433281.5)

        s.a = (s.noUnkozai * s.tumin).pow(-2.0 / 3.0)
        if (omeosq >= 0.0 || s.noUnkozai >= 0.0) {
            s.isimp = 0
            if (rp < 220.0 / radius + 1.0) s.isimp = 1
            var sfour = ss
            var qzms24 = qzms2t
            val perige = (rp - 1.0) * radius
            if (perige < 156.0) {
                sfour = perige - 78.0
                if (perige < 98.0) sfour = 20.0
                val qzms24temp = (120.0 - sfour) / radius
                qzms24 = qzms24temp * qzms24temp * qzms24temp * qzms24temp
                sfour = sfour / radius + 1.0
            }
            val pinvsq = 1.0 / posq
            val tsi = 1.0 / (ao - sfour)
            s.eta = ao * s.ecco * tsi
            val etasq = s.eta * s.eta
            val eeta = s.ecco * s.eta
            val psisq = abs(1.0 - etasq)
            val coef = qzms24 * tsi.pow(4.0)
            val coef1 = coef / psisq.pow(3.5)
            val cc2 = coef1 * s.noUnkozai * (ao * (1.0 + 1.5 * etasq + eeta * (4.0 + etasq)) +
                0.375 * s.j2 * tsi / psisq * s.con41 * (8.0 + 3.0 * etasq * (8.0 + etasq)))
            s.cc1 = s.bstar * cc2
            var cc3 = 0.0
            if (s.ecco > 1.0e-4) cc3 = -2.0 * coef * tsi * s.j3oj2 * s.noUnkozai * sinio / s.ecco
            s.x1mth2 = 1.0 - cosio2
            s.cc4 = 2.0 * s.noUnkozai * coef1 * ao * omeosq *
                (s.eta * (2.0 + 0.5 * etasq) + s.ecco * (0.5 + 2.0 * etasq) - s.j2 * tsi / (ao * psisq) *
                    (-3.0 * s.con41 * (1.0 - 2.0 * eeta + etasq * (1.5 - 0.5 * eeta)) +
                        0.75 * s.x1mth2 * (2.0 * etasq - eeta * (1.0 + etasq)) * cos(2.0 * s.argpo)))
            s.cc5 = 2.0 * coef1 * ao * omeosq * (1.0 + 2.75 * (etasq + eeta) + eeta * etasq)
            val cosio4 = cosio2 * cosio2
            val temp1 = 1.5 * s.j2 * pinvsq * s.noUnkozai
            val temp2 = 0.5 * temp1 * s.j2 * pinvsq
            val temp3 = -0.46875 * s.j4 * pinvsq * pinvsq * s.noUnkozai
            s.mdot = s.noUnkozai + 0.5 * temp1 * rteosq * s.con41 +
                0.0625 * temp2 * rteosq * (13.0 - 78.0 * cosio2 + 137.0 * cosio4)
            s.argpdot = -0.5 * temp1 * con42 + 0.0625 * temp2 * (7.0 - 114.0 * cosio2 + 395.0 * cosio4) +
                temp3 * (3.0 - 36.0 * cosio2 + 49.0 * cosio4)
            val xhdot1 = -temp1 * cosio
            s.nodedot = xhdot1 + (0.5 * temp2 * (4.0 - 19.0 * cosio2) + 2.0 * temp3 * (3.0 - 7.0 * cosio2)) * cosio
            val xpidot = s.argpdot + s.nodedot
            s.omgcof = s.bstar * cc3 * cos(s.argpo)
            s.xmcof = 0.0
            if (s.ecco > 1.0e-4) s.xmcof = -X2O3 * coef * s.bstar / eeta
            s.nodecf = 3.5 * omeosq * xhdot1 * s.cc1
            s.t2cof = 1.5 * s.cc1
            s.xlcof = if (abs(cosio + 1.0) > 1.5e-12) -0.25 * s.j3oj2 * sinio * (3.0 + 5.0 * cosio) / (1.0 + cosio)
            else -0.25 * s.j3oj2 * sinio * (3.0 + 5.0 * cosio) / temp4
            s.aycof = -0.5 * s.j3oj2 * sinio
            val delmotemp = 1.0 + s.eta * cos(s.mo)
            s.delmo = delmotemp * delmotemp * delmotemp
            s.sinmao = sin(s.mo)
            s.x7thm1 = 7.0 * cosio2 - 1.0

            if (2 * PI / s.noUnkozai >= 225.0) {
                s.method = 'd'
                s.isimp = 1
                val tc = 0.0
                val inclm = s.inclo
                val d = dscom(epoch, s.ecco, s.argpo, tc, s.inclo, s.nodeo, s.noUnkozai, s)
                val o = DoubleArray(5)
                dpper(s, s.init, s.ecco, s.inclo, s.nodeo, s.argpo, s.mo, o)
                s.ecco = o[0]; s.inclo = o[1]; s.nodeo = o[2]; s.argpo = o[3]; s.mo = o[4]
                dsinit(s, d, tc, xpidot, eccsq, inclm)
            }
            if (s.isimp != 1) {
                val cc1sq = s.cc1 * s.cc1
                s.d2 = 4.0 * ao * tsi * cc1sq
                val temp = s.d2 * tsi * s.cc1 / 3.0
                s.d3 = (17.0 * ao + sfour) * temp
                s.d4 = 0.5 * temp * ao * tsi * (221.0 * ao + 31.0 * sfour) * s.cc1
                s.t3cof = s.d2 + 2.0 * cc1sq
                s.t4cof = 0.25 * (3.0 * s.d3 + s.cc1 * (12.0 * s.d2 + 10.0 * cc1sq))
                s.t5cof = 0.2 * (3.0 * s.d4 + 12.0 * s.cc1 * s.d3 + 6.0 * s.d2 * s.d2 + 15.0 * cc1sq * (2.0 * s.d2 + cc1sq))
            }
        }
        propagate(s, 0.0)
        s.init = 'n'
    }

    /** Propagate [tsince] minutes from epoch. Returns null on a model error (decayed, bad eccentricity...). */
    fun propagate(s: Satrec, tsince: Double): StateTeme? {
        val temp4 = 1.5e-12
        val vkmpersec = s.radiusearthkm * s.xke / 60.0
        s.t = tsince
        s.error = 0
        val xmdf = s.mo + s.mdot * s.t
        val argpdf = s.argpo + s.argpdot * s.t
        val nodedf = s.nodeo + s.nodedot * s.t
        var argpm = argpdf
        var mm = xmdf
        val t2 = s.t * s.t
        var nodem = nodedf + s.nodecf * t2
        var tempa = 1.0 - s.cc1 * s.t
        var tempe = s.bstar * s.cc4 * s.t
        var templ = s.t2cof * t2
        if (s.isimp != 1) {
            val delomg = s.omgcof * s.t
            val delmtemp = 1.0 + s.eta * cos(xmdf)
            val delm = s.xmcof * (delmtemp * delmtemp * delmtemp - s.delmo)
            val temp = delomg + delm
            mm = xmdf + temp
            argpm = argpdf - temp
            val t3 = t2 * s.t
            val t4 = t3 * s.t
            tempa = tempa - s.d2 * t2 - s.d3 * t3 - s.d4 * t4
            tempe += s.bstar * s.cc5 * (sin(mm) - s.sinmao)
            templ = templ + s.t3cof * t3 + t4 * (s.t4cof + s.t * s.t5cof)
        }
        var nm = s.noUnkozai
        var em = s.ecco
        var inclm = s.inclo
        if (s.method == 'd') {
            val o = DoubleArray(6)
            dspace(s, s.t, s.t, em, argpm, inclm, mm, nodem, nm, o)
            em = o[0]; argpm = o[1]; inclm = o[2]; mm = o[3]; nodem = o[4]; nm = o[5]
        }
        if (nm <= 0.0) { s.error = 2; return null }
        val am = (s.xke / nm).pow(X2O3) * tempa * tempa
        nm = s.xke / am.pow(1.5)
        em -= tempe
        if (em >= 1.0 || em < -0.001) { s.error = 1; return null }
        if (em < 1.0e-6) em = 1.0e-6
        mm += s.noUnkozai * templ
        var xlm = mm + argpm + nodem
        nodem %= TWOPI  // truncated modulo, as in the reference
        argpm = pmod(argpm, TWOPI)
        xlm = pmod(xlm, TWOPI)
        mm = pmod(xlm - argpm - nodem, TWOPI)
        val sinim = sin(inclm)
        val cosim = cos(inclm)
        var ep = em
        var xincp = inclm
        var argpp = argpm
        var nodep = nodem
        var mp = mm
        var sinip = sinim
        var cosip = cosim
        if (s.method == 'd') {
            val o = DoubleArray(5)
            dpper(s, 'n', ep, xincp, nodep, argpp, mp, o)
            ep = o[0]; xincp = o[1]; nodep = o[2]; argpp = o[3]; mp = o[4]
            if (xincp < 0.0) {
                xincp = -xincp
                nodep += PI
                argpp -= PI
            }
            if (ep < 0.0 || ep > 1.0) { s.error = 3; return null }
            sinip = sin(xincp)
            cosip = cos(xincp)
            s.aycof = -0.5 * s.j3oj2 * sinip
            s.xlcof = if (abs(cosip + 1.0) > 1.5e-12) -0.25 * s.j3oj2 * sinip * (3.0 + 5.0 * cosip) / (1.0 + cosip)
            else -0.25 * s.j3oj2 * sinip * (3.0 + 5.0 * cosip) / temp4
        }
        val axnl = ep * cos(argpp)
        var temp = 1.0 / (am * (1.0 - ep * ep))
        val aynl = ep * sin(argpp) + temp * s.aycof
        val xl = mp + argpp + nodep + temp * s.xlcof * axnl
        val u = pmod(xl - nodep, TWOPI)
        var eo1 = u
        var tem5 = 9999.9
        var ktr = 1
        var sineo1 = 0.0
        var coseo1 = 0.0
        while (abs(tem5) >= 1.0e-12 && ktr <= 10) {
            sineo1 = sin(eo1)
            coseo1 = cos(eo1)
            tem5 = 1.0 - coseo1 * axnl - sineo1 * aynl
            tem5 = (u - aynl * coseo1 + axnl * sineo1 - eo1) / tem5
            if (abs(tem5) >= 0.95) tem5 = if (tem5 > 0.0) 0.95 else -0.95
            eo1 += tem5
            ktr++
        }
        val ecose = axnl * coseo1 + aynl * sineo1
        val esine = axnl * sineo1 - aynl * coseo1
        val el2 = axnl * axnl + aynl * aynl
        val pl = am * (1.0 - el2)
        if (pl < 0.0) { s.error = 4; return null }
        val rl = am * (1.0 - ecose)
        val rdotl = sqrt(am) * esine / rl
        val rvdotl = sqrt(pl) / rl
        val betal = sqrt(1.0 - el2)
        temp = esine / (1.0 + betal)
        val sinu = am / rl * (sineo1 - aynl - axnl * temp)
        val cosu = am / rl * (coseo1 - axnl + aynl * temp)
        var su = atan2(sinu, cosu)
        val sin2u = (cosu + cosu) * sinu
        val cos2u = 1.0 - 2.0 * sinu * sinu
        temp = 1.0 / pl
        val temp1 = 0.5 * s.j2 * temp
        val temp2 = temp1 * temp
        if (s.method == 'd') {
            val cosisq = cosip * cosip
            s.con41 = 3.0 * cosisq - 1.0
            s.x1mth2 = 1.0 - cosisq
            s.x7thm1 = 7.0 * cosisq - 1.0
        }
        val mrt = rl * (1.0 - 1.5 * temp2 * betal * s.con41) + 0.5 * temp1 * s.x1mth2 * cos2u
        su -= 0.25 * temp2 * s.x7thm1 * sin2u
        val xnode = nodep + 1.5 * temp2 * cosip * sin2u
        val xinc = xincp + 1.5 * temp2 * cosip * sinip * cos2u
        val mvt = rdotl - nm * temp1 * s.x1mth2 * sin2u / s.xke
        val rvdot = rvdotl + nm * temp1 * (s.x1mth2 * cos2u + 1.5 * s.con41) / s.xke
        val sinsu = sin(su); val cossu = cos(su)
        val snod = sin(xnode); val cnod = cos(xnode)
        val sini = sin(xinc); val cosi = cos(xinc)
        val xmx = -snod * cosi
        val xmy = cnod * cosi
        val ux = xmx * sinsu + cnod * cossu
        val uy = xmy * sinsu + snod * cossu
        val uz = sini * sinsu
        val vx = xmx * cossu - cnod * sinsu
        val vy = xmy * cossu - snod * sinsu
        val vz = sini * cossu
        val mr = mrt * s.radiusearthkm
        if (mrt < 1.0) { s.error = 6; return null }
        return StateTeme(
            mr * ux, mr * uy, mr * uz,
            (mvt * ux + rvdot * vx) * vkmpersec,
            (mvt * uy + rvdot * vy) * vkmpersec,
            (mvt * uz + rvdot * vz) * vkmpersec,
        )
    }
}

// Gravity constants as properties so the port reads like the reference.
private val Satrec.xke get() = Wgs72.XKE
private val Satrec.j2 get() = Wgs72.J2
private val Satrec.j4 get() = Wgs72.J4
private val Satrec.j3oj2 get() = Wgs72.J3OJ2
private val Satrec.tumin get() = Wgs72.TUMIN
private val Satrec.radiusearthkm get() = Wgs72.RADIUS_EARTH_KM
