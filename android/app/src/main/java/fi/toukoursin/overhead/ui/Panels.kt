package fi.toukoursin.overhead.ui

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

fun fmtTime(jd: Double, tz: String, pattern: String = "EEE HH:mm"): String {
    val zone = runCatching { ZoneId.of(tz) }.getOrDefault(ZoneId.of("UTC"))
    return DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH).withZone(zone).format(Instant.ofEpochMilli(Astro.millisFromJd(jd)))
}

fun fmtIn(jdTarget: Double, jdNow: Double): String {
    val min = ((jdTarget - jdNow) * 1440).roundToInt()
    return when {
        min < 0 -> "now"
        min < 60 -> "in " + min + " min"
        else -> "in " + (min / 60) + " h " + (min % 60) + " min"
    }
}

val QUICK = listOf(
    "When can I see the ISS from here?",
    "What is overhead right now?",
    "Show me every GPS satellite",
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
            Body("Tap a question below or type your own. Drag the Earth to spin it; tap a highlighted satellite to select it.", Ink.soft, 16)
        TextField(
            value = state.question,
            onValueChange = { state.question = it },
            placeholder = { Text("Ask about the sky above you") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Question" },
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Pill(if (state.asking) "Thinking…" else "Ask", active = true) { if (!state.asking && state.question.isNotBlank()) onAsk(state.question) }
            if (state.agentModel.isNotEmpty()) Text("agent: " + state.agentModel, color = Ink.faint, fontSize = 12.sp)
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
                Body("The pass is drawn on the sky around you: it peaks in the " + Astro.compass(p.tcaAzDeg) + ", " + p.maxElDeg.roundToInt() + "° up. Turn to find it.", Ink.accent, 16)
            }
        }
    }
}

@Composable
fun TracePanel(state: AppState) {
    Card(540.dp) {
        Eyebrow("What the agent did")
        if (state.steps.isEmpty()) Body("Tool calls appear here: catalogue search, SGP4 states, pass prediction. Each one moves the globe.", Ink.soft, 16)
        for (s in state.steps.takeLast(7)) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(s.tool, color = Ink.accent, fontSize = 16.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(150.dp))
                Column(Modifier.weight(1f)) {
                    Text(s.args.take(70), color = Ink.soft, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
                    Text(s.summary.take(110), color = Ink.ink, fontSize = 16.sp)
                }
                Text(s.ms.toString() + " ms", color = Ink.faint, fontSize = 14.sp)
            }
        }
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
        val live = state.selectedLive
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
        if (state.selectedPasses.isEmpty()) Body("No pass peaking above 10° in the next 2 days.", Ink.soft, 16)
        for (p in state.selectedPasses.take(4)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth().clickable { onShowPass(p) }.semantics { contentDescription = "Show pass " + fmtTime(p.aosJd, state.observer.tz) }.padding(vertical = 4.dp)) {
                Text(fmtTime(p.aosJd, state.observer.tz), color = Ink.ink, fontSize = 18.sp, modifier = Modifier.width(120.dp))
                Text(p.maxElDeg.roundToInt().toString() + "° max · " + Astro.compass(p.aosAzDeg) + "→" + Astro.compass(p.losAzDeg), color = Ink.soft, fontSize = 16.sp, modifier = Modifier.weight(1f))
                Text(if (p.visible) "visible" else fmtIn(p.aosJd, now), color = if (p.visible) Ink.ok else Ink.faint, fontSize = 15.sp)
            }
        }
        if (state.selectedPasses.isNotEmpty() && state.selectedPasses.take(4).none { it.visible })
            Body("None of these is visible to the eye (daylight or Earth's shadow). Ask when you can see it.", Ink.faint, 14)
    }
}

class VerifiedNumbers(val sgp4MaxErrKm: Double, val sgp4Points: Int, val sgp4Sats: Int, val passMedianErrS: Double?, val passQuestions: Int, val baselineAnswered: Int, val baselineAsked: Int, val passFinderMedianS: Double? = null, val passFinderMatched: Int = 0)

@Composable
fun VerifiedPanel(state: AppState, nums: VerifiedNumbers?) {
    Card(480.dp) {
        Eyebrow("Verified")
        nums?.let {
            Body(String.format(Locale.ROOT, "On-device SGP4 (Kotlin) matches the reference propagator to %.0f µm over %,d test points.", it.sgp4MaxErrKm * 1e9, it.sgp4Points), Ink.ink, 16)
            if (it.passFinderMedianS != null)
                Body(String.format(Locale.ROOT, "Pass finder on this device: rise times a median %.2f s from Skyfield over %,d passes.", it.passFinderMedianS, it.passFinderMatched), Ink.ink, 16)
            if (it.passMedianErrS != null)
                Body(String.format(Locale.ROOT, "Agent pass times: median %.2f s from Skyfield over %d test questions. Without tools the same model gave a time in %d of %d tries.", it.passMedianErrS, it.passQuestions, it.baselineAnswered, it.baselineAsked), Ink.ink, 16)
        }
        val cat = state.catalog
        if (cat != null) {
            Body(String.format(Locale.ROOT, "%,d objects from CelesTrak GP · median element age %.0f h", cat.sats.size, cat.medianAgeHours(state.simJd())), Ink.soft, 15)
            Body(String.format(Locale.ROOT, "%,d satellites propagated in %.0f ms on this device", state.drawnCount, state.propagateMs), Ink.soft, 15)
        } else Body(state.catalogStatus, Ink.soft, 15)
        state.crossCheck?.let { Body(it, Ink.ok, 15) }
        Body("Globe to scale up to low orbit; higher orbits are drawn closer in.", Ink.faint, 14)
        Body(state.placement, Ink.faint, 14)
    }
}

@Composable
fun TimePanel(state: AppState) {
    Row(
        modifier = Modifier.background(Ink.paper, RoundedCornerShape(999.dp)).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Pill("−1 h") { state.shift(-60.0) }
        Pill("Now", active = state.isLive) { state.resetClock() }
        Pill("+1 h") { state.shift(60.0) }
        Pill("×60", active = state.rate == 60f) { state.changeRate(if (state.rate == 60f) 1f else 60f) }
        Pill("×600", active = state.rate == 600f) { state.changeRate(if (state.rate == 600f) 1f else 600f) }
        Pill("On my table", active = state.wantTable) { state.wantTable = true }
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
        Body((if (p.visible) "Sunlit against a dark sky: visible to the naked eye. " else "Not sunlit against a dark sky; not naked-eye visible. ") +
            fmtIn(p.aosJd, state.simJd()).replaceFirstChar { it.uppercase() } + ".", if (p.visible) Ink.ok else Ink.soft, 14)
        Body(if (state.northSet) "North set by you. Face north again and tap Set north to realign." else "North is where you faced at launch (the headset has no compass). Face true north and tap Set north to align the sky.", Ink.faint, 14)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (state.replaying) "Replaying…" else "Replay pass", active = true) { if (!state.replaying) onReplay() }
            Pill("Set north") { onSetNorth() }
            Pill("Close") { onClose() }
        }
    }
}
