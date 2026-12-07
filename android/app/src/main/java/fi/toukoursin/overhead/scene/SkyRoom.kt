package fi.toukoursin.overhead.scene

import android.content.Context
import android.util.Log
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import fi.toukoursin.overhead.app.AppState
import fi.toukoursin.overhead.orbit.Astro
import fi.toukoursin.overhead.orbit.Brightness
import fi.toukoursin.overhead.orbit.Observer
import fi.toukoursin.overhead.orbit.Sgp4
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class Star(val ra: Double, val dec: Double, val mag: Float, val name: String)

/**
 * The sky drawn on the room: PICO scene understanding gives the ceiling and walls, and every star and satellite is
 * placed where its real direction from the user's head meets the ceiling. Satellite positions come from the same
 * on-device SGP4 run as the globe.
 */
class SkyRoom(private val context: Context, private val state: AppState, private val sc: OrbitScene) {
    /** Meshes built from room planes, in scene (world) coordinates. */
    val worldRoot = Entity().apply { setName("room") }
    @Volatile var room: Room? = null
        private set
    val hasCeiling get() = room?.ceilings?.isNotEmpty() == true

    private val stars: List<Star> by lazy {
        context.assets.open("stars.csv").bufferedReader().readLines().drop(1).mapNotNull { l ->
            val f = l.split(',')
            if (f.size < 5) null else Star(f[1].toDouble(), f[2].toDouble(), f[3].toFloat(), f[4])
        }
    }
    private val lines: DoubleArray by lazy {
        val out = ArrayList<Double>()
        context.assets.open("lines.csv").bufferedReader().readLines().drop(1).forEach { l ->
            val f = l.split(','); if (f.size == 4) f.forEach { out.add(it.toDouble()) }
        }
        out.toDoubleArray()
    }

    private val starClouds = arrayOf(Meshes.DynamicCloud("stars-a", 60, 0.026f), Meshes.DynamicCloud("stars-b", 400, 0.015f), Meshes.DynamicCloud("stars-c", 1700, 0.008f))
    private val starPos = Array(3) { FloatArray(starClouds[it].capacity * 3) }
    private val starN = IntArray(3)
    private val con = Meshes.Segments("con-lines", 760)
    private val conPos = FloatArray(760 * 6)
    private var conN = 0
    private val lit = Meshes.DynamicCloud("ceil-lit", 1500, 0.011f)
    private val litPos = FloatArray(1500 * 3)
    private var litN = 0
    private val dim = Meshes.DynamicCloud("ceil-dim", 5000, 0.005f)
    private val dimPos = FloatArray(5000 * 3)
    private var dimN = 0
    private val candCap = 3000
    private val candNorad = IntArray(candCap)
    private val candScore = FloatArray(candCap)
    private val candPos = FloatArray(candCap * 3)
    private var candN = 0
    private val pool = ArrayList<ModelEntity>()
    /** Tap targets on the ceiling: entity to NORAD id. */
    val poolNorad = HashMap<Entity, Int>()
    private lateinit var selDot: ModelEntity
    private var selPos: FloatArray? = null
    private var selLit = false
    private var selMag = Double.NaN
    private var magLimit: Double? = null
    private var sunE = DoubleArray(3)
    /** Sky backdrop on each ceiling: a solid core and rings that fade out toward the ceiling's edge (material, alpha factor). */
    private val backdrops = ArrayList<Pair<UnlitMaterial, Float>>()
    /** One group per ceiling, origin at its centre, so the opening can grow it from the middle. */
    private val skyGroups = ArrayList<Entity>()
    private var roomAt = 0L
    private var revealPending = false
    private var revealArmed = true
    private var revealT0 = -1L
    val revealing get() = revealT0 > 0 || revealPending
    private var ceilY = Float.NaN
    private var wallR = 2.5f
    // Trails: where each sunlit satellite went in the last few minutes of sky time, drawn when the clock runs fast.
    private val trailK = 8
    private var lastJd = 0.0
    private val trailCap = 3000
    private val trails = Array(trailK) { Meshes.Segments("trail-" + it, trailCap) }
    private val trailMats = Array(trailK) { unlit(1f, 0.83f, 0.52f, 0.6f, BlendingMode.TRANSPARENT) }
    private val trailPos = Array(trailK) { FloatArray(trailCap * 6) }
    private val trailN = IntArray(trailK)
    private val trailId = LongArray(trailK) { Long.MIN_VALUE }
    private val trailShown = BooleanArray(trailK)
    private var trailCur = 0
    private var trailNow = 0L
    private var frameNo = 0
    private val prevPos = FloatArray(100000 * 3)
    private val prevFrame = IntArray(100000) { -10 }
    @Volatile private var trailsOn = false
    @Volatile private var trailMax2 = 0.09f
    /** Detected walls the user can tap to say which way is north. */
    val wallEntities = HashMap<Entity, RoomPlane>()
    private val wallMats = HashMap<Entity, UnlitMaterial>()
    private val poolPos = FloatArray(40 * 3)
    private val poolIds = IntArray(40)
    private var poolN = 0
    /** Satellite the user is looking at on the ceiling, or -1. */
    @Volatile var gazeNorad = -1
    var capPanel: Entity? = null
    var satTag: Entity? = null
    /** Where the pass's "Highest" tag hangs (sky-local), so the satellite tag can hide it instead of overlapping. */
    var tcaAt: FloatArray? = null

