package app.antlogger

import com.garmin.fit.Activity
import com.garmin.fit.ActivityMesg
import com.garmin.fit.DateTime
import com.garmin.fit.Event
import com.garmin.fit.EventMesg
import com.garmin.fit.EventType
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.LapMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import java.io.File
import java.util.Date
import kotlin.math.roundToInt

/**
 * Turns decoded samples into an activity .fit file with 1 Hz records and session totals.
 * A value is carried forward for at most [holdMs]; beyond that the field is simply left out of
 * the record, so a sensor dropout shows up as a gap in Garmin Connect rather than as invented data. A pause becomes a
 * timer stop and start, without records, and does not count into the timer time.
 */
object FitExporter {
    class Result(
        val records: Int, val seconds: Int, val avgHr: Int?, val maxHr: Int?,
        val avgPower: Int?, val distanceM: Double?,
    )

    /** Average and maximum of the values written into the records. */
    private class Stat {
        private var sum = 0.0
        private var n = 0
        var max = 0.0
            private set
        val avg: Double? get() = if (n > 0) sum / n else null
        fun add(v: Double) {
            sum += v
            n++
            if (v > max) max = v
        }
    }

    fun export(
        samples: List<Sample>, out: File, mode: Mode = Mode.ANT, preferBleHr: Boolean = true, holdMs: Long = 3000,
    ): Result? {
        if (samples.isEmpty()) return null
        val sorted = samples.sortedBy { it.tsMs }
        // pauses as (from, until); a recording stopped or cut off while paused ends where that pause began
        val pauses = ArrayList<Pair<Long, Long>>()
        var pausedSince: Long? = null
        for (s in sorted) {
            if (s.metric != Metrics.PAUSE) continue
            if (s.value > 0.5) {
                if (pausedSince == null) pausedSince = s.tsMs
            } else {
                pausedSince?.let { pauses += it to s.tsMs }
                pausedSince = null
            }
        }
        val startMs = sorted.first().tsMs / 1000 * 1000
        val endMs = (pausedSince ?: sorted.last().tsMs) / 1000 * 1000

        // one source per metric: the first sensor that reported it (avoids mixing two heart-rate straps);
        // for heart rate the preferred origin (Bluetooth or ANT+) wins when both delivered
        val source = HashMap<String, Pair<Int, Int>>()
        for (s in sorted) source.putIfAbsent(s.metric, s.devType to s.devNum)
        sorted.firstOrNull { it.metric == Metrics.HEART_RATE && (it.devType == Source.BLE_HR) == preferBleHr }
            ?.let { source[Metrics.HEART_RATE] = it.devType to it.devNum }
        val per = HashMap<String, List<Sample>>()
        for ((metric, id) in source) {
            per[metric] = sorted.filter { it.metric == metric && it.devType == id.first && it.devNum == id.second }
        }
        val idx = HashMap<String, Int>() // cursor per metric

        fun valueAt(metric: String, t: Long): Double? {
            val list = per[metric] ?: return null
            var i = idx[metric] ?: -1
            while (i + 1 < list.size && list[i + 1].tsMs <= t) i++
            idx[metric] = i
            if (i < 0) return null
            val s = list[i]
            return if (t - s.tsMs <= holdMs) s.value else null
        }

        fun fitTime(ms: Long) = DateTime(Date(ms))
        // a dedicated cadence sensor beats the cadence the power meter works out
        val cadenceMetric = if (per.containsKey(Metrics.CSC_CADENCE)) Metrics.CSC_CADENCE else Metrics.CADENCE

        val enc = FileEncoder(out, Fit.ProtocolVersion.V2_0)
        try {
            enc.write(FileIdMesg().apply {
                setType(com.garmin.fit.File.ACTIVITY)
                setManufacturer(Manufacturer.DEVELOPMENT)
                setProduct(0)
                setSerialNumber(1L)
                setTimeCreated(fitTime(startMs))
            })
            enc.write(EventMesg().apply {
                setTimestamp(fitTime(startMs))
                setEvent(Event.TIMER)
                setEventType(EventType.START)
            })

            fun timer(ms: Long, type: EventType) = enc.write(EventMesg().apply {
                setTimestamp(fitTime(ms))
                setEvent(Event.TIMER)
                setEventType(type)
            })
            // the stops and starts of the pauses, written between the records in the order of time
            val events = pauses.flatMap { listOf(it.first to EventType.STOP_ALL, it.second to EventType.START) }
            var nextEvent = 0
            fun eventsUpTo(ms: Long) {
                while (nextEvent < events.size && events[nextEvent].first <= ms) {
                    timer(events[nextEvent].first, events[nextEvent].second)
                    nextEvent++
                }
            }

            var records = 0
            val hr = Stat()
            val power = Stat()
            val cadence = Stat()
            val speed = Stat()
            var distance: Double? = null
            var t = startMs
            while (t <= endMs) {
                eventsUpTo(t)
                if (pauses.any { t >= it.first && t < it.second }) {
                    t += 1000
                    continue
                }
                val rec = RecordMesg()
                rec.setTimestamp(fitTime(t))
                valueAt(Metrics.HEART_RATE, t)?.let {
                    rec.setHeartRate(it.toInt().toShort())
                    hr.add(it.toInt().toDouble())
                }
                valueAt(Metrics.POWER, t)?.let {
                    rec.setPower(it.roundToInt())
                    power.add(it.roundToInt().toDouble())
                }
                valueAt(cadenceMetric, t)?.let {
                    val c = it.roundToInt().coerceIn(0, 254)
                    rec.setCadence(c.toShort())
                    cadence.add(c.toDouble())
                }
                valueAt(Metrics.SPEED_KMH, t)?.let {
                    rec.setSpeed((it / 3.6).toFloat()) // FIT speed is m/s
                    speed.add(it / 3.6)
                }
                valueAt(Metrics.DISTANCE_M, t)?.let {
                    rec.setDistance(it.toFloat())
                    distance = it
                }
                // cycling dynamics: only the fields the FIT format (and so Garmin Connect) knows
                valueAt(Metrics.BALANCE_RIGHT, t)?.let { rec.setLeftRightBalance((0x80 or it.toInt()).toShort()) } // bit 7 = right
                valueAt(Metrics.TE_LEFT, t)?.let { rec.setLeftTorqueEffectiveness(it.toFloat()) }
                valueAt(Metrics.TE_RIGHT, t)?.let { rec.setRightTorqueEffectiveness(it.toFloat()) }
                (valueAt(Metrics.PS_LEFT, t) ?: valueAt(Metrics.PS_COMBINED, t))?.let { rec.setLeftPedalSmoothness(it.toFloat()) }
                (valueAt(Metrics.PS_RIGHT, t) ?: valueAt(Metrics.PS_COMBINED, t))?.let { rec.setRightPedalSmoothness(it.toFloat()) }
                valueAt(Metrics.PCO_LEFT, t)?.let { rec.setLeftPco(it.toInt().toByte()) }
                valueAt(Metrics.PCO_RIGHT, t)?.let { rec.setRightPco(it.toInt().toByte()) }
                for (side in listOf("left", "right")) {
                    val s = valueAt(Metrics.fa(side, "start_deg"), t)
                    val e = valueAt(Metrics.fa(side, "end_deg"), t)
                    if (s != null && e != null) {
                        if (side == "left") { rec.setLeftPowerPhase(0, s.toFloat()); rec.setLeftPowerPhase(1, e.toFloat()) }
                        else { rec.setRightPowerPhase(0, s.toFloat()); rec.setRightPowerPhase(1, e.toFloat()) }
                    }
                    val ps = valueAt(Metrics.fa(side, "peak_start_deg"), t)
                    val pe = valueAt(Metrics.fa(side, "peak_end_deg"), t)
                    if (ps != null && pe != null) {
                        if (side == "left") { rec.setLeftPowerPhasePeak(0, ps.toFloat()); rec.setLeftPowerPhasePeak(1, pe.toFloat()) }
                        else { rec.setRightPowerPhasePeak(0, ps.toFloat()); rec.setRightPowerPhasePeak(1, pe.toFloat()) }
                    }
                }
                enc.write(rec)
                records++
                t += 1000
            }

            eventsUpTo(Long.MAX_VALUE)
            val elapsed = ((endMs - startMs) / 1000 + 1).toFloat()
            val timed = (elapsed - pauses.sumOf { it.second - it.first } / 1000f).coerceAtLeast(0f)
            val strokes = per[Metrics.STROKES]?.lastOrNull()?.value?.toLong()
            val sport = if (mode == Mode.ANT) Sport.CYCLING else Sport.ROWING
            val subSport = if (mode == Mode.ANT) SubSport.INDOOR_CYCLING else SubSport.INDOOR_ROWING
            enc.write(EventMesg().apply {
                setTimestamp(fitTime(endMs))
                setEvent(Event.TIMER)
                setEventType(EventType.STOP_ALL)
            })
            enc.write(LapMesg().apply {
                setTimestamp(fitTime(endMs))
                setStartTime(fitTime(startMs))
                setTotalElapsedTime(elapsed)
                setTotalTimerTime(timed)
                setSport(sport)
                setSubSport(subSport)
                distance?.let { setTotalDistance(it.toFloat()) }
                strokes?.let { setTotalCycles(it) }
                hr.avg?.let { setAvgHeartRate(it.roundToInt().toShort()); setMaxHeartRate(hr.max.toInt().toShort()) }
                power.avg?.let { setAvgPower(it.roundToInt()); setMaxPower(power.max.toInt()) }
                cadence.avg?.let { setAvgCadence(it.roundToInt().toShort()); setMaxCadence(cadence.max.toInt().toShort()) }
                speed.avg?.let { setAvgSpeed(it.toFloat()); setMaxSpeed(speed.max.toFloat()) }
            })
            enc.write(SessionMesg().apply {
                setTimestamp(fitTime(endMs))
                setStartTime(fitTime(startMs))
                setTotalElapsedTime(elapsed)
                setTotalTimerTime(timed)
                setSport(sport)
                setSubSport(subSport)
                setFirstLapIndex(0)
                setNumLaps(1)
                distance?.let { setTotalDistance(it.toFloat()) }
                strokes?.let { setTotalCycles(it) }
                hr.avg?.let { setAvgHeartRate(it.roundToInt().toShort()); setMaxHeartRate(hr.max.toInt().toShort()) }
                power.avg?.let { setAvgPower(it.roundToInt()); setMaxPower(power.max.toInt()) }
                cadence.avg?.let { setAvgCadence(it.roundToInt().toShort()); setMaxCadence(cadence.max.toInt().toShort()) }
                speed.avg?.let { setAvgSpeed(it.toFloat()); setMaxSpeed(speed.max.toFloat()) }
            })
            enc.write(ActivityMesg().apply {
                setTimestamp(fitTime(endMs))
                setNumSessions(1)
                setType(Activity.MANUAL)
                setEvent(Event.ACTIVITY)
                setEventType(EventType.STOP)
                setTotalTimerTime(timed)
            })
            return Result(
                records, timed.toInt(), hr.avg?.roundToInt(), if (hr.avg != null) hr.max.toInt() else null,
                power.avg?.roundToInt(), distance,
            )
        } finally {
            enc.close()
        }
    }
}
