package app.antlogger

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Where the training data comes from, chosen by what is plugged into the one USB port. [kind] names the recorded
 * files, so a simulated session can never be mistaken for a real one.
 */
enum class Mode(val kind: String, val title: String) {
    ROWER("row", "WaterRower"),
    ANT("ride", "ANT+"),
    SIM("sim", "Simulation");

    /** Rower and simulation also pose as a Bluetooth sensor; with the ANT+ stick the app only listens. */
    val broadcasts: Boolean get() = this != ANT

    companion object {
        fun of(rowerPluggedIn: Boolean, stickPluggedIn: Boolean) =
            if (rowerPluggedIn) ROWER else if (stickPluggedIn) ANT else SIM

        fun ofKind(kind: String) = entries.firstOrNull { it.kind == kind }
    }
}

/** [Sample.devType] of the values that do not come from an ANT+ sensor (ANT+ device types are positive). */
object Source {
    const val ROWER = -1
    const val SIM = -2
    const val BLE_HR = -3
    const val APP = -4
}

/** The newest value of every metric, for the screen. Heart rate is kept per origin, so one can be preferred. */
class LiveValues {
    private val values = ConcurrentHashMap<String, Pair<Double, Long>>()

    @Volatile var preferBleHr = true

    fun clear() = values.clear()

    /** A recording may only start with a live heart rate (ANT+ or Bluetooth): without it a session cannot be analysed. */
    fun hasHeartRate(now: Long = System.currentTimeMillis()) = get(Metrics.HEART_RATE, now) != null

    private fun key(metric: String, devType: Int) =
        if (metric == Metrics.HEART_RATE && devType == Source.BLE_HR) BLE_KEY else metric

    fun put(s: Sample) {
        values[key(s.metric, s.devType)] = s.value to s.tsMs
    }

    /** The value if it is at most [staleMs] old. */
    fun get(metric: String, now: Long = System.currentTimeMillis(), staleMs: Long = 4000): Double? {
        fun fresh(k: String) = values[k]?.takeIf { now - it.second <= staleMs }?.first
        if (metric != Metrics.HEART_RATE) return fresh(metric)
        return if (preferBleHr) fresh(BLE_KEY) ?: fresh(metric) else fresh(metric) ?: fresh(BLE_KEY)
    }

    companion object {
        private const val BLE_KEY = "heart_rate@ble"

        /** What the screen shows: filled by the running session, and by the watch also without one. */
        val shared = LiveValues()
    }
}

/**
 * Distance and strokes since [reset], built from the source's running totals. A source that starts again from zero
 * (the rower was replugged) does not take anything away.
 */
class RowTotals {
    private var lastDistance: Double? = null
    private var lastStrokes: Long? = null
    var distanceM = 0.0
        private set
    var strokes = 0L
        private set

    fun reset() {
        distanceM = 0.0
        strokes = 0
    }

    fun update(s: RowSnapshot) {
        lastDistance?.let { distanceM += (s.distanceM - it).coerceAtLeast(0.0) }
        lastStrokes?.let { strokes += (s.strokeCount - it).coerceAtLeast(0) }
        skip(s)
    }

    /** Takes note of the source's totals without counting what was added since the last call (a paused recording). */
    fun skip(s: RowSnapshot) {
        lastDistance = s.distanceM
        lastStrokes = s.strokeCount
    }
}

/** The power the monitor's cube law gives for a speed. */
fun rowingPowerW(speedMps: Double, fillLitres: Double): Int =
    if (speedMps > 0) (S4.WATT_CONST * speedMps.pow(3) * S4.fillFactor(fillLitres)).roundToInt() else 0

/** The measured rowing values as recorded samples (and shown on screen). Cadence is the stroke rate. */
fun rowingSamples(tsMs: Long, source: Int, real: RowSnapshot, totals: RowTotals): List<Sample> {
    fun s(metric: String, v: Double) = Sample(tsMs, source, 0, metric, v)
    return listOf(
        s(Metrics.POWER, real.powerW.toDouble()),
        s(Metrics.CADENCE, real.strokeRateSpm),
        s(Metrics.SPEED_KMH, real.speedMps * 3.6),
        s(Metrics.DISTANCE_M, totals.distanceM),
        s(Metrics.STROKES, totals.strokes.toDouble()),
    )
}

/**
 * The bike profile: what is BROADCAST while rowing, so that a bike app can be ridden on a rowing machine. The speed
 * factor stands for a faster boat: the measured power is multiplied by its cube. The cadence is the stroke rate times
 * the cadence factor. None of this is ever recorded.
 */
class BikePose {
    class Values(val powerW: Int, val cadence: Double, val crankRevs: Long, val crankTicks: Int)

    private var crank = RevCounter()
    private var clockMs = 0.0

    fun advance(real: RowSnapshot, speedFactor: Double, cadenceFactor: Double, dtMs: Double): Values {
        val cadence = real.strokeRateSpm * cadenceFactor
        clockMs += dtMs
        crank.advance(cadence / 60.0, clockMs, dtMs)
        val power = (real.powerW * speedFactor.pow(3)).roundToInt()
        return Values(power, cadence, crank.count, crank.eventTicks)
    }
}