    // Per-frame values (written on the propagation thread, read on main after it ends).
    private var cg = 1.0; private var sg = 0.0
    private var ox = 0.0; private var oy = 0.0; private var oz = 0.0
    private var slat = 0.0; private var clat = 1.0; private var slon = 0.0; private var clon = 1.0
    private var sun = DoubleArray(3)
    var sunEl = 0.0; private set
    private var dark = false
    private var selNorad = -1
    private var cosY = 1f; private var sinY = 0f
    private var hx = 0f; private var hy = 0f; private var hz = 0f

    fun build() {
        val starColors = arrayOf(floatArrayOf(1f, 0.97f, 0.9f), floatArrayOf(0.88f, 0.92f, 1f), floatArrayOf(0.7f, 0.76f, 0.9f))
        for ((k, c) in starClouds.withIndex()) sc.ceil.addChild(ModelEntity(c.mesh, unlit(starColors[k][0], starColors[k][1], starColors[k][2])))
        sc.ceil.addChild(ModelEntity(con.mesh, unlit(0.35f, 0.48f, 0.85f, 0.7f, BlendingMode.TRANSPARENT)))
        sc.ceil.addChild(ModelEntity(dim.mesh, unlit(0.42f, 0.48f, 0.58f)))
        for (k in 0 until trailK) sc.ceil.addChild(ModelEntity(trails[k].mesh, trailMats[k]))
        sc.ceil.addChild(ModelEntity(lit.mesh, unlit(1f, 0.86f, 0.55f)))
        val dot = MeshResource.createSphere(0.009f)
        repeat(40) {
            val m = ModelEntity(dot, unlit(1f, 0.9f, 0.6f)).apply {
                enabled = false
                components[CollisionComponent::class.java] = CollisionComponent(listOf(ShapeResource.createSphere(0.07f)), PhysicsMaterialResource(0.5f, 0.5f, 0.5f))
                components[InteractableComponent::class.java] = InteractableComponent()
                components[HoverEffectComponent::class.java] = HoverEffectComponent()
            }
            pool.add(m); sc.ceil.addChild(m)
        }
        selDot = ModelEntity(MeshResource.createSphere(0.03f), unlit(1f, 0.45f, 0.2f)).apply { enabled = false }
        sc.ceil.addChild(selDot)
        sc.ceil.enabled = false
    }

