package app.antlogger

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * WaterRower S4 monitor: line parsing and decoding. Port of rower/protocol.py and rower/profiles.py; the
 * interface is described in ROWER_INTERFACE.md (repo root). 115200 baud 8N1, ASCII lines ending in \r\n.
 */
object S4 {
    /** The ONLY thing the app ever sends to the monitor: the handshake after which it starts streaming. */
    val HANDSHAKE: ByteArray = "USB\r\n".toByteArray(Charsets.US_ASCII)

    fun requireHandshakeOnly(data: ByteArray) {
        require(data.contentEquals(HANDSHAKE)) { "only the USB handshake may be sent to the rower monitor" }
    }

    const val TICKS_PER_M = 91.8       // ring-segment ticks per metre (four rest-to-rest runs)
    const val SPEED_WINDOW_S = 15.0    // speed = ticks counted over the last 15 s (less while the session is younger)
    const val WATT_CONST = 1.78        // W per (m/s)^3 at 17 L
    const val FILL_SLOPE_PER_L = 0.054 // displayed-power factor per litre of fill setting, relative to 17 L
    const val STROKE_TIMEOUT_S = 5.0   // no stroke for this long: stroke rate and power read zero
    const val PERIOD_S = 0.025         // one tick message per 25 ms in which at least one tick was counted
    const val INERTIA_D_M = 12.2       // inertia of the tank as a length, from coast-downs (ROWER_HANDOVER.md)
    const val POWER_STROKES = 1        // power is taken over this many of the latest stroke durations
    const val DEFAULT_STROKE_S = 2.0   // power window until the first stroke interval is known
    const val POWER_TAU_S = 4.0        // calming the power ([PowerCalm]): time constant of the slow average
    const val POWER_BAND = 0.10        // a change of more than 10 % that lasts ...
    const val POWER_CONFIRM_S = 4.0    // ... longer than a stroke or two is taken over at once
    const val POWER_BIG = 0.25         // a change of more than 25 % is taken over ...
    const val POWER_BIG_CONFIRM_S = 1.0   // ... after this long
    const val POWER_SETTLE_S = 3.0     // after a big change the reading follows directly this long, until it has arrived

    fun fillFactor(litres: Double): Double = max(0.5, 1.0 + FILL_SLOPE_PER_L * (litres - 17.0))
}

sealed interface S4Line {
    data class Pulse(val ticks: Int) : S4Line   // "P0A" = 10 ticks in the last 25 ms
    data object StrokeStart : S4Line            // "SS"
    data object StrokeEnd : S4Line              // "SE"
    data object Ping : S4Line                   // "PING", once a second
    data object Other : S4Line                  // anything else ("AKR" at startup)
}

private val PULSE_RE = Regex("^P([0-9A-Fa-f]{2})$")

fun parseS4Line(line: String): S4Line {
    val l = line.trim()
    return when (l) {
        "SS" -> S4Line.StrokeStart
        "SE" -> S4Line.StrokeEnd
        "PING" -> S4Line.Ping
        else -> PULSE_RE.matchEntire(l)?.let { S4Line.Pulse(it.groupValues[1].toInt(16)) } ?: S4Line.Other
    }
}

/** Splits a byte stream into lines (terminated by \n, a preceding \r is dropped). */
class LineSplitter {
    private val buf = StringBuilder()

    fun feed(bytes: ByteArray, n: Int): List<String> {
        buf.append(String(bytes, 0, n, Charsets.ISO_8859_1))
        val out = ArrayList<String>()
        while (true) {
            val i = buf.indexOf("\n")
            if (i < 0) return out
            out.add(buf.substring(0, i).trimEnd('\r'))
            buf.delete(0, i + 1)
        }
    }
}

/**
 * The monitor's tick counts on a grid of 25 ms periods. A message is one period; periods without a tick send nothing.
 * Messages arrive in bursts, so their arrival times cannot clock them: counting them does. The arrival clock is only
 * used to keep the grid from running ahead of real time and to fill in empty periods when messages stop coming.
 */
class TickGrid {
    private val ticks = ArrayDeque<Int>()
    private var dropped = 0L            // periods no longer kept
    private var origin: Double? = null  // arrival time of period 0

    /** Number of periods so far; periods are numbered from the first tick. */
    val end: Long get() = dropped + ticks.size

    fun add(n: Int, ts: Double) {
        if (origin == null) origin = ts else advanceTo(ts)
        push(n)
        // never ahead of the clock: the newest period is at most "now"
        if (origin!! + (end - 1) * S4.PERIOD_S > ts) origin = ts - (end - 1) * S4.PERIOD_S
    }

