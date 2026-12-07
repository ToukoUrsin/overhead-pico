package fi.toukoursin.overhead.scene

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.pico.spatial.core.ecs.AnchorComponent
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.HoverEffectComponent
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelEntity
import com.pico.spatial.core.ecs.ObjectAudioComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.anchor.AnchorTarget
import com.pico.spatial.core.ecs.resource.AudioResource
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import fi.toukoursin.overhead.app.AppState
import com.pico.spatial.tracking.hmd.HMDTrackingProvider
import fi.toukoursin.overhead.app.LiveSat
import fi.toukoursin.overhead.orbit.Astro
import fi.toukoursin.overhead.orbit.Catalog
import fi.toukoursin.overhead.orbit.Pass
import fi.toukoursin.overhead.orbit.Passes
import fi.toukoursin.overhead.orbit.SatGroup
import fi.toukoursin.overhead.orbit.Sgp4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

private const val TAG = "Overhead"

/** Earth radius in metres on the table. */
const val GLOBE_RADIUS_M = 0.16f
/** Radius of the sky dome drawn around the user, metres. */
const val SKY_RADIUS_M = 2.2f

fun unlit(r: Float, g: Float, b: Float, a: Float = 1f, blend: BlendingMode = BlendingMode.OPAQUE): UnlitMaterial =
    UnlitMaterial.create(blend).apply {
        setBaseColor(Color4(r, g, b, a))
        setCullingMode(MaterialCullingMode.NONE)
    }

fun Entity.place(p: Vector3) { components[TransformComponent::class.java]?.setPosition(p) }
fun Entity.turn(q: Quat) { components[TransformComponent::class.java]?.setQuaternion(q) }
fun Entity.scaleTo(s: Float) { components[TransformComponent::class.java]?.setScaleVector(Vector3(s, s, s)) }
fun yawQuat(rad: Float) = Quat(Vector3(0f, 1f, 0f), rad)

/** TEME/ECEF km to scene units (Earth radii), axes (x, z, -y). */
fun toScene(x: Double, y: Double, z: Double, out: FloatArray, o: Int) {
    // True scale near the surface; altitude compressed logarithmically above low orbit so GPS and
    // geostationary shells stay within arm's reach (GEO lands at ~1.8 Earth radii instead of 6.6).
    val r = sqrt(x * x + y * y + z * z) / Astro.EARTH_RADIUS_KM
    val rs = if (r <= 1.0) r else 1.0 + ALT_K * ln(1.0 + (r - 1.0) / ALT_K)
    val k = if (r > 0) rs / r / Astro.EARTH_RADIUS_KM else 0.0
    out[o] = (x * k).toFloat(); out[o + 1] = (z * k).toFloat(); out[o + 2] = (-y * k).toFloat()
}

private const val ALT_K = 0.25

class OrbitScene(private val context: Context, private val state: AppState) {
    /** Rise / highest / set labels and the pass card, attached to the sky by the stage. */
    var passLabels: List<Entity?> = emptyList()
    var passPanel: Entity? = null
    val root = Entity().apply { setName("overhead-root") }
    private val head = Entity().apply {
        components[AnchorComponent::class.java] = AnchorComponent(AnchorTarget.createCameraTarget(), AnchorComponent.TrackingMode.ONCE)
    }
    /** Live head pose (a camera anchor's transform cannot be read back). */
    private val hmd = HMDTrackingProvider()
    private var hmdOn = false
    private var lastGaze: FloatArray? = null
    /** Holds the globe and its panels; sits on the table or in front of the user and faces them. */
    val deck = Entity().apply { setName("deck") }
    /** Holds the panels; stays in front of the user at reading height while the globe moves to a table. */
    val console = Entity().apply { setName("console") }
    /** Sky frame for the ceiling: centred on the head, turned so -Z is north. */
    val ceil = Entity().apply { setName("ceil") }
    lateinit var skyRoom: SkyRoom
    /** N, E, S, W tags; placed on the walls once the room is known. */
    var compassLabels: List<Entity?> = emptyList()
    private val groupNorad = HashMap<SatGroup, IntArray>()
    /** User-controlled yaw of the globe. */
    val spin = Entity()
    /** Inertial (TEME) frame, scaled so one unit is one Earth radius. */
    val earthSys = Entity()
    lateinit var earth: ModelEntity
    private lateinit var night: ModelEntity
    private val clouds = HashMap<SatGroup, Meshes.DynamicCloud>()
    private val cloudEntities = HashMap<SatGroup, ModelEntity>()
    private val groupIndex = HashMap<SatGroup, IntArray>()
    private val groupPos = HashMap<SatGroup, FloatArray>()

