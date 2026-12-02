package dk.julelys.app

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.random.Random

/** Effects the controller doesn't have: the phone drives the brightness live. */
enum class Fx(val label: String) {
    Music("Music sync"),
    Candle("Candle flicker"),
    Breathing("Slow breathing"),
    Heartbeat("Heartbeat"),
    Strobe("Strobe"),
}

class LiveEffects(private val lights: Lights, private val scope: CoroutineScope) {
    private val _active = MutableStateFlow<Fx?>(null)
    val active: StateFlow<Fx?> = _active.asStateFlow()

    /** 0..1, how bright the lights are being driven right now (for the on-screen meter). */
    private val _meter = MutableStateFlow(0f)
    val meter: StateFlow<Float> = _meter.asStateFlow()

    @Volatile var speed = 1f
    @Volatile var sensitivity = 1f

    private var job: Job? = null

    fun start(fx: Fx) {
        job?.cancel()
        if (_active.value == null) lights.beginLive()
        _active.value = fx
        job = scope.launch {
            try {
                if (fx == Fx.Music) music() else pattern(fx)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lights.notify("The effect stopped: ${e.message ?: "unknown error"}")
                stop()
            }
        }
    }

    fun stop() {
        if (_active.value == null) return
        job?.cancel()
        job = null
        _active.value = null
        _meter.value = 0f
        lights.endLive()
    }

    private fun output(level: Double) {
        val l = level.coerceIn(Proto.MIN_BRIGHTNESS.toDouble(), Proto.MAX_BRIGHTNESS.toDouble())
        lights.live(l.roundToInt())
        _meter.value = ((l - Proto.MIN_BRIGHTNESS) / (Proto.MAX_BRIGHTNESS - Proto.MIN_BRIGHTNESS)).toFloat()
    }

    private suspend fun pattern(fx: Fx) {
        val rnd = Random(System.nanoTime())
        var t = 0.0
        var candle = 80.0
        while (true) {
            val level = when (fx) {
                Fx.Candle -> {
                    candle += (rnd.nextDouble() - 0.5) * 30.0 * speed
                    if (rnd.nextDouble() < 0.04 * speed) candle -= 35.0
                    candle += (85.0 - candle) * 0.08
                    candle = candle.coerceIn(35.0, 99.0)
                    candle
                }
                Fx.Breathing -> 10.0 + 89.0 * (0.5 - 0.5 * cos(t * 2.0 * PI / 6.0))
                Fx.Heartbeat -> {
                    val p = t % 1.2
                    when {
                        p < 0.12 -> 99.0
                        p < 0.25 -> 30.0
                        p < 0.37 -> 85.0
                        else -> max(10.0, 85.0 - (p - 0.37) * 150.0)
                    }
                }
                Fx.Strobe -> if ((t * 6.0).toInt() % 2 == 0) 99.0 else 10.0
                Fx.Music -> 10.0
            }
            output(level)
            delay(40)
            t += 0.04 * speed
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun music() = withContext(Dispatchers.Default) {
        val rate = 22050
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            MediaRecorder.AudioSource.MIC, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            max(minBuf, 8192),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("the microphone isn't available")
        }
        val buf = ShortArray(512) // about 23 ms of sound
        var average = 0.0
        var peak = 300.0
        var envelope = 0.0
        rec.startRecording()
        try {
            while (isActive) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) continue
                var sum = 0.0
                for (i in 0 until n) {
                    val v = buf[i].toDouble()
                    sum += v * v
                }
                val rms = sqrt(sum / n)
                // Follow the beat: how far the sound jumps above its recent average.
                average = average * 0.95 + rms * 0.05
                val punch = max(0.0, rms - average * 0.85)
                peak = max(max(peak * 0.997, punch), 150.0)
                val x = (punch / peak * sensitivity).coerceIn(0.0, 1.0)
                envelope = max(x, envelope * 0.82) // jump up fast, fade out smoothly
                output(10.0 + 89.0 * min(1.0, envelope))
            }
        } finally {
            rec.stop()
            rec.release()
        }
    }
}
