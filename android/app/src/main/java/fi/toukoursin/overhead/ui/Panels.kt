package fi.toukoursin.overhead.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pico.spatial.ui.design.Text
import com.pico.spatial.ui.design.TextField
import fi.toukoursin.overhead.app.AppState
import fi.toukoursin.overhead.orbit.Astro
import fi.toukoursin.overhead.orbit.OrbitFacts
import fi.toukoursin.overhead.orbit.Pass
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

object Ink {
    val paper = Color(0xF7F8F7F3)
    val ink = Color(0xFF16181B)
    val soft = Color(0xFF5E646B)
    val faint = Color(0xFF9AA0A6)
    val line = Color(0x1F16181B)
    val accent = Color(0xFFD9480F)
    val amber = Color(0xFFF2A93B)
    val ok = Color(0xFF2B8A3E)
    val chip = Color(0xFFEDEEEA)
}

@Composable
fun Card(width: Dp, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier.width(width).background(Ink.paper, RoundedCornerShape(28.dp)).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

@Composable
fun Eyebrow(text: String) = Text(text.uppercase(Locale.ROOT), color = Ink.faint, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.2.sp)

@Composable
fun Title(text: String) = Text(text, color = Ink.ink, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)

@Composable
fun Body(text: String, color: Color = Ink.ink, size: Int = 18) = Text(text, color = color, fontSize = size.sp, lineHeight = (size * 1.4).sp)

@Composable
fun Pill(label: String, active: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .background(if (active) Ink.ink else Ink.chip, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) { Text(label, color = if (active) Color.White else Ink.ink, fontSize = 15.sp) }
}

@Composable
fun Stat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(value, color = Ink.ink, fontSize = 22.sp, fontWeight = FontWeight.Medium)
        Text(label, color = Ink.soft, fontSize = 14.sp)
    }
}

fun fmtTime(jd: Double, tz: String, pattern: String = "EEE d MMM HH:mm"): String {
    val zone = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneId.of("UTC"))
    return DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH).withZone(zone).format(Instant.ofEpochMilli(Astro.millisFromJd(jd)))
}

fun fmtIn(jdTarget: Double, jdNow: Double): String {
    val min = ((jdTarget - jdNow) * 1440).roundToInt()
    return when {
        min < 0 -> "now"
        min < 60 -> "in " + min + " min"
        min < 48 * 60 -> "in " + (min / 60) + " h " + (min % 60) + " min"
        else -> "in " + (min / 1440) + " d " + ((min % 1440) / 60) + " h"
    }
}

val QUICK = listOf(
    "When can I see the ISS from here?",
    "What is overhead right now?",
    "What can I see by eye right now?",
    "How high is the Chinese space station?",
    "Fast-forward 90 minutes",
)

@Composable
fun AskPanel(state: AppState, onAsk: (String) -> Unit) {
    Card(540.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(10.dp).background(Ink.accent, CircleShape))
            Spacer(Modifier.width(10.dp))
            Text("Overhead", color = Ink.ink, fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
        }
        @Suppress("UNUSED_VARIABLE") val tick = state.clockTick // recompose as the clock moves
        Body(state.observer.name + " · " + fmtTime(state.simJd(), state.observer.tz, "EEE d MMM HH:mm") +
            (if (state.isLive) " · live" else " · simulated ×" + state.rate.roundToInt()), Ink.soft, 15)
        if (state.answer.isEmpty() && state.steps.isEmpty())
            Body("Tap a question below or type your own. Tap a highlighted satellite on the globe to select it.", Ink.soft, 16)
        TextField(
            value = state.question,
            onValueChange = { state.question = it },
            placeholder = { Text("Ask about the sky above you") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Question" },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill(if (state.asking) "Thinking…" else "Ask", active = true) { if (!state.asking && state.question.isNotBlank()) onAsk(state.question) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (q in QUICK) {
                Text(q, color = Ink.soft, fontSize = 17.sp, modifier = Modifier
                    .clickable { state.question = q; onAsk(q) }
                    .semantics { contentDescription = q }
                    .padding(vertical = 4.dp))
            }
        }
        if (state.answer.isNotEmpty() || state.agentError != null) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.line))
            state.agentError?.let { Body("Agent unavailable: " + it.take(160), Ink.accent, 16) }
            if (state.answer.isNotEmpty()) Body(state.answer, Ink.ink, 19)
            state.skyPass?.takeIf { state.passFromAnswer }?.let { p ->
                Body("Drawn on the sky around you: it peaks in the " + Astro.compass(p.tcaAzDeg) + ", " + p.maxElDeg.roundToInt() + "° up. " + guideSentence(state.guide), Ink.accent, 16)
            }
        }
    }
}

