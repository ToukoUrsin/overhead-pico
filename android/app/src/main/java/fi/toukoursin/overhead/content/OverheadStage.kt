package fi.toukoursin.overhead.content

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.util.Log
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.base.AnchorUpdate
import com.pico.spatial.sense.plane.PlaneAnchor
import com.pico.spatial.sense.plane.PlaneTrackingManager
import fi.toukoursin.overhead.scene.Room
import fi.toukoursin.overhead.scene.RoomPlane
import fi.toukoursin.overhead.ui.CeilCaption
import fi.toukoursin.overhead.ui.CeilSatTag
import fi.toukoursin.overhead.ui.RoomPanel
import java.util.concurrent.ConcurrentHashMap
import com.pico.spatial.ui.design.PicoTheme
import com.pico.spatial.ui.foundation.content.SpatialView
import com.pico.spatial.ui.foundation.gesture.TargetEntity
import com.pico.spatial.ui.foundation.gesture.detectSpatialDragGesture
import com.pico.spatial.ui.foundation.gesture.detectSpatialTapGesture
import fi.toukoursin.overhead.app.AgentAction
import fi.toukoursin.overhead.app.AgentClient
import fi.toukoursin.overhead.app.AppState
import fi.toukoursin.overhead.app.Sfx
import fi.toukoursin.overhead.orbit.Astro
import fi.toukoursin.overhead.orbit.Catalog
import fi.toukoursin.overhead.orbit.Observer
import fi.toukoursin.overhead.orbit.Passes
import fi.toukoursin.overhead.orbit.SatGroup
import fi.toukoursin.overhead.scene.OrbitScene
import fi.toukoursin.overhead.scene.SKY_RADIUS_M
import fi.toukoursin.overhead.scene.place
import fi.toukoursin.overhead.scene.scaleTo
import fi.toukoursin.overhead.scene.turn
import fi.toukoursin.overhead.scene.yawQuat
import fi.toukoursin.overhead.ui.AskPanel
import fi.toukoursin.overhead.ui.GuideTag
import fi.toukoursin.overhead.ui.PassPanel
import fi.toukoursin.overhead.ui.PassTag
import fi.toukoursin.overhead.ui.SatPanel
import fi.toukoursin.overhead.ui.SkyLabel
import fi.toukoursin.overhead.ui.TimePanel
import fi.toukoursin.overhead.ui.TracePanel
import fi.toukoursin.overhead.ui.VerifiedNumbers
import fi.toukoursin.overhead.ui.VerifiedPanel
import fi.toukoursin.overhead.ui.fmtTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot

private const val TAG = "Overhead"
private const val SPATIAL_DATA = "com.picovr.permission.SPATIAL_DATA"

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** App-wide state survives recomposition and stage re-entry. */
object Overhead {
    val state = AppState()
    val history = ArrayList<Pair<String, String>>()
}