    /** Rebuilds the meshes for a new view of the room (main thread). */
    fun setRoom(r: Room) {
        for (g in skyGroups) g.destroy(true)
        skyGroups.clear(); backdrops.clear()
        for (e in wallEntities.keys) e.destroy(true)
        wallEntities.clear(); wallMats.clear()
        room = r
        val head = sc.headPos
        // The sky fades out over the last ~35 cm before the ceiling's edge instead of stopping at a hard line: the detected
        // plane and the room the user sees rarely match to the centimetre, and a hard edge then spills onto the wall.
        val insets = floatArrayOf(0.05f, 0.12f, 0.2f, 0.28f, 0.37f)
        val ringAlpha = floatArrayOf(0.1f, 0.3f, 0.55f, 0.8f)
        for ((k, p) in r.ceilings.withIndex()) {
            if (!p.horizontal) continue
            val s = if ((head.x - p.c[0]) * p.normal[0] + (head.y - p.c[1]) * p.normal[1] + (head.z - p.c[2]) * p.normal[2] > 0) 1f else -1f
            val g = Entity().apply { setName("ceiling-sky-" + k) }
            worldRoot.addChild(g)
            g.place(Vector3(p.c[0] + p.normal[0] * s * 0.01f, p.c[1] + p.normal[1] * s * 0.01f, p.c[2] + p.normal[2] * s * 0.01f))
            fun inset(i: Int, q: Float, out: FloatArray, o: Int) {
                val dx = p.world[i * 3] - p.c[0]; val dy = p.world[i * 3 + 1] - p.c[1]; val dz = p.world[i * 3 + 2] - p.c[2]
                val d = sqrt(dx * dx + dy * dy + dz * dz).coerceAtLeast(1e-3f)
                val f = (1f - q / d).coerceAtLeast(0.3f)
                out[o] = dx * f; out[o + 1] = dy * f; out[o + 2] = dz * f
            }
            val core = FloatArray(p.n * 3)
            for (i in 0 until p.n) inset(i, insets.last(), core, i * 3)
            val coreTris = IntArray(p.tris.size * 2)
            for (t in p.tris.indices) coreTris[t] = p.tris[t]
            for (t in 0 until p.tris.size / 3) { coreTris[p.tris.size + t * 3] = p.tris[t * 3]; coreTris[p.tris.size + t * 3 + 1] = p.tris[t * 3 + 2]; coreTris[p.tris.size + t * 3 + 2] = p.tris[t * 3 + 1] }
            val cm = unlit(0.035f, 0.065f, 0.2f, 0.95f, BlendingMode.TRANSPARENT)
            g.addChild(ModelEntity(Meshes.polygon("ceiling-core-" + k, core, coreTris), cm)); backdrops.add(cm to 1f)
            for (ri in ringAlpha.indices) {
                val pts = FloatArray(p.n * 6)
                for (i in 0 until p.n) { inset(i, insets[ri], pts, i * 3); inset(i, insets[ri + 1], pts, (p.n + i) * 3) }
                val idx = IntArray(p.n * 12)
                for (i in 0 until p.n) {
                    val a = i; val b = (i + 1) % p.n; val o = i * 12
                    intArrayOf(a, b, p.n + b, a, p.n + b, p.n + a, a, p.n + b, b, a, p.n + a, p.n + b).copyInto(idx, o)
                }
                val m = unlit(0.035f, 0.065f, 0.2f, 0.95f * ringAlpha[ri], BlendingMode.TRANSPARENT)
                g.addChild(ModelEntity(Meshes.polygon("ceiling-ring-" + k + "-" + ri, pts, idx), m)); backdrops.add(m to ringAlpha[ri])
            }
            skyGroups.add(g)
        }
        // For the drawn pass: the main ceiling's height and the usual distance to the walls, so the arc can run on one
        // smooth surface (no kink where the ceiling meets a wall when it is seen from beside the head).
        ceilY = r.ceilings.maxByOrNull { it.width * it.height }?.c?.get(1) ?: Float.NaN
        val ds = (0 until 16).map { k -> val a = k * PI / 8; r.cast(head.x, head.y, head.z, sin(a).toFloat(), 0f, cos(a).toFloat(), r.walls) }.filter { it > 0.4f }.sorted()
        wallR = if (ds.isNotEmpty()) ds[ds.size / 2].coerceIn(1.2f, 4f) else 2.5f
        if (revealArmed && skyGroups.isNotEmpty()) { revealArmed = false; revealPending = true; roomAt = System.currentTimeMillis(); Log.i("Overhead", "ceiling reveal armed") }
        if (revealPending) for (g in skyGroups) g.scaleTo(0.02f)
        for ((k, p) in r.walls.withIndex()) {
            if (p.width < 0.6f || p.height < 0.6f) continue
            val inward = (head.x - p.c[0]) * p.normal[0] + (head.z - p.c[2]) * p.normal[2] > 0
            val s = if (inward) 1f else -1f
            val local = FloatArray(p.n * 3)
            for (i in 0 until p.n) { local[i * 3] = p.p2[i * 2]; local[i * 3 + 1] = p.p2[i * 2 + 1]; local[i * 3 + 2] = 0f }
            val wm = unlit(1f, 1f, 1f, 0.16f, BlendingMode.TRANSPARENT)
            val e = ModelEntity(Meshes.polygon("wall-" + k, local, p.tris), wm).apply {
                val box = ShapeResource.createBox(Vector3(p.width, p.height, 0.06f)).offsetByTranslation(Vector3((p.minA + p.maxA) / 2, (p.minB + p.maxB) / 2, 0f))
                components[CollisionComponent::class.java] = CollisionComponent(listOf(box), PhysicsMaterialResource(0.5f, 0.5f, 0.5f))
                components[InteractableComponent::class.java] = InteractableComponent()
                components[HoverEffectComponent::class.java] = HoverEffectComponent()
                enabled = state.northWall
            }
            e.place(Vector3(p.c[0] + p.normal[0] * s * 0.03f, p.c[1] + p.normal[1] * s * 0.03f, p.c[2] + p.normal[2] * s * 0.03f))
            e.turn(p.basisQuat())
            worldRoot.addChild(e)
            wallEntities[e] = p; wallMats[e] = wm
        }
        sc.ceil.enabled = r.ceilings.isNotEmpty() && !revealPending
        placeCaption()
        Log.i("Overhead", "room: " + r.summary() + "; ceilings " + r.ceilings.size + ", walls " + r.walls.size + ", tables " + r.tables.size)
    }