private val TOOL_WORDS = mapOf(
    "search_catalog" to "Looked it up", "get_state" to "Found where it is", "next_passes" to "Predicted passes",
    "whats_overhead" to "Checked the sky", "highlight" to "Marked on the globe", "filter_groups" to "Filtered the globe",
    "set_time" to "Moved the clock", "set_observer" to "Moved you", "show_pass" to "Drew the pass",
)

@Composable
fun TracePanel(state: AppState) {
    Card(540.dp) {
        Eyebrow("How the agent found it")
        if (state.steps.isEmpty()) Body("Each step the agent takes shows here: looking up a satellite, predicting its passes, drawing the pass around you.", Ink.soft, 17)
        for ((k, s) in state.steps.takeLast(6).withIndex()) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top) {
                Text((k + 1).toString(), color = Ink.accent, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(20.dp))
                Column(Modifier.weight(1f)) {
                    Text(TOOL_WORDS[s.tool] ?: s.tool, color = Ink.ink, fontSize = 18.sp, fontWeight = FontWeight.Medium)
                    Text(s.summary.take(90), color = Ink.soft, fontSize = 16.sp)
                }
            }
        }
    }
}

fun guideSentence(g: String?) = when (g) {
    "left" -> "Turn to your left to find it."
    "right" -> "Turn to your right to find it."
    "behind" -> "It is behind you: turn around."
    "ahead" -> "Look up, past the globe."
    else -> "Turn to find it."
}

/** Big arrow above the globe that points the user at the drawn pass. */
@Composable
fun GuideTag(state: AppState) {
    val g = state.guide ?: return
    if (state.skyPass == null) return
    val arrow = when (g) { "left" -> "←"; "right" -> "→"; "behind" -> "↻"; else -> "↑" }
    val words = when (g) { "left" -> "Turn left"; "right" -> "Turn right"; "behind" -> "Turn around"; else -> "Look up ahead" }
    Row(
        modifier = Modifier.background(Ink.accent, RoundedCornerShape(999.dp)).padding(horizontal = 26.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(arrow, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.SemiBold)
        Text(words, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun SatPanel(state: AppState, onShowPass: (Pass) -> Unit) {
    val cat = state.catalog
    val sat = state.selected?.let { cat?.byNorad(it) }
    @Suppress("UNUSED_VARIABLE") val tick = state.clockTick
    Card(480.dp) {
        Eyebrow("Selected")
        if (sat == null) { Body("Tap a highlighted satellite, or ask about one.", Ink.soft); return@Card }
        Title(sat.name)
        Body("NORAD " + sat.norad + " · " + sat.intlDes + " · " + sat.group.label, Ink.soft, 15)
        // Only show live numbers and passes computed for this satellite (not the previous selection's).
        val live = state.selectedLive?.takeIf { it.norad == sat.norad }
        val passes = state.selectedPasses.filter { it.norad == sat.norad }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Stat("altitude", live?.let { it.altKm.roundToInt().toString() + " km" } ?: "–")
            Stat("speed", live?.let { String.format(Locale.ROOT, "%.2f km/s", it.speedKmS) } ?: "–")
            Stat("over", live?.let { String.format(Locale.ROOT, "%.1f°%s %.1f°%s", abs(it.latDeg), if (it.latDeg >= 0) "N" else "S", abs(it.lonDeg), if (it.lonDeg >= 0) "E" else "W") } ?: "–")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Stat("period", String.format(Locale.ROOT, "%.1f min", OrbitFacts.periodMin(sat.el)))
            Stat("inclination", String.format(Locale.ROOT, "%.1f°", sat.el.inclinationDeg))
            Stat("elements age", String.format(Locale.ROOT, "%.0f h", (state.simJd() - sat.el.epochJd) * 24))
        }
        Body(if (live?.sunlit == true) "In sunlight now" else "In Earth's shadow now", Ink.soft, 15)
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.line))
        Eyebrow("Next passes over " + state.observer.name)
        val now = state.simJd()
        if (passes.isEmpty()) Body(if (state.selectedPasses.isEmpty()) "No pass peaking above 10° in the next 2 days." else "Working out passes…", Ink.soft, 16)
        for (p in passes.take(4)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { onShowPass(p) }.semantics { contentDescription = "Show pass " + fmtTime(p.aosJd, state.observer.tz) }.padding(vertical = 4.dp)) {
                Text(fmtTime(p.aosJd, state.observer.tz), color = Ink.ink, fontSize = 18.sp, modifier = Modifier.width(170.dp))
                Text(p.maxElDeg.roundToInt().toString() + "° max · " + Astro.compass(p.aosAzDeg) + "→" + Astro.compass(p.losAzDeg), color = Ink.soft, fontSize = 16.sp, modifier = Modifier.weight(1f))
                Text(if (p.visible) String.format(Locale.ROOT, "visible · mag %.1f", p.peakMag) else fmtIn(p.aosJd, now), color = if (p.visible) Ink.ok else Ink.faint, fontSize = 15.sp)
            }
        }
        if (passes.isNotEmpty() && passes.take(4).none { it.visible })
            Body(if (passes.take(4).any { it.tooFar }) "None of these is visible to the eye: this satellite is too faint to see without a telescope."
                 else "None of these is visible to the eye (daylight or Earth's shadow). Ask when you can see it.", Ink.faint, 14)
    }
}

