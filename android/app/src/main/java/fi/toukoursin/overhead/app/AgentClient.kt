package fi.toukoursin.overhead.app

import fi.toukoursin.overhead.orbit.Observer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

const val BACKEND = "https://hk-pico-space-program.fly.dev"

sealed class AgentAction {
    class Select(val norad: Int) : AgentAction()
    class Highlight(val norads: List<Int>, val label: String) : AgentAction()
    class Groups(val groups: List<String>) : AgentAction()
    class SetTime(val iso: String?, val rate: Float) : AgentAction()
    class SetObserver(val name: String, val lat: Double, val lon: Double, val tz: String) : AgentAction()
    class ShowPass(val norad: Int, val aos: String, val tca: String, val los: String, val maxEl: Double, val el: org.json.JSONObject? = null) : AgentAction()
}

class AgentReply(val answer: String, val model: String, val steps: List<ToolStep>, val actions: List<AgentAction>)

/** Talks to the Overhead backend, which runs the tool-using agent (the LLM key never ships in the APK). */
object AgentClient {
    /** Wakes the backend (it sleeps when idle) a moment before a question is likely, so the answer comes sooner. */
    fun warm() {
        Thread {
            runCatching {
                (URL("$BACKEND/api/health").openConnection() as HttpURLConnection).apply { connectTimeout = 10_000; readTimeout = 15_000 }.run { inputStream.use { it.readBytes() }; disconnect() }
            }
        }.start()
    }

    /** While the app runs, ping the agent backend every 4 minutes so it never cold-starts (about 10 s) under a question. */
    fun keepWarm() { Thread { while (true) { warm(); Thread.sleep(240_000) } }.apply { isDaemon = true }.start() }

    suspend fun ask(question: String, obs: Observer, simMs: Long, selected: Int?, history: List<Pair<String, String>>): AgentReply =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("question", question)
                .put("observer", JSONObject().put("name", obs.name).put("lat", obs.latDeg).put("lon", obs.lonDeg).put("tz", obs.tz))
                .put("sim_time", Instant.ofEpochMilli(simMs).toString())
                .put("selected", selected ?: JSONObject.NULL)
                .put("history", JSONArray(history.takeLast(3).map { JSONObject().put("q", it.first).put("a", it.second) }))
            val conn = (URL("$BACKEND/api/ask").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 15_000; readTimeout = 90_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Client", "overhead-android/1")
            }
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw RuntimeException("Agent HTTP " + code + " " + text.take(200))
            parse(JSONObject(text))
        }

    fun parse(j: JSONObject): AgentReply {
        val steps = ArrayList<ToolStep>()
        j.optJSONArray("steps")?.let { a ->
            for (i in 0 until a.length()) {
                val s = a.getJSONObject(i)
                steps.add(ToolStep(s.optString("tool"), s.optString("args"), s.optString("summary"), s.optLong("ms")))
            }
        }
        val actions = ArrayList<AgentAction>()
        j.optJSONArray("actions")?.let { a ->
            for (i in 0 until a.length()) {
                val x = a.getJSONObject(i)
                when (x.optString("type")) {
                    "select" -> actions.add(AgentAction.Select(x.getInt("norad")))
                    "highlight" -> {
                        val ns = x.getJSONArray("norads")
                        actions.add(AgentAction.Highlight((0 until ns.length()).map { ns.getInt(it) }, x.optString("label")))
                    }
                    "groups" -> {
                        val gs = x.getJSONArray("groups")
                        actions.add(AgentAction.Groups((0 until gs.length()).map { gs.getString(it) }))
                    }
                    "set_time" -> actions.add(AgentAction.SetTime(x.optString("iso").ifEmpty { null }, x.optDouble("rate", 1.0).toFloat()))
                    "set_observer" -> actions.add(AgentAction.SetObserver(x.getString("name"), x.getDouble("lat"), x.getDouble("lon"), x.optString("tz", "UTC")))
                    "show_pass" -> actions.add(AgentAction.ShowPass(x.getInt("norad"), x.getString("aos"), x.getString("tca"), x.getString("los"), x.optDouble("max_el"), x.optJSONObject("elements")))
                }
            }
        }
        return AgentReply(j.optString("answer"), j.optString("model"), steps, actions)
    }

    /** CelesTrak's active catalogue fetched by the headset itself. CelesTrak serves each address one full download per
     *  2-hour update, so a copy is kept on the device and reused for 2 hours. Used when the backend only has its snapshot. */
    suspend fun fetchCelestrakDirect(cacheDir: java.io.File): Pair<String, Long>? = withContext(Dispatchers.IO) {
        val f = java.io.File(cacheDir, "celestrak_active.csv")
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < 2 * 3600_000L && f.length() > 100_000) return@withContext f.readText() to f.lastModified()
        // CelesTrak refuses (403) a repeat download within its 2-hour update cycle and blocks IPs that keep asking:
        // after any refusal, don't ask again from this headset for 2 hours.
        val refused = java.io.File(cacheDir, "celestrak_refused")
        if (refused.exists() && System.currentTimeMillis() - refused.lastModified() < 2 * 3600_000L)
            return@withContext if (f.exists() && f.length() > 100_000) f.readText() to f.lastModified() else null
        runCatching {
            val conn = (URL("https://celestrak.org/NORAD/elements/gp.php?GROUP=active&FORMAT=csv").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 60_000
            }
            android.util.Log.i("Overhead", "celestrak direct: HTTP " + conn.responseCode)
            if (conn.responseCode != 200) runCatching { refused.writeText(conn.responseCode.toString()) }
            if (conn.responseCode == 200) {
                val t = conn.inputStream.bufferedReader().readText()
                if (t.length > 100_000) { runCatching { f.writeText(t) }; t to System.currentTimeMillis() } else null
            } else null
        }.getOrNull() ?: if (f.exists() && f.length() > 100_000) f.readText() to f.lastModified() else null
    }

    /** Fresh catalogue CSV from the backend (it caches CelesTrak and respects its update cadence). */
    suspend fun fetchCatalogCsv(): String? = withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL("$BACKEND/api/gp.csv").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 30_000
            }
            if (conn.responseCode == 200) conn.inputStream.bufferedReader().readText() else null
        }.getOrNull()
    }
}
