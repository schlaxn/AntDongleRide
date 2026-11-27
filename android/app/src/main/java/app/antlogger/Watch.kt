package app.antlogger

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * The chosen Bluetooth heart rate sensor. It is connected while the app is on screen, so the heart rate shows as soon
 * as a watch is chosen, and for as long as a session runs, so it is recorded with the screen off. Main thread only.
 */
object Watch {
    private var client: HeartRateClient? = null
    private var onScreen = false
    private var sessionSink: ((List<Sample>) -> Unit)? = null

    val status: String
        get() = client?.status
            ?: if (Controls.hrAddress.isEmpty()) "HR watch: none chosen" else "HR watch: off"

    fun screen(context: Context, visible: Boolean) {
        onScreen = visible
        update(context)
    }

    /** A running session takes the readings (shows and records them); null when it ends. */
    fun session(context: Context, sink: ((List<Sample>) -> Unit)?) {
        sessionSink = sink
        update(context)
    }

    /** After another watch was chosen. */
    fun restart(context: Context) {
        client?.stop()
        client = null
        update(context)
    }

    private fun update(context: Context) {
        val wanted = (onScreen || sessionSink != null) && Controls.hrAddress.isNotEmpty()
        if (!wanted) {
            client?.stop()
            client = null
            return
        }
        if (client != null) return
        val app = context.applicationContext
        client = HeartRateClient(app, Controls.hrAddress, Controls.hrName, Handler(Looper.getMainLooper())) { r ->
            val samples = heartSamples(System.currentTimeMillis(), r)
            sessionSink?.invoke(samples) ?: samples.forEach { LiveValues.shared.put(it) }
        }.also { it.start() }
    }

    private fun heartSamples(now: Long, r: HeartRateReading): List<Sample> =
        listOf(Sample(now, Source.BLE_HR, 0, Metrics.HEART_RATE, r.bpm.toDouble())) +
            r.rrMs.map { Sample(now, Source.BLE_HR, 0, Metrics.RR_MS, it) }
}
