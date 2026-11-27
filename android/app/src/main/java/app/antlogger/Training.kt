package app.antlogger

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.Handler
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedDeque

/**
 * One connected session in one [Mode]: the data source (WaterRower, ANT+ stick or simulation), the Bluetooth heart
 * rate sensor, the Bluetooth broadcast and the recording. The mode is fixed for the whole session: a source that goes
 * away leaves a gap, it is never replaced by another one. Created and used on the main thread; ANT+ samples arrive on
 * the stick's reader thread.
 */
class Training(private val ctx: Context, val mode: Mode, private val main: Handler) {
    val live = LiveValues.shared

    /** The ANT+ stick session, in [Mode.ANT] only. */
    var ant: AntSession? = null
        private set
    var broadcaster: Broadcaster? = null
        private set
    private var rower: RowerLink? = null
    private val decoder = S4Decoder()
    private val manual = ManualRower()
    private val totals = RowTotals()

    @Volatile private var log: RideLog? = null
    @Volatile var recordStartMs = 0L
        private set
    val recording: Boolean get() = log != null

    /** Raw ANT+ messages for the screen. */
    val antLines = ConcurrentLinkedDeque<String>()

    private var tick = 0
    private var running = false

    val sourceStatus: String
        get() = when (mode) {
            Mode.ROWER -> rower?.status ?: ""
            Mode.ANT -> ant?.let { "ANT+ stick: ${it.pageCounts.size} page types heard" } ?: "ANT+ stick: not open"
            Mode.SIM -> if (Controls.paused) "Simulation: paused" else "Simulation: values from the sliders"
        }

    /** Opens the source; throws when the ANT+ stick cannot be opened. */
    fun start() {
        running = true
        live.clear() // nothing left over from an earlier session; the heart rate is back within a second
        live.preferBleHr = Controls.preferBleHr
        when (mode) {
            Mode.ROWER -> rower = RowerLink(ctx, decoder, rawRowerFile()).also { it.start() }
            Mode.ANT -> startAnt()
            Mode.SIM -> {}
        }
        if (mode.broadcasts) broadcaster = Broadcaster(ctx, Controls.bike, main).also { it.start() }
        Watch.session(ctx, ::accept)
        main.post(ticker)
    }

    /** Every line the monitor sends is kept, so the power calculation can be checked and tuned afterwards. */
    private fun rawRowerFile(): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(ctx.getExternalFilesDir(null), "s4_$stamp.csv")
    }

    private fun startAnt() {
        val usbManager = ctx.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = UsbAnt.find(usbManager) ?: error("No ANT+ stick found")
        val usb = UsbAnt.open(usbManager, device)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val raw = File(ctx.getExternalFilesDir(null), "capture_$stamp.csv")
        ant = AntSession(usb, raw, ::accept) { line ->
            antLines.addLast(line)
            while (antLines.size > 120) antLines.pollFirst()
        }.also {
            it.wheelM = Controls.wheelMm / 1000.0
            it.start()
        }
    }

    /** Every value of every source passes here: to the screen and, while recording, into the file. */
    private fun accept(samples: List<Sample>) {
        for (s in samples) live.put(s)
        log?.add(samples)
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            val now = System.currentTimeMillis()
            if (mode != Mode.ANT) rowing(now)
            if (tick % 4 == 0) log?.let {
                it.add(listOf(Sample(now, Source.APP, 0, Metrics.TIMER, (now - recordStartMs) / 1000.0)))
                it.flush()
            }
            tick++
            main.postDelayed(this, TICK_MS)
        }
    }

    /** One tick of the rower or the simulation: measure, record what was measured, broadcast. */
    private fun rowing(now: Long) {
        val real = if (mode == Mode.ROWER) {
            decoder.fillLitres = Controls.fillLitres
            val m = decoder.snapshot(System.nanoTime() / 1e9)
            if (rower?.streaming != true) {
                // no data from the monitor: nothing is recorded (a gap), and the broadcast shows standing still
                broadcaster?.send(m.copy(speedMps = 0.0, strokeRateSpm = 0.0, powerW = 0), 1.0, Controls.cadenceFactor,
                    TICK_MS.toDouble())
                return
            }
            m // smoothed speed; power over the last stroke, with the tank's inertia
        } else {
            val t = if (Controls.paused) Targets(0.0, 0.0) else Targets(500.0 / Controls.paceS, Controls.strokeRate)
            manual.advance(t, TICK_MS.toDouble(), Controls.fillLitres)
            manual.snapshot()
        }
        totals.update(real)
        if (tick % 4 == 0) {
            accept(rowingSamples(now, if (mode == Mode.ROWER) Source.ROWER else Source.SIM, real, totals))
        }
        broadcaster?.send(real, Controls.speedFactor, Controls.cadenceFactor, TICK_MS.toDouble())
    }

    /** Starts a recording; refused without a live heart rate. */
    fun startRecording() {
        if (recording || !live.hasHeartRate()) return
        val dir = ctx.getExternalFilesDir(null) ?: return
        val now = System.currentTimeMillis()
        totals.reset()
        ant?.markRideStart()
        recordStartMs = now
        log = RideLog.start(dir, mode, now)
    }

    /** Ends the recording and returns its file, ready for export; null when nothing was recording. */
    fun stopRecording(): File? {
        val l = log ?: return null
        log = null
        ant?.markRideStop()
        return l.close()
    }

    /** Closes everything. The caller exports the recording with [stopRecording] first. */
    fun stop() {
        running = false
        main.removeCallbacks(ticker)
        Watch.session(ctx, null)
        broadcaster?.stop()
        broadcaster = null
        rower?.stop()
        rower = null
        ant?.stop()
        ant = null
    }

    companion object {
        const val TICK_MS = 250L
    }
}