    fun showWalls(on: Boolean) { for (e in wallEntities.keys) e.enabled = on; if (!on) lightWall(null, 0f) }

    /** The detected wall a ray (root frame) hits first, if any. */
    fun wallAt(g: FloatArray): Entity? {
        var best: Entity? = null; var bt = Float.MAX_VALUE
        for ((e, p) in wallEntities) {
            val t = p.hit(g[0], g[1], g[2], g[3], g[4], g[5])
            if (t > 0 && t < bt) { bt = t; best = e }
        }
        return best
    }

    /** Brightens the wall being looked at as the dwell fills. */
    fun lightWall(e: Entity?, progress: Float) {
        for ((w, m) in wallMats) m.setBaseColor(if (w == e) Color4(1f, 0.82f, 0.45f, 0.2f + 0.45f * progress) else Color4(1f, 1f, 1f, 0.16f))
    }

    /** NORAD id of the ceiling satellite nearest a ray (sky-local frame) within [maxDeg], or -1. */
    var lastGazeCos = -1f
    var followSel = false
    /** selPos as last drawn: selPos itself is cleared while a frame is propagated, which the gaze loop must not see. */
    @Volatile private var selShown: FloatArray? = null
    fun satAt(g: FloatArray, maxDeg: Float = 8f): Int {
        var best = -1; var bc = cos(maxDeg * PI / 180).toFloat(); lastGazeCos = -1f
        // While a pass is drawn, the tag rides on that satellite wherever the user looks: it is the one to watch.
        if (followSel) return if (selShown != null) selNorad else -1
        // The selected satellite wins when it is in the cone, so a module flying with it (ISS (ZVEZDA) next to
        // ISS (ZARYA)) or a Starlink crossing its path never steals the tag during a pass.
        selShown?.let { s ->
            val vx = s[0] - g[0]; val vy = s[1] - g[1]; val vz = s[2] - g[2]
            val l = sqrt(vx * vx + vy * vy + vz * vz).coerceAtLeast(1e-6f)
            val c = (vx * g[3] + vy * g[4] + vz * g[5]) / l
            if (c > bc) { lastGazeCos = c; return selNorad }
        }
        for (i in 0 until poolN) {
            val vx = poolPos[i * 3] - g[0]; val vy = poolPos[i * 3 + 1] - g[1]; val vz = poolPos[i * 3 + 2] - g[2]
            val l = sqrt(vx * vx + vy * vy + vz * vz).coerceAtLeast(1e-6f)
            val c = (vx * g[3] + vy * g[4] + vz * g[5]) / l
            if (c > lastGazeCos) lastGazeCos = c
            if (c > bc) { bc = c; best = poolIds[i] }
        }
        return best
    }