class VerifiedNumbers(val sgp4MaxErrKm: Double, val sgp4Points: Int, val sgp4Sats: Int, val passMedianErrS: Double?, val passQuestions: Int, val guessMedianMin: Int?, val guessAnswered: Int, val passFinderMedianS: Double? = null, val passFinderMatched: Int = 0)

@Composable
fun VerifiedPanel(state: AppState, nums: VerifiedNumbers?) {
    Card(480.dp) {
        Eyebrow("Checked on this headset")
        val cc = state.crossCheck
        if (cc != null) Body(cc, Ink.ok, 18)
        else Body("When the agent draws a pass, the headset works it out again with its own orbit code and shows the difference here.", Ink.soft, 17)
        val cat = state.catalog
        if (cat != null) Body(String.format(Locale.ROOT, "%,d satellites from CelesTrak, orbits updated about %.0f h ago", cat.sats.size, cat.medianAgeHours(state.simJd())), Ink.soft, 15)
        else Body(state.catalogStatus, Ink.soft, 15)
        if (state.showTests && nums != null) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.line))
            Body(String.format(Locale.ROOT, "Orbit code: within %.0f µm of the reference over %,d test points.", nums.sgp4MaxErrKm * 1e9, nums.sgp4Points), Ink.ink, 15)
            if (nums.passFinderMedianS != null)
                Body(String.format(Locale.ROOT, "Pass finder: rise times a median %.2f s from Skyfield over %,d passes.", nums.passFinderMedianS, nums.passFinderMatched), Ink.ink, 15)
            if (nums.passMedianErrS != null)
                Body(String.format(Locale.ROOT, "Agent: rise times within %.2f s (median) on %d test questions.", nums.passMedianErrS, nums.passQuestions) +
                    (nums.guessMedianMin?.let { g -> " The same model guessing without tools: off by a median " + (if (g >= 120) String.format(Locale.ROOT, "%.0f h", g / 60.0) else "$g min") + "." } ?: ""), Ink.ink, 15)
            Body(String.format(Locale.ROOT, "%,d satellites moved in %.0f ms on this device. Globe to scale up to low orbit; higher orbits drawn closer in.", state.drawnCount, state.propagateMs), Ink.faint, 14)
        }
        Pill(if (state.showTests) "Hide test results" else "Test results") { state.showTests = !state.showTests }
    }
}

@Composable
fun TimePanel(state: AppState) {
  Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Row(
        modifier = Modifier.background(Ink.paper, RoundedCornerShape(999.dp)).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Pill("−1 h") { state.shift(-60.0) }
        Pill("Now", active = state.isLive) { state.resetClock() }
        Pill("+1 h") { state.shift(60.0) }
        Pill("×60", active = state.rate == 60f) { state.changeRate(if (state.rate == 60f) 1f else 60f) }
        Pill("×600", active = state.rate == 600f) { state.changeRate(if (state.rate == 600f) 1f else 600f) }
    }
    Text(state.placement, color = Color.White, fontSize = 14.sp,
        modifier = Modifier.background(Color(0x99000000), RoundedCornerShape(999.dp)).padding(horizontal = 12.dp, vertical = 4.dp))
  }
}

@Composable
fun SkyLabel(text: String) {
    Text(text, color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Light,
        modifier = Modifier.background(Color(0x66000000), RoundedCornerShape(999.dp)).padding(horizontal = 18.dp, vertical = 6.dp))
}