@Composable
fun OverheadStage() {
    val context = LocalContext.current
    val state = Overhead.state
    val scope = rememberCoroutineScope()
    var scene by remember { mutableStateOf<OrbitScene?>(null) }
    var verified by remember { mutableStateOf<VerifiedNumbers?>(null) }
    var replayJob by remember { mutableStateOf<Job?>(null) }

    fun updateGuide() {
        val sc = scene; val p = state.skyPass
        state.guide = if (sc == null || p == null) null else {
            val d = sc.relativeToFacing(p.tcaAzDeg)
            when { abs(d) < 35 -> "ahead"; abs(d) > 135 -> "behind"; d > 0 -> "left"; else -> "right" }
        }
    }

    fun northFromWall(sc: OrbitScene, e: Entity) {
        val wall = sc.skyRoom.wallEntities[e] ?: return
        sc.setNorthYaw(sc.skyRoom.northYawFor(wall))
        state.northWall = false; sc.skyRoom.showWalls(false); state.gazeWall = 0f
        state.northSet = true
        state.northFrom = "the " + wall.label.lowercase() + " you chose faces north"
        state.catalog?.let { cat -> sc.showSkyPass(cat, state.skyPass) }
        updateGuide()
        Log.i(TAG, "north from wall " + wall)
    }

    fun showPass(p: fi.toukoursin.overhead.orbit.Pass, replaySeconds: Double = 20.0) {
        val sc = scene ?: return
        val cat = state.catalog ?: return
        state.skyPass = p
        sc.showSkyPass(cat, p)
        updateGuide()
        replayJob?.cancel()
        replayJob = scope.launch { state.replaying = true; try { sc.replay(cat, p, replaySeconds) } finally { state.replaying = false } }
    }

    fun apply(a: AgentAction) {
        val cat = state.catalog
        when (a) {
            is AgentAction.Select -> state.selected = a.norad
            is AgentAction.Highlight -> { state.highlight = a.norads.take(40); state.highlightLabel = a.label }
            is AgentAction.Groups -> {
                state.groups = if (a.groups.isEmpty()) SatGroup.entries.toSet() else a.groups.map { SatGroup.parse(it) }.toSet()
                // Drop a selection (and its orbit ring) that the filter now hides.
                val selGroup = state.selected?.let { cat?.byNorad(it)?.group }
                if (selGroup != null && selGroup !in state.groups) { state.selected = null; state.selectedLive = null }
            }
            is AgentAction.SetTime -> {
                val ms = a.iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: state.simMillis()
                state.setSim(ms, a.rate)
            }
            is AgentAction.SetObserver -> state.observer = Observer(a.name, a.lat, a.lon, 0.0, a.tz)
            is AgentAction.ShowPass -> {
                if (cat == null) return
                val sat = cat.byNorad(a.norad) ?: return
                // Use the same mean elements the agent used (the server may hold newer ones than this headset).
                a.el?.let { e ->
                    runCatching {
                        val el = fi.toukoursin.overhead.orbit.GpElements(
                            noradId = a.norad, name = sat.name, epochJd = e.getDouble("epoch_jd"), meanMotion = e.getDouble("mean_motion"),
                            eccentricity = e.getDouble("eccentricity"), inclinationDeg = e.getDouble("inclination"), raanDeg = e.getDouble("raan"),
                            argPerigeeDeg = e.getDouble("arg_perigee"), meanAnomalyDeg = e.getDouble("mean_anomaly"), bstar = e.getDouble("bstar"))
                        val rec = fi.toukoursin.overhead.orbit.Satrec.from(el)
                        if (rec.error == 0) cat.recs[sat.index] = rec
                    }.onFailure { Log.w(TAG, "elements", it) }
                }
                val aosAgent = runCatching { Astro.jdFromMillis(Instant.parse(a.aos).toEpochMilli()) }.getOrNull() ?: return
                // Recompute the same pass on the headset and compare with the agent's (Skyfield) answer.
                val mine = Passes.find(cat.recs[sat.index], state.observer, aosAgent - 15.0 / 1440, 0.1, 0.0, 1).firstOrNull()
                if (mine != null) {
                    val d = (mine.aosJd - aosAgent) * 86400
                    state.crossCheck = "Cross-check: agent (Skyfield) says rise " + fmtTime(aosAgent, state.observer.tz, "HH:mm:ss.S") +
                        ", this headset's SGP4 says " + fmtTime(mine.aosJd, state.observer.tz, "HH:mm:ss.S") +
                        " (" + String.format(java.util.Locale.ROOT, "%.1f", abs(d)) + " s apart)."
                    state.selected = a.norad
                    state.passFromAnswer = true
                    showPass(mine)
                }
            }
        }
    }

    fun ask(q: String, tagFor: Int? = null) {
        if (state.asking) return
        state.tagAskNorad = tagFor; state.tagAnswer = null
        scope.launch {
            state.asking = true; state.agentError = null; state.passFromAnswer = false
            try {
                val r = AgentClient.ask(q, state.observer, state.simMillis(), state.selected, Overhead.history)
                state.answer = r.answer; state.steps = r.steps; state.agentModel = r.model
                if (tagFor != null && state.tagAskNorad == tagFor) { state.tagAnswer = r.answer; Sfx.land(); Log.i(TAG, "tag answer " + tagFor) }
                Overhead.history.add(q to r.answer)
                // A glance question ("Can I see it right now?") keeps the sky live: its answer may name a later pass,
                // but it does not jump the clock or draw that pass over the sky you are looking at (tap the pass row for that).
                r.actions.filter { tagFor == null || (it !is AgentAction.ShowPass && it !is AgentAction.SetTime) }.forEach { apply(it) }
            } catch (e: Exception) {
                Log.w(TAG, "ask failed", e)
                state.agentError = e.message ?: e.javaClass.simpleName
            } finally {
                state.asking = false
            }
        }
    }

    // Test hooks: `adb shell am broadcast -a fi.toukoursin.overhead.ASK --es q "..."` asks like the text field;
    // `-a fi.toukoursin.overhead.RATE --ef r 60 [--el t <epoch ms>]` sets the sky clock;
    // `-a fi.toukoursin.overhead.REPLAY [--ei s 45]` replays the drawn pass like the "Replay pass" button (in s seconds, default 20);
    // `-a fi.toukoursin.overhead.CLEAN --ez on true` hides the console panels for a clean camera view (filming only).
    // Guarded by the DUMP permission, which only the adb shell holds, so other apps cannot send it.
    DisposableEffect(Unit) {
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.action == "fi.toukoursin.overhead.RATE") {
                    val t = i.getLongExtra("t", 0L)
                    state.setSim(if (t > 0) t else state.simMillis(), i.getFloatExtra("r", 1f).coerceIn(1f, 600f)); return
                }
                if (i.action == "fi.toukoursin.overhead.CLEAN") { state.consoleHidden = i.getBooleanExtra("on", true); return }
                if (i.action == "fi.toukoursin.overhead.REPLAY") { state.skyPass?.let { showPass(it, i.getIntExtra("s", 20).coerceIn(5, 300).toDouble()) }; return }
                val q = i.getStringExtra("q")?.trim().orEmpty()
                if (q.isNotEmpty()) { state.question = q; ask(q) }
            }
        }
        ContextCompat.registerReceiver(context, rx, IntentFilter("fi.toukoursin.overhead.ASK").apply { addAction("fi.toukoursin.overhead.REPLAY"); addAction("fi.toukoursin.overhead.RATE"); addAction("fi.toukoursin.overhead.CLEAN") },
            android.Manifest.permission.DUMP, null, ContextCompat.RECEIVER_EXPORTED)
        onDispose { runCatching { context.unregisterReceiver(rx) } }
    }

    // Catalogue: bundled snapshot first (works offline), then a fresher copy from the backend.
    LaunchedEffect(Unit) {
        if (state.catalog == null) {
            val cat = withContext(Dispatchers.Default) {
                Catalog.parse(context.assets.open("gp_active.csv").bufferedReader().readText())
            }
            state.catalog = cat
            state.catalogStatus = "Bundled snapshot: " + cat.sourceLine
            verified = runCatching {
                val j = JSONObject(context.assets.open("verified.json").bufferedReader().readText())
                VerifiedNumbers(j.getDouble("sgp4_max_position_error_km"), j.getInt("sgp4_points"), j.getInt("sgp4_satellites"),
                    j.optDouble("agent_pass_median_error_s").takeIf { !it.isNaN() }, j.optInt("pass_questions"), j.optDouble("guess_median_error_min").takeIf { !it.isNaN() }?.let { Math.round(it).toInt() }, j.optInt("guess_answered"),
                    j.optDouble("pass_finder_rise_median_s").takeIf { !it.isNaN() }, j.optInt("pass_finder_matched"))
            }.getOrNull()
            var live = false
            AgentClient.fetchCatalogCsv()?.let { csv ->
                val fresh = withContext(Dispatchers.Default) { runCatching { Catalog.parse(csv) }.getOrNull() }
                if (fresh != null && fresh.sats.size > 1000) {
                    state.catalog = fresh
                    state.catalogStatus = "Live: " + fresh.sourceLine
                    live = "snapshot" !in fresh.sourceLine
                }
            }
            // The backend only had its snapshot (CelesTrak turned it away this cycle): fetch from the headset instead.
            Log.i(TAG, "catalogue from backend: live=" + live)
            if (!live) AgentClient.fetchCelestrakDirect(context.cacheDir)?.let { (csv, at) ->
                Log.i(TAG, "celestrak direct: " + csv.length + " chars")
                val iso = java.time.Instant.ofEpochMilli(at).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString()
                val fresh = withContext(Dispatchers.Default) { runCatching { Catalog.parseCelestrak(csv, "CelesTrak GP data, GROUP=active, fetched $iso by this headset") }.onFailure { Log.w(TAG, "celestrak parse", it) }.getOrNull() }
                if (fresh != null && fresh.sats.size > 1000) {
                    state.catalog = fresh
                    state.catalogStatus = "Live: " + fresh.sourceLine
                }
            }
        }
    }

    // Main loop: propagate and draw.
    LaunchedEffect(scene) {
        val sc = scene ?: return@LaunchedEffect
        var attached: Catalog? = null
        var t = 0
        while (!sc.placed && t < 30) { if (sc.tryPlace()) break; delay(100); t++ }
        if (!sc.placed) sc.placeDefault()
        while (true) {
            val cat = state.catalog
            if (cat != null) {
                if (cat !== attached) { sc.attachCatalog(); attached = cat }
                val start = System.currentTimeMillis()
                runCatching { sc.tick(cat) }.onFailure { Log.e(TAG, "tick", it) }
                state.clockTick = state.simMillis() / 1000
                val interval = if (state.rate == 1f) 500L else 66L
                delay((interval - (System.currentTimeMillis() - start)).coerceAtLeast(16L))
            } else delay(100)
        }
    }

    // Passes for the selected satellite (recomputed when selection, observer or clock jumps change).
    LaunchedEffect(state.selected, state.observer, state.catalog, (state.simJd() * 24).toLong()) {
        val cat = state.catalog ?: return@LaunchedEffect
        val sat = state.selected?.let { cat.byNorad(it) } ?: return@LaunchedEffect
        val jd = state.simJd()
        state.selectedPasses = withContext(Dispatchers.Default) { Passes.find(cat.recs[sat.index], state.observer, jd, 2.0, 10.0, 6) }
    }

    // Room scan at launch: PICO plane detection finds the ceiling (the sky is drawn on it), the walls and a table for the globe.
    LaunchedEffect(scene, state.roomScan) {
        val sc = scene ?: return@LaunchedEffect
        if (state.roomScan == 0) return@LaunchedEffect
        var w = 0
        while (!sc.placed && w < 50) { delay(100); w++ }
        state.roomStatus = "Looking at your room…"
        val act = context.findActivity() ?: return@LaunchedEffect
        if (ContextCompat.checkSelfPermission(act, SPATIAL_DATA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(act, arrayOf(SPATIAL_DATA), 7)
        }
        var n = 0
        while (ContextCompat.checkSelfPermission(act, SPATIAL_DATA) != PackageManager.PERMISSION_GRANTED && n < 120) { delay(500); n++ }
        if (ContextCompat.checkSelfPermission(act, SPATIAL_DATA) != PackageManager.PERMISSION_GRANTED) {
            state.roomStatus = "Spatial data permission not granted: the sky is drawn as a dome around you."
            state.placement = "Globe placed in front of you"
            return@LaunchedEffect
        }
        val anchors = ConcurrentHashMap<java.util.UUID, PlaneAnchor>()
        val changes = java.util.concurrent.atomic.AtomicInteger(0)
        val sub = runCatching {
            PlaneTrackingManager.subscribeAnchorUpdate { upd ->
                val a = upd.anchor
                when (upd.event) {
                    AnchorUpdate.Event.REMOVED -> anchors.remove(a.anchorUUID)
                    AnchorUpdate.Event.UNKNOWN -> {}
                    else -> anchors[a.anchorUUID] = a
                }
                changes.incrementAndGet()
            }.also { PlaneTrackingManager.start() }
        }.onFailure { Log.w(TAG, "plane tracking", it) }.getOrNull()
        if (sub == null) {
            state.roomStatus = "Plane detection unavailable: the sky is drawn as a dome around you."
            return@LaunchedEffect
        }
        runCatching { PlaneTrackingManager.loadAllAnchors().forEach { anchors[it.anchorUUID] = it }; changes.incrementAndGet() }
            .onFailure { Log.w(TAG, "loadAllAnchors", it) }
        var seen = -1
        var t = 0
        try {
            while (t < 90) {
                if (changes.get() != seen && anchors.isNotEmpty()) {
                    delay(800) // let a burst of updates land, then rebuild once
                    seen = changes.get()
                    val planes = anchors.values.mapNotNull { a -> runCatching { RoomPlane.from(a, sc.root) }.onFailure { Log.w(TAG, "plane", it) }.getOrNull() }
                    val room = Room(planes, sc.headPos)
                    val seated = sc.applyRoom(room)
                    state.roomSummary = room.summary()
                    state.roomReady = room.ceilings.isNotEmpty()
                    if (seated) { state.onTable = true; state.placement = "Globe seated on your table (PICO plane detection)" }
                    state.roomStatus = if (state.roomReady) "Look up: your ceiling is open to the real sky over {place}." +
                        (if (seated) " The globe is on your table." else "")
                    else "No ceiling found yet: the sky is drawn as a dome around you."
                    state.skyPass?.let { p -> state.catalog?.let { sc.showSkyPass(it, p) } }
                }
                delay(500); t++
            }
        } finally {
            runCatching { sub.cancel() }
        }
    }

    // Head gaze: hold on a wall to set north from it; look at a ceiling dot to name it, hold to follow it.
    LaunchedEffect(scene) {
        val sc = scene ?: return@LaunchedEffect
        var wallE: Entity? = null
        var wallSince = 0L; var satN = -1; var satSince = 0L; var askedN = -1; var pickAt = 0L; var lastGazeAsk = 0L; var rising = false
        while (true) {
            delay(if (sc.skyRoom.revealing) 16 else 120)
            val now = System.currentTimeMillis()
            val gw = sc.gaze()
            if (sc.skyRoom.revealing) sc.skyRoom.animate(now, gw != null && gw[4] > 0.55f)
            if (state.northWall) {
                val e = gw?.let { sc.skyRoom.wallAt(it) }
                if (e == null || e != wallE) { wallE = e; wallSince = now }
                val prog = ((now - wallSince) / 2000f).coerceAtMost(1f)
                sc.skyRoom.lightWall(e, prog); state.gazeWall = prog
                if (e != null && prog >= 1f) { northFromWall(sc, e); wallE = null }
            }
            if (sc.ceil.enabled) {
                val g = gw?.let { w -> val o = sc.skyRoom.worldToLocal(w[0], w[1], w[2]); val f = sc.skyRoom.worldToLocal(w[0] + w[3], w[1] + w[4], w[2] + w[5]); floatArrayOf(o.x, o.y, o.z, f.x - o.x, f.y - o.y, f.z - o.z) }
                if (g != null && g[3] * g[3] + g[5] * g[5] > 1e-6f) { sc.skyRoom.viewYaw = kotlin.math.atan2(-g[3], -g[5]); sc.refaceLabels() }
                sc.skyRoom.followSel = state.skyPass != null
                val n = g?.let { sc.skyRoom.satAt(it) } ?: -1
                if (n < 0 || n != satN) { satN = n; satSince = now }
                sc.skyRoom.gazeNorad = n
                state.gazeNorad = n.takeIf { it >= 0 && it != state.selected }
                if (n >= 0 && now - satSince >= 800 && state.selected != n && state.skyPass == null) { state.selected = n; state.gazeNorad = null; pickAt = now; Log.i(TAG, "ceiling gaze pick " + n); AgentClient.warm() }
                // Keep looking at the picked satellite: the agent is asked about it, as a pinch on it would.
                if (n < 0) askedN = -1
                // One gaze question at a time: after one, the next needs half a minute, so a fast satellite drifting out of view never sets off another.
                val held = n >= 0 && n == state.selected && n != askedN && !state.asking && state.skyPass == null && now - lastGazeAsk > 30000
                val holdFrom = maxOf(satSince + 800, pickAt)
                state.gazeAsk = if (held) ((now - holdFrom) / 1700f).coerceIn(0f, 1f) else 0f
                // Sound first: a tone climbs while the ring fills, and stops the moment you look away.
                if (held && state.gazeAsk > 0f && !rising) { rising = true; Sfx.rise((1700 - (now - holdFrom)).toInt().coerceIn(300, 1700)) }
                if (!held && rising) { rising = false; Sfx.stopRise() }
                if (n != state.tagAskNorad && state.tagAnswer != null && n >= 0) { state.tagAnswer = null; state.tagAskNorad = null }
                if (held && state.gazeAsk >= 1f) {
                    askedN = n; state.gazeAsk = 0f; lastGazeAsk = now; rising = false
                    state.catalog?.byNorad(n)?.name?.let { name -> Log.i(TAG, "ceiling gaze ask " + n); Sfx.chime(); run { val q = "What is " + name + "? Can I see it right now?"; state.question = q; ask(q, n) } }
                }
            }
        }
    }

    PicoTheme {
        SpatialView(
            modifier = Modifier.fillMaxSize()
                .pointerInput(scene) {
                    detectSpatialTapGesture(context, TargetEntity.any()) { v ->
                        val sc = scene ?: return@detectSpatialTapGesture
                        Log.i(TAG, "tap target=" + v.targetEntity + " kind=" + v.interactionKind)
                        val e = v.targetEntity
                        // Look at a satellite on the ceiling and pinch: ask the agent about the one you are looking at.
                        if (e == null || e == sc.ceil) {
                            val g = sc.skyRoom.gazeNorad
                            val name = state.catalog?.byNorad(g)?.name
                            if (g >= 0 && name != null && !state.asking) { state.selected = g; Log.i(TAG, "ceiling gaze pinch " + g); Sfx.chime(); run { val q = "What is " + name + "? Can I see it right now?"; state.question = q; ask(q, g) } }
                            return@detectSpatialTapGesture
                        }
                        sc.markerNorad[e]?.let { state.selected = it }
                        sc.skyRoom.poolNorad[e]?.let { n ->
                            state.selected = n; Log.i(TAG, "ceiling pick " + n)
                            val name = state.catalog?.byNorad(n)?.name
                            if (name != null && !state.asking) { Sfx.chime(); run { val q = "What is " + name + "? Can I see it right now?"; state.question = q; ask(q, n) } }
                        }
                        if (sc.skyRoom.wallEntities.containsKey(e)) northFromWall(sc, e)
                    }
                }
                .pointerInput(scene) {
                    val sc = scene ?: return@pointerInput
                    detectSpatialDragGesture(context, TargetEntity.hit(sc.earth), { _, v -> sc.addSpin(v.dragAmount.x * 0.004f) }, { _ -> }, { _ -> }, { _ -> })
                },
            attachments = {
                AttachmentPanel("ask") { PicoTheme { AskPanel(state, ::ask) } }
                AttachmentPanel("trace") { PicoTheme { TracePanel(state) } }
                AttachmentPanel("sat") { PicoTheme { SatPanel(state) { showPass(it) } } }
                AttachmentPanel("verified") { PicoTheme { VerifiedPanel(state, verified) } }
                AttachmentPanel("time") { PicoTheme { TimePanel(state) } }
                AttachmentPanel("pass") { PicoTheme { PassPanel(state, onReplay = { state.skyPass?.let { showPass(it) } }, onClose = { state.skyPass = null; scene?.showSkyPass(state.catalog ?: return@PassPanel, null) },
                    onSetNorth = { val sc = scene; val cat = state.catalog; if (sc != null && cat != null && sc.setNorthHere()) { state.northSet = true; sc.showSkyPass(cat, state.skyPass); updateGuide() } }) } }
                AttachmentPanel("guide") { PicoTheme { GuideTag(state) } }
                AttachmentPanel("room") { PicoTheme { RoomPanel(state, onNorthWall = { val sc = scene; if (sc != null) { state.northWall = !state.northWall; sc.skyRoom.showWalls(state.northWall) } }, onRescan = { state.roomScan++ }) } }
                AttachmentPanel("ceil-cap") { PicoTheme { CeilCaption(state) } }
                AttachmentPanel("ceil-sat") { PicoTheme { CeilSatTag(state) } }
                for (c in listOf("N", "E", "S", "W")) AttachmentPanel("sky-" + c) { PicoTheme { SkyLabel(c) } }
                for (k in listOf("aos", "tca", "los")) AttachmentPanel("sky-" + k) { PicoTheme { PassTag(state, k) } }
            },
            update = { _, attachments ->
                val sc = scene
                if (sc != null) {
                    val on = state.skyPass != null
                    attachments.entity("guide")?.let { it.enabled = on && state.guide != null && !state.consoleHidden }
                    for (id in listOf("ask", "trace", "sat", "verified", "time", "room")) attachments.entity(id)?.let { it.enabled = !state.consoleHidden }
                    attachments.entity("pass")?.let { it.enabled = on && !state.consoleHidden }
                    for (id in listOf("sky-aos", "sky-tca", "sky-los")) attachments.entity(id)?.let { it.enabled = on && !(id == "sky-tca" && state.tcaCovered) }
                    for (id in listOf("sky-N", "sky-E", "sky-S", "sky-W")) attachments.entity(id)?.let { it.enabled = on || (state.roomReady && state.skyOpen) }
                    attachments.entity("ceil-cap")?.let { it.enabled = state.roomReady && state.skyOpen }
                    attachments.entity("ceil-sat")?.let { it.enabled = state.roomReady && state.skyOpen && (state.selOnCeiling || state.gazeNorad != null) }
                }
            },
        ) { content, attachments ->
            val sc = OrbitScene(context, state)
            sc.build()
            content.addEntity(sc.root)
            fun put(id: String, parent: Entity, x: Float, y: Float, z: Float, yawDeg: Float, s: Float = 1f) {
                attachments.entity(id)?.let { e ->
                    parent.addChild(e)
                    e.place(Vector3(x, y, z))
                    e.turn(yawQuat((yawDeg * PI / 180).toFloat()))
                    if (s != 1f) e.scaleTo(s)
                }
            }
            put("ask", sc.console, -0.52f, 0.06f, 0.12f, 26f)
            put("trace", sc.console, -0.52f, -0.38f, 0.12f, 26f)
            put("sat", sc.console, 0.50f, 0.06f, 0.12f, -26f)
            put("verified", sc.console, 0.50f, -0.36f, 0.12f, -26f)
            put("time", sc.console, 0f, -0.33f, 0.14f, 0f)
            put("guide", sc.console, 0f, 0.27f, 0.06f, 0f)
            put("room", sc.console, 0f, 0.47f, 0.02f, 0f, 0.9f)
            put("ceil-cap", sc.skyUi, 0f, 0.9f, -0.6f, 0f, 1.6f)
            put("ceil-sat", sc.skyUi, 0f, 0.9f, -0.6f, 0f, 1.5f)
            put("pass", sc.skyUi, 0f, 0.45f, -SKY_RADIUS_M + 0.3f, 0f, 1.7f)
            val r = SKY_RADIUS_M - 0.05f
            put("sky-N", sc.skyUi, 0f, -0.15f, -r, 0f, 2.2f)
            put("sky-E", sc.skyUi, r, -0.15f, 0f, -90f, 2.2f)
            put("sky-S", sc.skyUi, 0f, -0.15f, r, 180f, 2.2f)
            put("sky-W", sc.skyUi, -r, -0.15f, 0f, 90f, 2.2f)
            for (k in listOf("aos", "tca", "los")) put("sky-" + k, sc.skyUi, 0f, 0f, -r, 0f, 2.4f)
            sc.passLabels = listOf("aos", "tca", "los").map { attachments.entity("sky-" + it) }
            sc.passPanel = attachments.entity("pass")
            sc.compassLabels = listOf("N", "E", "S", "W").map { attachments.entity("sky-" + it) }
            sc.skyRoom.capPanel = attachments.entity("ceil-cap")
            sc.skyRoom.satTag = attachments.entity("ceil-sat")
            scene = sc
        }
    }
}