    /** Direction a detected wall faces away from the user, as a yaw for the sky's north. */
    fun northYawFor(p: RoomPlane): Float {
        val h = sc.headPos
        var nx = p.normal[0]; var nz = p.normal[2]
        if ((h.x - p.c[0]) * nx + (h.z - p.c[2]) * nz > 0) { nx = -nx; nz = -nz }
        return atan2(-nx, -nz)
    }

    /** Distance along a sky-local direction to the room surfaces, or -1. */
    fun castLocal(lx: Float, ly: Float, lz: Float, ceilingOnly: Boolean): Float {
        val r = room ?: return -1f
        val wx = lx * cosY + lz * sinY; val wz = -lx * sinY + lz * cosY
        return r.cast(hx, hy, hz, wx, ly, wz, if (ceilingOnly) r.ceilings else r.skySurfaces)
    }

    fun syncFrame() {
        cosY = cos(sc.northYaw); sinY = sin(sc.northYaw)
        hx = sc.headPos.x; hy = sc.headPos.y; hz = sc.headPos.z
    }

    /** Scene-local point of a world point, in the sky frame (centred on the head, turned to north). */
    fun worldToLocal(x: Float, y: Float, z: Float): Vector3 {
        val dx = x - hx; val dz = z - hz
        return Vector3(dx * cosY - dz * sinY, y - hy, dx * sinY + dz * cosY)
    }

    /** Starts a frame on the propagation thread: stars and constellation lines for [jd]. */
    fun begin(jd: Double, obs: Observer, selected: Int?) {
        syncFrame()
        val gm = Sgp4.gstime(jd)
        cg = cos(gm); sg = sin(gm)
        val o = obs.ecef; ox = o[0]; oy = o[1]; oz = o[2]
        val lat = obs.latDeg * PI / 180; val lon = obs.lonDeg * PI / 180
        slat = sin(lat); clat = cos(lat); slon = sin(lon); clon = cos(lon)
        sun = Astro.sunDir(jd)
        sunEl = Astro.sunElevation(obs, jd)
        dark = sunEl < -6.0
        magLimit = Brightness.limit(sunEl)
        val g0 = DoubleArray(3); Astro.temeToEcef(sun[0], sun[1], sun[2], gm, g0); sunE = g0
        selNorad = selected ?: -1
        selPos = null; selLit = false; selMag = Double.NaN
        frameNo++
        trailsOn = state.rate >= 30f && !state.isLive
        trailMax2 = (0.3f * maxOf(1f, state.rate / 60f)).let { it * it }
        // Buckets of wall time, so a trail is ~5 s of motion at any speed; the sky clock jumping back clears them.
        val id = System.currentTimeMillis() / 600L
        // A clock jump (set time, Now, a replay) would draw one long false streak per satellite: drop the history instead.
        val stepS = (jd - lastJd) * 86400.0
        if (stepS < 0 || stepS > state.rate * 1.5 + 2) { for (b in 0 until trailK) { trailN[b] = 0; trailId[b] = Long.MIN_VALUE }; frameNo++ }
        lastJd = jd
        trailNow = id
        trailCur = Math.floorMod(id, trailK.toLong()).toInt()
        if (trailId[trailCur] != id) { trailId[trailCur] = id; trailN[trailCur] = 0 }
        litN = 0; dimN = 0; candN = 0
        starN.fill(0); conN = 0
        val limit = when { sunEl < -12 -> 5.0f; sunEl < -6 -> 3.0f; sunEl < -1 -> 1.0f; else -> -9f }
        val lst = gm + lon
        val tmp = FloatArray(3)
        for (s in stars) {
            if (s.mag > limit) continue
            if (!starPoint(s.ra, s.dec, lst, lat, tmp)) continue
            val b = if (s.mag < 1.5f) 0 else if (s.mag < 3.0f) 1 else 2
            val n = starN[b]
            if (n >= starClouds[b].capacity) continue
            starPos[b][n * 3] = tmp[0]; starPos[b][n * 3 + 1] = tmp[1]; starPos[b][n * 3 + 2] = tmp[2]
            starN[b] = n + 1
        }
        if (limit > 2f) {
            val ls = lines
            val a = FloatArray(3); val b = FloatArray(3)
            var i = 0
            while (i + 3 < ls.size && conN < 760) {
                if (starPoint(ls[i], ls[i + 1], lst, lat, a) && starPoint(ls[i + 2], ls[i + 3], lst, lat, b)) {
                    val k = conN * 6
                    for (j in 0..2) { conPos[k + j] = a[j] * 1.002f; conPos[k + 3 + j] = b[j] * 1.002f }
                    conN++
                }
                i += 4
            }
        }
    }