    private val markerMesh by lazy { MeshResource.createSphere(0.028f) }
    private val markers = ArrayList<ModelEntity>()
    val markerNorad = HashMap<Entity, Int>()
    private lateinit var selMarker: ModelEntity
    private lateinit var selOrbit: Meshes.LineStrip
    private lateinit var selOrbitEntity: ModelEntity
    private lateinit var pin: ModelEntity

    /** Sky dome (centred on the user's head). */
    val sky = Entity().apply { setName("sky") }
    /** Always-enabled twin of [sky] for UI attachments (attachments under a disabled parent never show). */
    val skyUi = Entity().apply { setName("skyUi") }
    private lateinit var horizon: Meshes.LineStrip
    private var horizonEntity: ModelEntity? = null
    private lateinit var arc: Meshes.Ribbon
    private lateinit var arcEntity: ModelEntity
    lateinit var passMarker: ModelEntity
    private var ping: AudioResource? = null

    var headPos = Vector3(0f, 1.5f, 0f); private set
    var headYaw = 0f; private set
    /** Yaw of the sky dome's north: the launch heading until the user taps "Set north". */
    var northYaw = 0f; private set
    var placed = false; private set

    fun build() {
        root.addChild(head)
        root.addChild(deck)
        root.addChild(sky)
        root.addChild(skyUi)
        root.addChild(console)
        root.addChild(ceil)
        skyRoom = SkyRoom(context, state, this)
        skyRoom.build()
        root.addChild(skyRoom.worldRoot)
        deck.addChild(spin)
        spin.addChild(earthSys)
        earthSys.scaleTo(GLOBE_RADIUS_M)

        val earthMat = UnlitMaterial.create(BlendingMode.OPAQUE).apply {
            setBaseColorTexture(TextureResource(context.assets.open("earth.jpg").use { BitmapFactory.decodeStream(it) }))
            setCullingMode(MaterialCullingMode.BACK)
        }
        earth = ModelEntity(Meshes.globe("earth"), earthMat).apply {
            setName("earth")
            components[CollisionComponent::class.java] = CollisionComponent(listOf(ShapeResource.createSphere(1f)), PhysicsMaterialResource(0.5f, 0.5f, 0.5f))
            components[InteractableComponent::class.java] = InteractableComponent()
        }
        earthSys.addChild(earth)

        night = ModelEntity(Meshes.globe("night", 1.004f, 32, 64), UnlitMaterial.create(BlendingMode.TRANSPARENT).apply {
            setBaseColorTexture(TextureResource(nightBitmap()))
            setCullingMode(MaterialCullingMode.BACK)
        })
        earthSys.addChild(night)

        pin = ModelEntity(MeshResource.createSphere(0.025f), unlit(1f, 0.85f, 0.2f))
        earth.addChild(pin)

        repeat(40) {
            val m = ModelEntity(markerMesh, unlit(1f, 0.82f, 0.25f)).apply {
                enabled = false
                components[CollisionComponent::class.java] = CollisionComponent(listOf(ShapeResource.createSphere(0.06f)), PhysicsMaterialResource(0.5f, 0.5f, 0.5f))
                components[InteractableComponent::class.java] = InteractableComponent()
                components[HoverEffectComponent::class.java] = HoverEffectComponent()
            }
            markers.add(m); earthSys.addChild(m)
        }
        selMarker = ModelEntity(MeshResource.createSphere(0.045f), unlit(1f, 1f, 1f)).apply { enabled = false }
        earthSys.addChild(selMarker)
        selOrbit = Meshes.LineStrip("sel-orbit", 180, loop = true)
        selOrbitEntity = ModelEntity(selOrbit.mesh, unlit(1f, 1f, 1f, 0.9f, BlendingMode.TRANSPARENT))
        earthSys.addChild(selOrbitEntity)

        // Sky dome: horizon ring, pass arc and a marker that carries the spatial ping.
        horizon = Meshes.LineStrip("horizon", 96, loop = true)
        val ring = FloatArray(96 * 3)
        for (i in 0 until 96) {
            val a = 2 * PI * i / 96
            ring[i * 3] = (sin(a) * SKY_RADIUS_M).toFloat(); ring[i * 3 + 1] = -0.25f; ring[i * 3 + 2] = (-cos(a) * SKY_RADIUS_M).toFloat()
        }
        horizon.update(ring, 96)
        horizonEntity = ModelEntity(horizon.mesh, unlit(1f, 1f, 1f, 0.14f, BlendingMode.TRANSPARENT)).also { sky.addChild(it) }
        arc = Meshes.Ribbon("pass-arc", 96)
        arcEntity = ModelEntity(arc.mesh, unlit(1f, 0.78f, 0.3f, 0.85f, BlendingMode.TRANSPARENT))
        sky.addChild(arcEntity)
        passMarker = ModelEntity(MeshResource.createSphere(0.06f), unlit(1f, 0.95f, 0.85f)).apply {
            components[ObjectAudioComponent::class.java] = ObjectAudioComponent(1f)
        }
        sky.addChild(passMarker)
        sky.enabled = false
        runCatching { ping = AudioResource.load("ping", "asset://ping.wav", LoadType.FROM_ASSETS) }
            .onFailure { Log.w(TAG, "ping load failed", it) }
    }


