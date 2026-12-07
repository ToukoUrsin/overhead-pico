package fi.toukoursin.overhead.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/**
 * The three sounds of look to ask, synthesised in code (no audio files):
 * rise = a soft tone that climbs while you keep looking at a satellite, chime = the question goes to the agent,
 * land = the answer arrives on the satellite. The same formulas are in eval/sfx.py (used to check them).
 */
object Sfx {
    private const val SR = 44100
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var riseTrack: AudioTrack? = null

    /** Rising tone: 330 Hz to 660 Hz (exponential glide) over [ms], swelling in. */
    fun risePcm(ms: Int): ShortArray {
        val n = SR * ms / 1000
        val f0 = 330.0; val f1 = 660.0
        var ph = 0.0
        return ShortArray(n) { i ->
            val t = i.toDouble() / n
            val f = f0 * exp(ln(f1 / f0) * t)
            ph += 2 * PI * f / SR
            val env = (0.08 + 0.30 * t) * minOf(1.0, i / (0.03 * SR)) * minOf(1.0, (n - i) / (0.02 * SR))
            ((sin(ph) + 0.25 * sin(2 * ph)) * env * 32767 * 0.8).toInt().coerceIn(-32767, 32767).toShort()
        }
    }

    /** Bell notes: (start s, Hz) pairs, each decaying over about [decay] s. */
    fun bellPcm(notes: List<Pair<Double, Double>>, decay: Double, gain: Double): ShortArray {
        val len = ((notes.maxOf { it.first } + decay * 3) * SR).toInt()
        val out = DoubleArray(len)
        for ((st, f) in notes) {
            val s0 = (st * SR).toInt()
            for (i in 0 until len - s0) {
                val t = i.toDouble() / SR
                val env = exp(-t / decay) * minOf(1.0, i / (0.004 * SR))
                out[s0 + i] += (sin(2 * PI * f * t) + 0.35 * sin(2 * PI * 2.76 * f * t) * exp(-t / (decay * 0.3))) * env * gain
            }
        }
        return ShortArray(len) { (out[it] * 32767).toInt().coerceIn(-32767, 32767).toShort() }
    }

    private val chimePcm by lazy { bellPcm(listOf(0.0 to 880.0, 0.09 to 1318.5), 0.35, 0.28) }
    private val landPcm by lazy { bellPcm(listOf(0.0 to 659.3, 0.11 to 987.8, 0.22 to 1318.5), 0.5, 0.22) }

    private fun play(pcm: ShortArray): AudioTrack? = runCatching {
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SR).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
        t.write(pcm, 0, pcm.size)
        t.play()
        main.postDelayed({ runCatching { t.release() } }, pcm.size * 1000L / SR + 300)
        t
    }.onFailure { Log.w("Overhead", "sound", it) }.getOrNull()

    /** Starts the rising tone (stopped by [stopRise] if the user looks away first). */
    fun rise(ms: Int) { stopRise(); riseTrack = play(risePcm(ms)); Log.i("Overhead", "sfx rise " + System.currentTimeMillis()) }
    fun stopRise() { riseTrack?.let { runCatching { it.pause(); it.flush() } }; riseTrack = null }
    fun chime() { riseTrack = null; play(chimePcm); Log.i("Overhead", "sfx chime " + System.currentTimeMillis()) }
    fun land() { play(landPcm); Log.i("Overhead", "sfx land " + System.currentTimeMillis()) }
}