/** Small tag on the sky dome at the rise, highest point and set of the drawn pass. */
@Composable
fun PassTag(state: AppState, which: String) {
    val p = state.skyPass ?: return
    val tz = state.observer.tz
    val (label, sub) = when (which) {
        "aos" -> "Rises " + fmtTime(p.aosJd, tz, "HH:mm") to Astro.compass(p.aosAzDeg)
        "tca" -> "Highest " + fmtTime(p.tcaJd, tz, "HH:mm") to (p.maxElDeg.roundToInt().toString() + "° up · " + Astro.compass(p.tcaAzDeg))
        else -> "Sets " + fmtTime(p.losJd, tz, "HH:mm") to Astro.compass(p.losAzDeg)
    }
    Column(
        modifier = Modifier.background(Ink.paper, RoundedCornerShape(18.dp)).padding(horizontal = 18.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(label, color = Ink.ink, fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
        Text(sub, color = Ink.soft, fontSize = 18.sp)
    }
}

@Composable
fun PassPanel(state: AppState, onReplay: () -> Unit, onClose: () -> Unit, onSetNorth: () -> Unit) {
    val p = state.skyPass ?: return
    val sat = state.catalog?.byNorad(p.norad)
    Card(420.dp) {
        Eyebrow("Look here")
        Title((sat?.name ?: p.norad.toString()))
        Body("Rises " + fmtTime(p.aosJd, state.observer.tz) + " in the " + Astro.compass(p.aosAzDeg) +
            ", highest " + p.maxElDeg.roundToInt() + "° at " + fmtTime(p.tcaJd, state.observer.tz, "HH:mm:ss") +
            ", sets in the " + Astro.compass(p.losAzDeg) + ".", Ink.ink, 16)
        Body((if (p.visible) String.format(Locale.ROOT, "Sunlit against a dark sky, about magnitude %.1f at its highest (estimated): visible to the naked eye. ", p.peakMag)
              else if (p.tooFar) String.format(Locale.ROOT, "Sunlit, but only about magnitude %.1f (estimated, %,.0f km away): too faint to see without a telescope. ", p.peakMag, p.peakRangeKm)
              else "Not sunlit against a dark sky; not naked-eye visible. ") +
            fmtIn(p.aosJd, state.simJd()).replaceFirstChar { it.uppercase() } + ".", if (p.visible) Ink.ok else Ink.soft, 14)
        val ageD = sat?.let { p.tcaJd - it.el.epochJd } ?: 0.0
        if (ageD > 3) Body(String.format(Locale.ROOT, "The orbit data is %.0f days old at this pass, so the times may shift by seconds to minutes as new data arrives.", ageD), Ink.faint, 14)
        Body(if (state.northSet) "North set by you. Face north again and tap Set north to realign." else "North is where you faced at launch (the headset has no compass). Face true north and tap Set north to align the sky.", Ink.faint, 14)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (state.replaying) "Replaying…" else "Replay pass", active = true) { if (!state.replaying) onReplay() }
            Pill("Set north") { onSetNorth() }
            Pill("Close") { onClose() }
        }
    }
}


/** Setup card: what scene understanding found, and the one step left (north). */
@Composable
fun RoomPanel(state: AppState, onNorthWall: () -> Unit, onRescan: () -> Unit) {
    Card(560.dp) {
        Eyebrow("Your room")
        Body(state.roomStatus.replace("{place}", state.observer.name), Ink.ink, 18)
        if (state.roomSummary.isNotEmpty()) Body("PICO scene understanding: " + state.roomSummary, Ink.soft, 14)
        if (state.roomReady) {
            when {
                state.northWall -> Body("Look at the wall that faces north and hold for two seconds, or pinch it. (The headset has no compass.)", Ink.accent, 18)
                state.northFrom.isNotEmpty() -> Body("North: " + state.northFrom, Ink.ok, 16)
                else -> Body("North is the way you faced at launch. Tap below, then look at the wall that faces north.", Ink.soft, 15)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.roomReady) Pill(if (state.northWall) "Cancel" else "Set north from a wall", active = !state.northWall) { onNorthWall() }
            Pill("Scan room again") { onRescan() }
        }
    }
}