    /** Creates one GPU cloud per satellite group once the catalogue is loaded. */
    fun attachCatalog() {
        val colors = mapOf(
            SatGroup.STATION to floatArrayOf(1f, 0.38f, 0.28f), SatGroup.STARLINK to floatArrayOf(0.78f, 0.85f, 1f),
            SatGroup.ONEWEB to floatArrayOf(0.3f, 0.86f, 0.78f), SatGroup.KUIPER to floatArrayOf(1f, 0.72f, 0.3f),
            SatGroup.GPS to floatArrayOf(0.45f, 1f, 0.45f), SatGroup.GNSS to floatArrayOf(0.5f, 0.9f, 0.7f), SatGroup.IRIDIUM to floatArrayOf(0.76f, 0.58f, 1f),
            SatGroup.OTHER to floatArrayOf(0.9f, 0.9f, 0.88f),
        )
        state.catalog?.let { cat ->
            for (e in cloudEntities.values) e.destroy(true)
            cloudEntities.clear(); clouds.clear(); groupIndex.clear(); groupPos.clear(); groupNorad.clear()
            for (g in SatGroup.entries) {
                val idx = cat.sats.filter { it.group == g }.map { it.index }.toIntArray()
                if (idx.isEmpty()) continue
                groupIndex[g] = idx
                groupNorad[g] = cat.sats.filter { it.group == g }.map { it.norad }.toIntArray()
                groupPos[g] = FloatArray(idx.size * 3)
                val cloud = Meshes.DynamicCloud("sats-" + g.name, idx.size, if (g == SatGroup.STATION) 0.022f else 0.009f)
                clouds[g] = cloud
                val c = colors.getValue(g)
                val e = ModelEntity(cloud.mesh, unlit(c[0], c[1], c[2]))
                cloudEntities[g] = e
                earthSys.addChild(e)
            }
        }

    }

