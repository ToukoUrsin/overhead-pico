package fi.toukoursin.overhead.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fi.toukoursin.overhead.orbit.Astro
import fi.toukoursin.overhead.orbit.Catalog
import fi.toukoursin.overhead.orbit.Observer
import fi.toukoursin.overhead.orbit.Pass
import fi.toukoursin.overhead.orbit.SatGroup

class ToolStep(val tool: String, val args: String, val summary: String, val ms: Long)

class LiveSat(val norad: Int, val latDeg: Double, val lonDeg: Double, val altKm: Double, val speedKmS: Double, val sunlit: Boolean)

/** Everything the panels show. Mutated on the main thread. */
class AppState {
    var catalog by mutableStateOf<Catalog?>(null)
    var catalogStatus by mutableStateOf("Loading the satellite catalogue")
    var observer by mutableStateOf(Observer("Helsinki", 60.1699, 24.9384, 0.02, "Europe/Helsinki"))

    // Simulated clock: sim = anchorSim + (real - anchorReal) * rate
    private var anchorSim by mutableLongStateOf(System.currentTimeMillis())
    private var anchorReal by mutableLongStateOf(System.currentTimeMillis())
    var rate by mutableFloatStateOf(1f)
        private set
    /** The ceiling has opened onto the sky (after the first look up). */
    var skyOpen by mutableStateOf(false)
    /** Set only by the adb CLEAN test hook: hides the console panels for a clean camera view. */
    var consoleHidden by mutableStateOf(false)
    var clockTick by mutableLongStateOf(0L)

    fun simMillis(now: Long = System.currentTimeMillis()): Long = anchorSim + ((now - anchorReal) * rate).toLong()
    fun simJd(): Double = Astro.jdFromMillis(simMillis())
    fun setSim(ms: Long, newRate: Float = rate) { anchorReal = System.currentTimeMillis(); anchorSim = ms; rate = newRate }
    fun shift(minutes: Double) = setSim(simMillis() + (minutes * 60_000).toLong())
    fun changeRate(r: Float) = setSim(simMillis(), r)
    fun resetClock() = setSim(System.currentTimeMillis(), 1f)
    val isLive: Boolean get() = rate == 1f && kotlin.math.abs(simMillis() - System.currentTimeMillis()) < 5_000

    var selected by mutableStateOf<Int?>(25544)
    var selectedLive by mutableStateOf<LiveSat?>(null)
    var selectedPasses by mutableStateOf<List<Pass>>(emptyList())
    var highlight by mutableStateOf<List<Int>>(emptyList())
    var highlightLabel by mutableStateOf("")
    var groups by mutableStateOf(SatGroup.entries.toSet())

    /** The pass drawn across the room. */
    var skyPass by mutableStateOf<Pass?>(null)
    var replaying by mutableStateOf(false)
    /** The drawn pass belongs to the latest answer (shows the "turn to find it" hint). */
    var passFromAnswer by mutableStateOf(false)
    /** The user aligned the sky dome's north with "Set north". */
    var northSet by mutableStateOf(false)

    var question by mutableStateOf("")
    var asking by mutableStateOf(false)
    var answer by mutableStateOf("")
    var steps by mutableStateOf<List<ToolStep>>(emptyList())
    var agentModel by mutableStateOf("")
    var agentError by mutableStateOf<String?>(null)
    var crossCheck by mutableStateOf<String?>(null)
    /** Where the drawn pass is relative to the way the user faced the globe: "left", "right", "ahead", "behind". */
    var guide by mutableStateOf<String?>(null)
    /** The "Checked" panel shows the full test results only when asked. */
    var showTests by mutableStateOf(false)

    var propagateMs by mutableDoubleStateOf(0.0)
    var drawnCount by mutableIntStateOf(0)
    var placement by mutableStateOf("Placed in front of you")
    /** Set by the "On my table" button: asks for spatial data and starts plane detection. */
    var wantTable by mutableStateOf(false)

    /** Room scan (PICO plane detection): runs at launch; bump to scan again. */
    var roomScan by mutableIntStateOf(1)
    var roomStatus by mutableStateOf("Looking at your room…")
    var roomSummary by mutableStateOf("")
    /** The sky is drawn on a detected ceiling. */
    var roomReady by mutableStateOf(false)
    var onTable by mutableStateOf(false)
    /** Waiting for the user to tap the wall that faces north. */
    var northWall by mutableStateOf(false)
    var northFrom by mutableStateOf("")
    var ceilLit by mutableIntStateOf(0)
    var ceilDim by mutableIntStateOf(0)
    var ceilStars by mutableIntStateOf(0)
    var sunEl by mutableDoubleStateOf(0.0)
    var selOnCeiling by mutableStateOf(false)
    /** The ceiling tag of the selected satellite sits on the pass's "Highest" tag, which then steps aside. */
    var tcaCovered by mutableStateOf(false)
    var gazeNorad by mutableStateOf<Int?>(null)
    var gazeWall by mutableStateOf(0f)
    /** Progress (0-1) of a gaze hold on the selected ceiling satellite; at 1 the agent is asked about it. */
    var gazeAsk by mutableStateOf(0f)
    /** The satellite a look-to-ask (or a pinch on the ceiling) asked about; its answer is shown on its ceiling tag. */
    var tagAskNorad by mutableStateOf<Int?>(null)
    var tagAnswer by mutableStateOf<String?>(null)
    /** The selected satellite is sunlit, the sky is dark and it is close enough to see by eye. */
    var selVisible by mutableStateOf(false)
    /** Estimated apparent magnitude of the selected satellite now (NaN when not sunlit). */
    var selMag by mutableDoubleStateOf(Double.NaN)
}