    /** Fills in empty periods up to [now], leaving [LAG] periods for messages still on their way. */
    fun advanceTo(now: Double) {
        val from = origin ?: return
        val due = floor((now - from) / S4.PERIOD_S).toLong() - LAG
        // after a long silence only the kept history matters
        if (due - end > KEEP) {
            dropped = due - KEEP
            ticks.clear()
        }
        while (end < due) push(0)
    }

    private fun push(n: Int) {
        ticks.addLast(n)
        if (ticks.size > KEEP) {
            ticks.removeFirst()
            dropped++
        }
    }

    /** Average speed in m/s over the periods [from] until [until]; periods outside the record count as standing. */
    fun meanSpeed(from: Long, until: Long): Double {
        if (until <= from) return 0.0
        var sum = 0L
        for (i in max(from, dropped) until min(until, end)) sum += ticks[(i - dropped).toInt()]
        return sum / ((until - from) * S4.PERIOD_S) / S4.TICKS_PER_M
    }

    /** Mean of the cubed speed over the periods [from] until [until], each speed taken over the 0.2 s ending there. */
    fun meanCube(from: Long, until: Long): Double {
        if (until <= from) return 0.0
        var sum = 0.0
        for (e in from until until) {
            val v = meanSpeed(e - SHORT + 1, e + 1)
            sum += v * v * v
        }
        return sum / (until - from)
    }

    companion object {
        const val SHORT = 8L    // 0.2 s
        const val LAG = 20L     // 0.5 s: a burst of messages may be this late
        const val KEEP = 600L   // 15 s of history
    }
}

/**
 * Power as it follows the rower's effort: the steady part is the cube law applied moment by moment and averaged over
 * the latest window (that is what the monitor shows: the speed swings widely within a stroke, so the cube of the mean
 * speed reads several percent low). The change of the window's mean speed v against the mean speed u of the window
 * before adds (or takes away) the energy going into the spinning water:
 * `P = c (mean(s^3) + D (v^2 - u^2) / (2 T))`, never below 0. At a steady speed the second term is zero.
 * With windows of one stroke duration T, the swings inside a stroke cancel out (ROWER_HANDOVER.md).
 */
fun rowPower(grid: TickGrid, windowS: Double, fillLitres: Double): Double {
    val n = Math.round(windowS / S4.PERIOD_S)
    if (grid.end < 20 || n < 1) return 0.0              // under half a second of data
    val v = grid.meanSpeed(grid.end - n, grid.end)
    val u = grid.meanSpeed(grid.end - 2 * n, grid.end - n)
    val c = S4.WATT_CONST * S4.fillFactor(fillLitres)
    val drag = grid.meanCube(grid.end - n, grid.end)
    return max(0.0, c * (drag + S4.INERTIA_D_M * (v * v - u * u) / (2 * n * S4.PERIOD_S)))
}

/**
 * Calms the power reading: a slow average, which keeps moving, so the reading never freezes and a single weaker or
 * stronger stroke shows only in part. A big change ([S4.POWER_BIG], a new interval) is taken over after a second; a
 * smaller one beyond [S4.POWER_BAND] at once when it lasts [S4.POWER_CONFIRM_S] on the same side. A big change is
 * usually still under way when it is confirmed, so the reading then follows directly for a moment.
 */
class PowerCalm {
    private var shown: Double? = null
    private val pending = ArrayList<Pair<Double, Double>>()   // (value, seconds) of the unconfirmed change
    private var above = false
    private var settling = 0.0   // seconds left of following directly

    fun update(y: Double, dt: Double): Double {
        val a = shown
        if (a == null || a <= 0.0) return take(y)
        if (settling > EPS) {
            settling -= dt
            return take(y)
        }
        val deviation = (y - a) / a
        val slow = a + (y - a) * min(1.0, dt / S4.POWER_TAU_S)
        if (abs(deviation) <= S4.POWER_BAND) {
            pending.clear()
            shown = slow
            return slow
        }
        if (above != deviation > 0) pending.clear()
        above = deviation > 0
        pending += y to dt
        // the latest second of the change
        var seconds = 0.0
        var first = pending.size
        while (first > 0 && seconds < S4.POWER_BIG_CONFIRM_S - EPS) seconds += pending[--first].second
        val latest = pending.subList(first, pending.size).map { it.first }
        val big = seconds >= S4.POWER_BIG_CONFIRM_S - EPS && latest.all { abs(it - a) / a > S4.POWER_BIG }
        val lasting = pending.sumOf { it.second } >= S4.POWER_CONFIRM_S - EPS
        if (big) settling = S4.POWER_SETTLE_S
        if (big || lasting) return take(latest.average())
        shown = slow
        return slow
    }