    private fun starPoint(raDeg: Double, decDeg: Double, lst: Double, lat: Double, out: FloatArray): Boolean {
        val dec = decDeg * PI / 180
        val h = lst - raDeg * PI / 180
        val sAlt = sin(dec) * sin(lat) + cos(dec) * cos(lat) * cos(h)
        if (sAlt <= 0.05) return false
        val alt = asin(sAlt)
        val az = atan2(-cos(dec) * sin(h), sin(dec) * cos(lat) - cos(dec) * sin(lat) * cos(h))
        val lx = (cos(alt) * sin(az)).toFloat(); val ly = sAlt.toFloat(); val lz = (-cos(alt) * cos(az)).toFloat()
        val t = castLocal(lx, ly, lz, true)
        if (t < 0) return false
        val k = t - 0.03f / ly
        out[0] = lx * k; out[1] = ly * k; out[2] = lz * k
        return true
    }

    /** Adds one propagated satellite (TEME km) on the propagation thread. */
    fun sat(norad: Int, rx: Double, ry: Double, rz: Double) {
        val ex = cg * rx + sg * ry; val ey = -sg * rx + cg * ry
        val dx = ex - ox; val dy = ey - oy; val dz = rz - oz
        val up = clat * clon * dx + clat * slon * dy + slat * dz
        if (up <= 0) return
        val r = sqrt(dx * dx + dy * dy + dz * dz)
        val e = -slon * dx + clon * dy
        val nn = -slat * clon * dx - slat * slon * dy + clat * dz
        val lx = (e / r).toFloat(); val ly = (up / r).toFloat(); val lz = (-nn / r).toFloat()
        val t = castLocal(lx, ly, lz, true)
        if (t < 0) return
        val k = t - 0.045f / ly
        val px = lx * k; val py = ly * k; val pz = lz * k
        val sunlit = magLimit != null && Astro.sunlit(rx, ry, rz, sun)
        val mag = if (sunlit) Brightness.apparent(norad, ex, ey, rz, ox, oy, oz, sunE) + Brightness.extinction(ly.toDouble()) else Double.NaN
        val isLit = sunlit && mag <= magLimit!! && ly > 0.0872f // 5° up: lower is lost in haze and buildings, as on the backend
        if (trailsOn && sunlit && norad in 0 until 100000) {
            val q = norad * 3
            if (prevFrame[norad] == frameNo - 1) {
                val ddx = px - prevPos[q]; val ddy = py - prevPos[q + 1]; val ddz = pz - prevPos[q + 2]
                val n = trailN[trailCur]
                if (n < trailCap && ddx * ddx + ddy * ddy + ddz * ddz < trailMax2) {
                    val o = n * 6; val tp = trailPos[trailCur]
                    tp[o] = prevPos[q]; tp[o + 1] = prevPos[q + 1]; tp[o + 2] = prevPos[q + 2]; tp[o + 3] = px; tp[o + 4] = py; tp[o + 5] = pz
                    trailN[trailCur] = n + 1
                }
            }
            prevPos[q] = px; prevPos[q + 1] = py; prevPos[q + 2] = pz; prevFrame[norad] = frameNo
        }
        if (isLit) {
            if (litN < 1500) { litPos[litN * 3] = px; litPos[litN * 3 + 1] = py; litPos[litN * 3 + 2] = pz; litN++ }
        } else if (dimN < 5000) { dimPos[dimN * 3] = px; dimPos[dimN * 3 + 1] = py; dimPos[dimN * 3 + 2] = pz; dimN++ }
        if (candN < candCap) {
            candNorad[candN] = norad
            candScore[candN] = (if (isLit) 10f else 0f) + ly + (if (norad == 25544) 20f else 0f)
            val k2 = k - 0.01f / ly
            candPos[candN * 3] = lx * k2; candPos[candN * 3 + 1] = ly * k2; candPos[candN * 3 + 2] = lz * k2
            candN++
        }
        if (norad == selNorad) { val k3 = k - 0.02f / ly; selPos = floatArrayOf(lx * k3, ly * k3, lz * k3); selLit = isLit; selMag = mag }
    }

