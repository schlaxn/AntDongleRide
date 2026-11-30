package app.antlogger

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
    const val POWER_STROKES = 2        // power is the average over this many of the latest strokes
    const val DEFAULT_STROKE_S = 2.0   // stroke duration assumed until the first interval is known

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
 * Power from the speed: the cube law applied moment by moment (c s^3) and averaged over [windowS], the duration of the
 * latest strokes. That is what the monitor shows: the speed swings widely within a stroke, so the cube of the mean
 * speed would read several percent low. Averaging over whole strokes keeps the swings inside a stroke out of the
 * reading. Nothing else is applied (ROWER_HANDOVER.md has the variants that were tried).
 */
fun rowPower(grid: TickGrid, windowS: Double, fillLitres: Double): Double {
    val n = Math.round(windowS / S4.PERIOD_S)
    if (grid.end < 20 || n < 1) return 0.0              // under half a second of data
    return S4.WATT_CONST * S4.fillFactor(fillLitres) * grid.meanCube(grid.end - n, grid.end)
}

/**
 * Stateful decoder. Speed is the ticks counted over the last SPEED_WINDOW_S seconds (fewer while the session is younger)
 * over TICKS_PER_M, smoothed so it does not jump with each burst of lines. Power follows the effort much faster: it is
 * the average over the last two strokes ([rowPower]). Distance is the ticks since the first stroke over TICKS_PER_M,
 * stroke rate from SS to SS. The work is the same cube law summed over every period while strokes are coming, so it
 * has no such lag. Timestamps are seconds on any monotonic clock.
 */
class S4Decoder(@Volatile var fillLitres: Double = 17.0) {
    private val recent = ArrayDeque<Pair<Double, Int>>()   // (ts, ticks) inside the speed window
    private var firstPulse: Double? = null
    private var grid = TickGrid()
    private val strokeDurations = ArrayDeque<Double>()   // of the latest POWER_STROKES strokes
    private var lastSs: Double? = null
    private var firstSs: Double? = null
    private var lastSeen = 0.0
    private var distanceTicks = 0L
    private var strokes = 0L
    private var strokeRate = 0.0
    private var speedFilter = AdaptiveSmoother()   // the displayed speed: 15 s steady average, fast path for real changes
    private var lastSnapshot: Double? = null
    private var workJ = 0.0
    private var workUntil = 0L   // grid periods already counted into the work

    @Synchronized
    fun reset() {
        speedFilter = AdaptiveSmoother(); lastSnapshot = null
        recent.clear(); firstPulse = null; grid = TickGrid(); strokeDurations.clear()
        lastSs = null; firstSs = null; lastSeen = 0.0; distanceTicks = 0; strokes = 0; strokeRate = 0.0
        workJ = 0.0; workUntil = 0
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
                        strokeDurations.addLast(dt.coerceIn(1.0, S4.STROKE_TIMEOUT_S))
                        if (strokeDurations.size > S4.POWER_STROKES) strokeDurations.removeFirst()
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
        // the latest strokes' durations; strokes not yet measured count with the mean of those that are
        val stroke = if (strokeDurations.isEmpty()) S4.DEFAULT_STROKE_S else strokeDurations.average()
        val power = if (stale) 0.0 else rowPower(grid, stroke * S4.POWER_STROKES, fillLitres)
        if (grid.end > workUntil) {
            val from = max(workUntil, grid.end - TickGrid.KEEP) // after a long silence only the kept history counts
            // a tank spinning down after the last stroke is no work, as the shown power is zero then
            if (!stale) {
                workJ += S4.WATT_CONST * S4.fillFactor(fillLitres) * grid.meanCube(from, grid.end) *
                    (grid.end - from) * S4.PERIOD_S
            }
            workUntil = grid.end
        }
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
            workJ = workJ,
        )
    }
}