    /** Equirectangular alpha mask that darkens the hemisphere facing away from local +X (the Sun). */
    private fun nightBitmap(): Bitmap {
        val w = 256; val h = 128
        val px = IntArray(w * h)
        for (j in 0 until h) {
            val lat = PI / 2 - PI * (j + 0.5) / h
            for (i in 0 until w) {
                val lon = -PI + 2 * PI * (i + 0.5) / w
                val c = cos(lat) * cos(lon) // dot with +X
                val t = ((0.10 - c) / 0.22).coerceIn(0.0, 1.0)
                val a = (t * t * (3 - 2 * t) * 150).toInt()
                px[j * w + i] = (a shl 24) or 0x000814
            }
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Reads the head pose once and lays the deck out in front of the user. */
    fun tryPlace(): Boolean {
        val p = root.convertPositionFrom(Vector3(0f, 0f, 0f), head)
        if (p.x == 0f && p.y == 0f && p.z == 0f) return false
        val f = root.convertPositionFrom(Vector3(0f, 0f, -1f), head)
        Log.i(TAG, "place head=" + p.x + "," + p.y + "," + p.z + " fwd=" + f.x + "," + f.y + "," + f.z)
        val fx = f.x - p.x; val fz = f.z - p.z
        headPos = p
        headYaw = atan2(-fx, -fz)
        val dist = 1.0f
        val n = sqrt(fx * fx + fz * fz).coerceAtLeast(1e-3f)
        deck.place(Vector3(p.x + fx / n * dist, p.y - 0.14f, p.z + fz / n * dist))
        deck.turn(yawQuat(headYaw))
        console.place(Vector3(p.x + fx / n * 1.2f, p.y - 0.10f, p.z + fz / n * 1.2f))
        console.turn(yawQuat(headYaw))
        northYaw = headYaw
        sky.place(Vector3(p.x, p.y, p.z)); skyUi.place(Vector3(p.x, p.y, p.z)); ceil.place(Vector3(p.x, p.y, p.z))
        sky.turn(yawQuat(northYaw)); skyUi.turn(yawQuat(northYaw)); ceil.turn(yawQuat(northYaw))
        placed = true
        return true
    }

    fun placeDefault() {
        // Stage origin is on the floor under the user; assume standing/seated eye height ~1.6 m.
        headPos = Vector3(0f, 1.6f, 0f); headYaw = 0f
        deck.place(Vector3(0f, 1.46f, -1.0f)); deck.turn(yawQuat(0f))
        console.place(Vector3(0f, 1.46f, -1.0f)); console.turn(yawQuat(0f))
        Log.i(TAG, "place default")
        sky.place(headPos); skyUi.place(headPos); ceil.place(headPos)
        placed = true
    }

    /** "Set north": the direction the user faces now becomes north for the sky dome, centred on the head. */
    fun setNorthHere(): Boolean {
        val g = lastGaze
        val p = if (g != null) Vector3(g[0], g[1], g[2]) else root.convertPositionFrom(Vector3(0f, 0f, 0f), head)
        val f = if (g != null) Vector3(g[0] + g[3], g[1] + g[4], g[2] + g[5]) else root.convertPositionFrom(Vector3(0f, 0f, -1f), head)
        val fx = f.x - p.x; val fz = f.z - p.z
        if (fx * fx + fz * fz < 1e-6f) return false
        setNorthYaw(atan2(-fx, -fz))
        return true
    }

    /** Where the head points: origin and unit direction in the root frame (the last good reading), or null before tracking. */
    fun gaze(): FloatArray? {
        if (!placed) return null
        if (!hmdOn) { hmdOn = true; Log.i(TAG, "hmd tracking " + runCatching { hmd.start() }.getOrElse { it.toString() }) }
        val pose = runCatching { hmd.latestData?.hmdPose }.getOrNull() ?: return lastGaze
        val w = pose.position
        if (w.x == 0f && w.y == 0f && w.z == 0f) return lastGaze
        val fw = pose.rotation.rotateVector(Vector3(0f, 0f, -1f))
        val p = root.convertPositionFrom(w, null)
        val f = root.convertPositionFrom(Vector3(w.x + fw.x, w.y + fw.y, w.z + fw.z), null)
        val dx = f.x - p.x; val dy = f.y - p.y; val dz = f.z - p.z
        val l = sqrt(dx * dx + dy * dy + dz * dz)
        if (l > 1e-6f) lastGaze = floatArrayOf(p.x, p.y, p.z, dx / l, dy / l, dz / l)
        return lastGaze
    }

    /** Turns the whole sky (dome, ceiling, labels) so that azimuth 0 points along [yaw]. */
    fun setNorthYaw(yaw: Float) {
        northYaw = yaw
        sky.turn(yawQuat(northYaw)); skyUi.turn(yawQuat(northYaw)); ceil.turn(yawQuat(northYaw))
        skyRoom.syncFrame()
        layoutRoomSky()
    }

    /** Takes a new view of the room from PICO scene understanding: sky on the ceiling, globe on the table. */
    fun applyRoom(r: Room): Boolean {
        skyRoom.setRoom(r)
        layoutRoomSky()
        val f = root.convertPositionFrom(Vector3(0f, 0f, 0f), console)
        val t = r.bestTable(headPos, f.x, f.z) ?: return false
        seatOnTable(t.c[0], t.c[1], t.c[2])
        return true
    }

    /** Room-mode pass tags (rise, highest, set), sky-local, so they can turn with the user's view. */
    private val labelAt = arrayOfNulls<FloatArray>(3)

    /** Re-turns the pass tags on the room to the way the user now faces (main thread, each gaze tick). */
    fun refaceLabels() {
        if (skyRoom.room == null) return
        for (k in 0..2) { val a = labelAt[k] ?: continue; passLabels.getOrNull(k)?.turn(skyRoom.facing(a[0], a[1], a[2])) }
        skyRoom.refaceCaption()
    }

    /** Horizon ring and compass tags on the walls at eye level (or on the dome when there is no room). */
    fun layoutRoomSky() {
        skyRoom.syncFrame()
        val ring = FloatArray(96 * 3)
        for (i in 0 until 96) skyPoint(360.0 * i / 96, 0.0, ring, i * 3)
        horizon.update(ring, 96)
        // In a room the walls are the horizon; a drawn ring there only reads as a stray line across them.
        horizonEntity?.enabled = skyRoom.room == null
        val tmp = FloatArray(3)
        for ((k, e) in compassLabels.withIndex()) {
            e ?: continue
            skyPoint(90.0 * k, 6.0, tmp, 0, onWalls = true)
            val x = tmp[0] * 0.95f; val y = tmp[1]; val z = tmp[2] * 0.95f
            e.place(Vector3(x, y, z)); e.turn(yawQuat(atan2(-x, -z)))
        }
    }

    /** Seat the globe on a detected table top (y = table height). */
    fun seatOnTable(x: Float, y: Float, z: Float) {
        val dx = x - headPos.x; val dz = z - headPos.z
        val yaw = atan2(dx, dz) + PI.toFloat()
        deck.place(Vector3(x, y + GLOBE_RADIUS_M * 1.15f, z))
        deck.turn(yawQuat(yaw))
    }

    private var spinYaw = 0f
    fun addSpin(delta: Float) { spinYaw += delta; spin.turn(yawQuat(spinYaw)) }

    /** Propagates the whole catalogue (background) and pushes it to the GPU (main). */
    suspend fun tick(cat: Catalog) {
        val simMs = state.simMillis()
        val jd = Astro.jdFromMillis(simMs)
        val groups = state.groups
        val t0 = System.nanoTime()
        var drawn = 0
        val counts = HashMap<SatGroup, Int>()
        val sr = skyRoom.takeIf { it.hasCeiling }
        val selected = state.selected
        val obsNow = state.observer
        withContext(Dispatchers.Default) {
            sr?.begin(jd, obsNow, selected)
            for ((g, idx) in groupIndex) {
                val pos = groupPos.getValue(g)
                var n = 0
                val nor = groupNorad[g]
                if (g in groups) {
                    for ((k, i) in idx.withIndex()) {
                        val rec = cat.recs[i]
                        val st = Sgp4.propagate(rec, (jd - rec.epochJd) * 1440.0) ?: continue
                        toScene(st.rx, st.ry, st.rz, pos, n * 3)
                        n++
                        if (sr != null && nor != null) sr.sat(nor[k], st.rx, st.ry, st.rz)
                    }
                }
                counts[g] = n
                drawn += n
            }
        }
        val ms = (System.nanoTime() - t0) / 1e6
        val boost = if (drawn in 1..600) 2.5f else 1f
        for ((g, cloud) in clouds) { cloud.scale = boost; cloud.update(groupPos.getValue(g), counts[g] ?: 0) }
        state.propagateMs = ms
        state.drawnCount = drawn
        sr?.end()

        val gmst = Sgp4.gstime(jd)
        earth.turn(yawQuat(gmst.toFloat()))
        val s = Astro.sunDir(jd)
        val sv = FloatArray(3); toScene(s[0], s[1], s[2], sv, 0)
        night.turn(rotFromX(sv[0], sv[1], sv[2]))

        val obs = state.observer
        val oe = obs.ecef; val ov = FloatArray(3); toScene(oe[0], oe[1], oe[2], ov, 0)
        pin.place(Vector3(ov[0], ov[1], ov[2]))

        updateHighlights(cat, jd)
        updateSelected(cat, jd)
    }

    private fun updateHighlights(cat: Catalog, jd: Double) {
        markerNorad.clear()
        val list = state.highlight
        val tmp = FloatArray(3)
        for ((k, m) in markers.withIndex()) {
            val sat = list.getOrNull(k)?.let { cat.byNorad(it) }
            val st = sat?.let { Sgp4.propagateJd(cat.recs[it.index], jd) }
            if (sat == null || st == null) { m.enabled = false; continue }
            toScene(st.rx, st.ry, st.rz, tmp, 0)
            m.place(Vector3(tmp[0], tmp[1], tmp[2]))
            m.enabled = true
            markerNorad[m] = sat.norad
        }
    }

    private var lastOrbitFor = -1
    private var lastOrbitJd = 0.0
    private fun updateSelected(cat: Catalog, jd: Double) {
        val sat = state.selected?.let { cat.byNorad(it) }
        if (sat == null) { selMarker.enabled = false; selOrbitEntity.enabled = false; lastOrbitFor = -1; return }
        selOrbitEntity.enabled = true
        val rec = cat.recs[sat.index]
        val st = Sgp4.propagateJd(rec, jd) ?: run { selMarker.enabled = false; return }
        val tmp = FloatArray(3)
        toScene(st.rx, st.ry, st.rz, tmp, 0)
        selMarker.place(Vector3(tmp[0], tmp[1], tmp[2]))
        selMarker.enabled = true
        val e = DoubleArray(3)
        Astro.temeToEcef(st.rx, st.ry, st.rz, Sgp4.gstime(jd), e)
        val geo = Astro.ecefToGeodetic(e[0], e[1], e[2])
        state.selectedLive = LiveSat(sat.norad, geo[0], geo[1], geo[2], kotlin.math.sqrt(st.vx * st.vx + st.vy * st.vy + st.vz * st.vz),
            Astro.sunlit(st.rx, st.ry, st.rz, Astro.sunDir(jd)))
        if (lastOrbitFor != sat.norad || kotlin.math.abs(jd - lastOrbitJd) > 0.02) {
            val period = 1440.0 / sat.el.meanMotion
            val pts = FloatArray(180 * 3)
            for (i in 0 until 180) {
                val s2 = Sgp4.propagateJd(rec, jd + period * i / 180 / 1440.0) ?: continue
                toScene(s2.rx, s2.ry, s2.rz, pts, i * 3)
            }
            selOrbit.update(pts, 180)
            lastOrbitFor = sat.norad; lastOrbitJd = jd
        }
    }

    /** Draws [pass] across the room: azimuth measured from the direction the user faced at launch. */
    fun showSkyPass(cat: Catalog, pass: Pass?) {
        if (pass == null) { sky.enabled = false; skyRoom.tcaAt = null; return }
        val sat = cat.byNorad(pass.norad) ?: return
        val pts = Passes.track(cat.recs[sat.index], state.observer, pass.aosJd, pass.losJd, 96)
        val p = FloatArray(96 * 3); val side = FloatArray(96 * 3)
        val n = pts.size
        for ((i, tp) in pts.withIndex()) skyPoint(tp.azDeg, tp.elDeg, p, i * 3)
        for (i in 0 until n) {
            val a = (maxOf(i - 1, 0)) * 3; val b = (minOf(i + 1, n - 1)) * 3
            val tx = p[b] - p[a]; val ty = p[b + 1] - p[a + 1]; val tz = p[b + 2] - p[a + 2]
            val rx = p[i * 3]; val ry = p[i * 3 + 1]; val rz = p[i * 3 + 2]
            var sx = ry * tz - rz * ty; var sy = rz * tx - rx * tz; var sz = rx * ty - ry * tx
            val l = sqrt(sx * sx + sy * sy + sz * sz).coerceAtLeast(1e-6f)
            sx /= l; sy /= l; sz /= l
            side[i * 3] = sx; side[i * 3 + 1] = sy; side[i * 3 + 2] = sz
        }
        arc.update(p, side, n, if (skyRoom.room != null) 0.025f else 0.035f)
        sky.turn(yawQuat(northYaw)); skyUi.turn(yawQuat(northYaw)); ceil.turn(yawQuat(northYaw))
        sky.enabled = true
        skyRoom.tcaAt = null
        if (n > 0) {
            var top = 0
            for (i in pts.indices) if (pts[i].elDeg > pts[top].elDeg) top = i
            for ((k, idx) in listOf(0, top, n - 1).withIndex()) {
                val e = passLabels.getOrNull(k) ?: continue
                if (skyRoom.room != null) {
                    // On the room: hang the tag just in front of the arc, tilted to face the user.
                    val x = p[idx * 3] * 0.85f; val y = p[idx * 3 + 1] * 0.85f - 0.12f; val z = p[idx * 3 + 2] * 0.85f
                    e.place(Vector3(x, y, z)); e.turn(skyRoom.facing(x, y, z))
                    labelAt[k] = floatArrayOf(x, y, z)
                    if (k == 1) skyRoom.tcaAt = floatArrayOf(x, y, z)
                    continue
                }
                val x = p[idx * 3] * 0.96f; val y = p[idx * 3 + 1] + 0.30f; val z = p[idx * 3 + 2] * 0.96f
                e.place(Vector3(x, y, z)); e.turn(yawQuat(atan2(-x, -z)))
            }
            passPanel?.let { e ->
                val a = pts[top].azDeg * PI / 180
                // In a room, keep the card well inside the wall the pass crosses.
                val wall = if (skyRoom.room != null) { skyRoom.syncFrame(); skyRoom.castLocal(sin(a).toFloat(), 0f, (-cos(a)).toFloat(), false) } else -1f
                val r = if (wall > 0) (wall - 0.45f).coerceIn(0.8f, 1.5f) else 1.5f
                val x = (r * sin(a)).toFloat(); val z = (-r * cos(a)).toFloat()
                e.place(Vector3(x, if (skyRoom.room != null) -0.38f else -0.05f, z)); e.turn(yawQuat(atan2(-x, -z)))
            }
        }
        if (n > 0) {
            var top = 0
            for (i in pts.indices) if (pts[i].elDeg > pts[top].elDeg) top = i
            passMarker.place(Vector3(p[top * 3], p[top * 3 + 1], p[top * 3 + 2]))
        }
    }

    /** Bearing of a sky azimuth relative to the way the user faced the globe, degrees, positive = to the left. */
    fun relativeToFacing(azDeg: Double): Double {
        var d = Math.toDegrees((northYaw - headYaw).toDouble()) - azDeg
        while (d > 180) d -= 360
        while (d < -180) d += 360
        return d
    }

    fun skyPoint(azDeg: Double, elDeg: Double, out: FloatArray, o: Int, onWalls: Boolean = false) {
        val az = azDeg * PI / 180; val el = elDeg * PI / 180
        if (skyRoom.room != null) {
            // On the room: where this direction from the head meets the ceiling or a wall.
            val lx = (cos(el) * sin(az)).toFloat(); val ly = sin(el).toFloat(); val lz = (-cos(el) * cos(az)).toFloat()
            val k = (if (onWalls) skyRoom.castLocal(lx, ly, lz, false).let { if (it < 0) SKY_RADIUS_M else it } else skyRoom.smoothDist(lx, ly, lz)) * 0.97f
            out[o] = lx * k; out[o + 1] = ly * k; out[o + 2] = lz * k
            return
        }
        out[o] = (SKY_RADIUS_M * cos(el) * sin(az)).toFloat()
        out[o + 1] = (SKY_RADIUS_M * sin(el)).toFloat() - 0.25f
        out[o + 2] = (-SKY_RADIUS_M * cos(el) * cos(az)).toFloat()
    }

    /**
     * Replays the pass by running the clock: time jumps to the rise and runs fast enough to cross the sky in [seconds],
     * so the satellite itself (and every other dot on the ceiling) moves as it will on the night. A ping sounds from its
     * direction. The clock stops at the highest point, at normal speed.
     */
    suspend fun replay(cat: Catalog, pass: Pass, seconds: Double = 20.0) {
        val sat = cat.byNorad(pass.norad) ?: return
        val rec = cat.recs[sat.index]
        val rate = ((pass.losJd - pass.aosJd) * 86400.0 / seconds).toFloat().coerceAtLeast(1f)
        state.setSim(Astro.millisFromJd(pass.aosJd - 2.0 / 86400.0), rate)
        val out = FloatArray(3)
        var lastPing = 0L
        try {
            while (coroutineContext.isActive) {
                val jd = state.simJd()
                if (jd > pass.losJd) break
                val lk = Passes.lookAt(rec, state.observer, jd)
                if (lk != null && lk.elDeg > -1) {
                    skyPoint(lk.azDeg, maxOf(lk.elDeg, 0.0), out, 0)
                    passMarker.place(Vector3(out[0], out[1], out[2]))
                }
                val now = System.currentTimeMillis()
                if (now - lastPing > 2000) { ping?.let { runCatching { passMarker.playAudio(it) } }; lastPing = now }
                delay(33)
            }
        } finally {
            if (state.rate == rate) state.setSim(Astro.millisFromJd(pass.tcaJd), 1f)
            Passes.lookAt(rec, state.observer, pass.tcaJd)?.let { lk -> skyPoint(lk.azDeg, lk.elDeg, out, 0); passMarker.place(Vector3(out[0], out[1], out[2])) }
        }
    }

    /** Quaternion rotating +X onto the unit vector (x, y, z). */
    private fun rotFromX(x: Float, y: Float, z: Float): Quat {
        val ax = 0f; val ay = -z; val az = y // (1,0,0) x v
        val l = sqrt(ay * ay + az * az)
        val ang = acos(x.coerceIn(-1f, 1f))
        return if (l < 1e-6f) Quat() else Quat(Vector3(ax, ay / l, az / l), ang)
    }
}