    /** Pushes the frame to the GPU (main thread). */
    fun end() {
        for (k in 0..2) starClouds[k].update(starPos[k], starN[k])
        con.update(conPos, conN, 0.0035f)
        lit.update(litPos, litN)
        dim.update(dimPos, dimN)
        poolNorad.clear(); poolN = 0
        val order = (0 until candN).sortedByDescending { candScore[it] }
        for ((k, m) in pool.withIndex()) {
            val c = order.getOrNull(k)
            if (c == null) { m.enabled = false; continue }
            m.place(Vector3(candPos[c * 3], candPos[c * 3 + 1], candPos[c * 3 + 2]))
            m.enabled = true
            poolNorad[m] = candNorad[c]
            poolIds[poolN] = candNorad[c]; for (j in 0..2) poolPos[poolN * 3 + j] = candPos[c * 3 + j]; poolN++
        }
        val sp = selPos
        selShown = sp
        if (sp != null) { selDot.place(Vector3(sp[0], sp[1], sp[2])); selDot.enabled = true } else selDot.enabled = false
        val gi = (0 until poolN).firstOrNull { poolIds[it] == gazeNorad && gazeNorad != selNorad }
        val tp = if (gi != null) floatArrayOf(poolPos[gi * 3], poolPos[gi * 3 + 1], poolPos[gi * 3 + 2]) else sp
        if (gi == null && gazeNorad != selNorad) gazeNorad = -1
        satTag?.let { e ->
            if (tp != null) {
                val sp = tp
                // A tag carrying the agent's answer is taller: hang it lower so it never covers the satellite.
                val x = sp[0] * 0.8f; val y = sp[1] * 0.8f - (if (state.tagAnswer != null && state.tagAskNorad == gazeNorad.takeIf { it >= 0 } ?: state.selected) 0.36f else 0.16f); val z = sp[2] * 0.8f
                e.place(Vector3(x, y, z)); e.turn(facing(x, y, z))
            }
        }
        val ta = tcaAt
        state.tcaCovered = tp != null && ta != null && run {
            val dx = tp[0] * 0.8f - ta[0]; val dy = tp[1] * 0.8f - 0.16f - ta[1]; val dz = tp[2] * 0.8f - ta[2]
            dx * dx + dy * dy + dz * dz < 0.45f * 0.45f
        }
        state.selOnCeiling = sp != null; state.selVisible = selLit; state.selMag = selMag
        // Sky colour follows the Sun: night blue-black, twilight, daylight blue.
        val f = ((sunEl + 12.0) / 12.0).coerceIn(0.0, 1.0).toFloat()
        val rr = 0.035f + f * 0.28f; val gg = 0.065f + f * 0.49f; val bb = 0.2f + f * 0.67f
        for ((mat, a) in backdrops) mat.setBaseColor(Color4(rr, gg, bb, 0.95f * a))
        for (b in 0 until trailK) {
            val age = trailNow - trailId[b]
            if (!trailsOn || age < 0 || age >= trailK) {
                if (trailShown[b]) { trails[b].update(trailPos[b], 0, 0.003f); trailShown[b] = false }
                continue
            }
            if (b == trailCur || !trailShown[b]) { trails[b].update(trailPos[b], trailN[b], 0.0032f); trailShown[b] = true }
            trailMats[b].setBaseColor(Color4(1f, 0.83f, 0.52f, 0.7f * (1f - (age.toFloat() + 0.5f) / trailK)))
        }
        state.ceilLit = litN; state.ceilDim = dimN; state.ceilStars = starN.sum(); state.sunEl = sunEl
    }