    private fun take(value: Double): Double {
        shown = value
        pending.clear()
        return value
    }

    private companion object {
        const val EPS = 1e-6
    }
}

/**
 * Stateful decoder. Speed is the ticks counted over the last SPEED_WINDOW_S seconds (fewer while the session is younger)
 * over TICKS_PER_M, smoothed so it does not jump with each burst of lines. Power follows the effort much faster: it is
 * taken over the last stroke's duration with the tank's inertia ([rowPower]), calmed while it stays steady. Distance
 * is the ticks since the first stroke over TICKS_PER_M, stroke rate from SS to SS. Timestamps are seconds on any
 * monotonic clock.
 */
class S4Decoder(@Volatile var fillLitres: Double = 17.0) {
    private val recent = ArrayDeque<Pair<Double, Int>>()   // (ts, ticks) inside the speed window
    private var firstPulse: Double? = null
    private var grid = TickGrid()
    private var strokeS = S4.DEFAULT_STROKE_S
    private var lastSs: Double? = null
    private var firstSs: Double? = null
    private var lastSeen = 0.0
    private var distanceTicks = 0L
    private var strokes = 0L
    private var strokeRate = 0.0
    private var speedFilter = AdaptiveSmoother()   // the displayed speed: 15 s steady average, fast path for real changes
    private var powerFilter = PowerCalm()
    private var lastSnapshot: Double? = null

    @Synchronized
    fun reset() {
        speedFilter = AdaptiveSmoother(); powerFilter = PowerCalm(); lastSnapshot = null
        recent.clear(); firstPulse = null; grid = TickGrid(); strokeS = S4.DEFAULT_STROKE_S
        lastSs = null; firstSs = null; lastSeen = 0.0; distanceTicks = 0; strokes = 0; strokeRate = 0.0
    }

    /** Speed in m/s at time [now], averaged over the window; the divisor is the time covered so far (at least 1 s). */
    private fun speedAt(now: Double): Double {
        val first = firstPulse ?: return 0.0
        while (recent.isNotEmpty() && now - recent.first().first >= S4.SPEED_WINDOW_S) recent.removeFirst()
        val span = minOf(S4.SPEED_WINDOW_S, maxOf(1.0, now - first))
        return recent.sumOf { it.second } / span / S4.TICKS_PER_M
    }

    @Synchronized
    fun onLine(line: String, ts: Double) {
        when (val p = parseS4Line(line)) {
            is S4Line.Pulse -> {
                if (firstPulse == null) firstPulse = ts
                recent.addLast(ts to p.ticks)
                grid.add(p.ticks, ts)
                if (firstSs != null) distanceTicks += p.ticks
                lastSeen = ts
            }
            is S4Line.StrokeStart -> {
                strokes++
                val prev = lastSs
                if (prev != null) {
                    val dt = ts - prev
                    if (dt > 0 && dt < 10) {   // ignore absurd gaps (session start, a long pause)
                        strokeRate = 60.0 / dt
                        strokeS = dt.coerceIn(1.0, S4.STROKE_TIMEOUT_S)
                    }
                }
                if (firstSs == null) { firstSs = ts; distanceTicks = 0 }
                lastSs = ts
                lastSeen = ts
            }
            is S4Line.StrokeEnd -> lastSeen = ts
            S4Line.Ping, S4Line.Other -> {}
        }
    }

    /** The state at time [now]: speed decays to zero when no pulses arrive, stroke rate and power after a timeout. */
    @Synchronized
    fun snapshot(now: Double): RowSnapshot {
        val dt = lastSnapshot?.let { now - it } ?: 0.0
        lastSnapshot = now
        val speed = speedFilter.update(speedAt(now), dt)
        grid.advanceTo(now)
        val stale = lastSs.let { it == null || now - it > S4.STROKE_TIMEOUT_S }
        // without strokes there is no power, and the next stroke starts the average afresh
        if (stale) powerFilter = PowerCalm()
        val power = if (stale) 0.0 else powerFilter.update(rowPower(grid, strokeS * S4.POWER_STROKES, fillLitres), dt)
        val first = firstSs
        val elapsed = if (first == null) 0 else max(0.0, lastSeen - first).toInt()
        return RowSnapshot(
            strokeRateSpm = if (stale) 0.0 else strokeRate,
            strokeCount = strokes,
            distanceM = distanceTicks / S4.TICKS_PER_M,
            speedMps = speed,
            powerW = power.roundToInt(),
            elapsedS = elapsed,
            crankTicks = (((lastSs ?: 0.0) * 1024).toLong() and 0xFFFF).toInt(),   // time of the last stroke, 1/1024 s
        )
    }
}