/** Caption under the ceiling: the time and what is up there. */
@Composable
fun CeilCaption(state: AppState) {
    @Suppress("UNUSED_VARIABLE") val tick = state.clockTick
    val day = state.sunEl > -6
    Column(
        modifier = Modifier.background(Color(0xCC0B1020), RoundedCornerShape(22.dp)).padding(horizontal = 22.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("The sky above " + state.observer.name + (if (state.isLive) ", now" else ""), color = Color(0xFFDCE6FF), fontSize = 20.sp)
        Text(fmtTime(state.simJd(), state.observer.tz, "EEE d MMM HH:mm:ss") + (if (state.isLive) "" else "  ×" + state.rate.roundToInt()), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
        Text(
            if (day) "Daylight: no satellite is visible to the eye now"
            else state.ceilLit.toString() + " bright enough to see by eye · " + state.ceilDim + " too faint or in Earth's shadow",
            color = Color(0xFFF2C46B), fontSize = 17.sp,
        )
        if (state.selOnCeiling.not()) Text("Look at a bright dot to name it", color = Color(0xFF9FB0D0), fontSize = 15.sp)
    }
}

/** Tag next to the selected satellite on the ceiling. Look to ask: a ring fills while you keep looking, then the agent's answer lands here. */
@Composable
fun CeilSatTag(state: AppState) {
    val sat = (state.gazeNorad ?: state.selected)?.let { state.catalog?.byNorad(it) } ?: return
    val live = state.selectedLive?.takeIf { it.norad == sat.norad }
    @Suppress("UNUSED_VARIABLE") val tick = state.clockTick
    if (live == null && sat.norad == state.gazeNorad) {
        Column(
            modifier = Modifier.background(Ink.paper, RoundedCornerShape(22.dp)).padding(horizontal = 24.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(sat.name, color = Ink.ink, fontSize = 38.sp, fontWeight = FontWeight.SemiBold)
            Text("Keep looking", color = Ink.soft, fontSize = 24.sp)
        }
        return
    }
    val asked = state.tagAskNorad == sat.norad
    val answer = state.tagAnswer?.takeIf { asked }
    val waiting = asked && state.asking
    Column(
        modifier = Modifier.width(580.dp).background(Ink.paper, RoundedCornerShape(22.dp)).padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.gazeAsk > 0f || waiting) {
                GazeRing(if (waiting) 1f else state.gazeAsk, waiting)
                Spacer(Modifier.width(14.dp))
            }
            Column {
                Text(sat.name, color = Ink.ink, fontSize = 38.sp, fontWeight = FontWeight.SemiBold)
                if (live != null) Text(String.format(Locale.ROOT, "%,.0f km up · %.1f km/s", live.altKm, live.speedKmS), color = Ink.soft, fontSize = 24.sp)
            }
        }
        val dark = state.sunEl < -6
        val vis = when {
            live == null -> ""
            !dark -> if (live.sunlit) "Sunlit, but the sky is too bright" else "In Earth's shadow: not visible"
            state.selMag.isNaN() -> if (state.selOnCeiling || !live.sunlit) "In Earth's shadow: not visible" else "Sunlit"
            !state.selVisible -> String.format(Locale.ROOT, "Sunlit, but about mag %.1f: too faint to see by eye", state.selMag)
            state.selMag > 4.5 -> String.format(Locale.ROOT, "Sunlit, about mag %.1f: faint, needs a dark sky", state.selMag)
            else -> String.format(Locale.ROOT, "Sunlit, about mag %.1f: you could see it", state.selMag)
        }
        if (vis.isNotEmpty()) Text(vis, color = if (live?.sunlit == true && dark && state.selVisible) Ink.ok else Ink.soft, fontSize = 24.sp, modifier = Modifier.padding(top = 2.dp))
        when {
            answer != null -> {
                Box(Modifier.padding(top = 12.dp).fillMaxWidth().height(1.dp).background(Ink.line))
                Text("Agent", color = Ink.accent, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 10.dp))
                Text(answer, color = Ink.ink, fontSize = 28.sp, lineHeight = 36.sp, modifier = Modifier.padding(top = 2.dp))
            }
            waiting -> Text("Asking the agent…", color = Ink.accent, fontSize = 24.sp, modifier = Modifier.padding(top = 10.dp))
            state.gazeAsk > 0f -> Text("Keep looking to ask the agent", color = Ink.soft, fontSize = 24.sp, modifier = Modifier.padding(top = 10.dp))
        }
    }
}

/** The look-to-ask dwell ring: fills as you keep looking; full and pulsing while the agent works. */
@Composable
fun GazeRing(progress: Float, busy: Boolean) {
    Canvas(Modifier.size(52.dp)) {
        val w = 6.dp.toPx()
        drawCircle(Ink.line, radius = size.minDimension / 2 - w / 2, style = Stroke(w))
        drawArc(Ink.accent, -90f, 360f * progress, false, style = Stroke(w, cap = StrokeCap.Round))
        if (busy) drawCircle(Ink.accent, radius = size.minDimension / 6)
    }
}