    /** Opens the ceiling onto the sky from its middle, the first time the user looks up (or after 25 s). Main thread. */
    fun animate(now: Long, lookingUp: Boolean) {
        if (revealPending && (lookingUp || now - roomAt > 25000)) { revealPending = false; revealT0 = now; Log.i("Overhead", "ceiling reveal " + (if (lookingUp) "on look-up" else "on timer")) }
        if (revealT0 <= 0) return
        val t = ((now - revealT0) / 2600f).coerceIn(0f, 1f)
        val e = 1f - (1f - t) * (1f - t) * (1f - t)
        for (g in skyGroups) g.scaleTo(0.02f + 0.98f * e)
        if (t > 0.35f && !sc.ceil.enabled && room?.ceilings?.isNotEmpty() == true) sc.ceil.enabled = true
        if (t > 0.6f && !state.skyOpen) state.skyOpen = true
        if (t >= 1f) revealT0 = -1L
    }

    /** Distance along a sky-local direction to one smooth surface: the ceiling plane overhead, blending into a cylinder
     *  at the usual wall distance near the horizon. The pass arc runs on it, so it never kinks at a ceiling-wall seam. */
    fun smoothDist(lx: Float, ly: Float, lz: Float): Float {
        val h = ceilY - hy
        if (ceilY.isNaN() || h < 0.2f || ly <= 0.01f) return wallR
        val tc = (h / ly).toDouble()
        val p = 6.0
        return Math.pow(Math.pow(tc, -p) + Math.pow(wallR.toDouble(), -p), -1.0 / p).toFloat()
    }

    /** Rotation that turns a panel at sky-local (x, y, z) to face the head at the origin, tilted for overhead reading. */
    fun facing(x: Float, y: Float, z: Float, full: Boolean = false): Quat {
        val yaw = atan2(-x, -z)
        val h = sqrt(x * x + z * z)
        val pitch = atan2(y, h)
        val base = yawQuat(yaw).times(Quat(Vector3(1f, 0f, 0f), pitch))
        val vy = viewYaw
        if (vy.isNaN()) return base
        // High on the ceiling a tag that only faces the head can read sideways: roll it so its up matches the way the
        // user is facing (blended in from 50° to 80° up), so it reads upright when they look up from where they stand.
        val w = if (full) 1f else ((pitch - 0.87f) / (1.40f - 0.87f)).coerceIn(0f, 1f)
        if (w <= 0f) return base
        val sp = sin(pitch); val cp = cos(pitch); val sy = sin(yaw); val cy = cos(yaw)
        val u0x = sp * sy; val u0y = cp; val u0z = sp * cy
        val nx = cp * sy; val ny = -sp; val nz = cp * cy
        // Looking up, the top of the view is what lies behind the user, so the tag's up points back along their facing.
        var tx = w * sin(vy); var ty = (1 - w) * 1f; var tz = w * cos(vy)
        val d = tx * nx + ty * ny + tz * nz
        tx -= d * nx; ty -= d * ny; tz -= d * nz
        val l = sqrt(tx * tx + ty * ty + tz * tz)
        if (l < 1e-3f) return base
        tx /= l; ty /= l; tz /= l
        val c = u0x * tx + u0y * ty + u0z * tz
        val cx = u0y * tz - u0z * ty; val cyy = u0z * tx - u0x * tz; val cz = u0x * ty - u0y * tx
        val s = nx * cx + ny * cyy + nz * cz
        return base.times(Quat(Vector3(0f, 0f, 1f), atan2(s, c)))
    }

    /** Which way the user faces, as a yaw in the sky frame (NaN until the first gaze ray). */
    @Volatile var viewYaw = Float.NaN

    /** Puts the caption under the middle of the ceiling, facing the user. */
    fun placeCaption() {
        val r = room ?: return
        val p = r.ceilings.maxByOrNull { it.width * it.height } ?: return
        syncFrame()
        val l = worldToLocal(p.c[0], p.c[1], p.c[2])
        val x = l.x * 0.55f; val y = l.y * 0.75f; val z = l.z * 0.55f
        capAt = floatArrayOf(x, y, z)
        capPanel?.let { it.place(Vector3(x, y, z)); it.turn(facing(x, y, z, full = true)) }
    }

    private var capAt: FloatArray? = null

    /** The ceiling caption always reads upright from where the user faces, like a sign on the ceiling above them. */
    fun refaceCaption() {
        val a = capAt ?: return
        capPanel?.turn(facing(a[0], a[1], a[2], full = true))
    }
}
