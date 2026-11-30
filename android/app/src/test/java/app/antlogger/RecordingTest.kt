package app.antlogger

import com.garmin.fit.Decode
import com.garmin.fit.EventMesgListener
import com.garmin.fit.EventType
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.RecordMesg
import com.garmin.fit.RecordMesgListener
import com.garmin.fit.SessionMesg
import com.garmin.fit.SessionMesgListener
import com.garmin.fit.Sport
import com.garmin.fit.SubSport
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The path every mode takes: samples into the recording file, back out, into a .fit. */
class RecordingTest {
    private val t0 = 1_794_042_000_000L
    private fun tempDir() = Files.createTempDirectory("rec").toFile().also { it.deleteOnExit() }

    private fun decode(fit: File): Pair<List<RecordMesg>, List<SessionMesg>> {
        assertTrue(Decode().checkFileIntegrity(FileInputStream(fit)))
        val records = ArrayList<RecordMesg>()
        val sessions = ArrayList<SessionMesg>()
        val bc = MesgBroadcaster(Decode())
        bc.addListener(RecordMesgListener { records.add(it) })
        bc.addListener(SessionMesgListener { sessions.add(it) })
        bc.run(FileInputStream(fit))
        return records to sessions
    }

    @Test fun unfinishedFileIsFoundAndStoppingRenamesIt() {
        val dir = tempDir()
        val log = RideLog.start(dir, Mode.SIM, t0)
        log.add(listOf(Sample(t0, Source.SIM, 0, Metrics.POWER, 100.0)))
        log.flush()
        val part = RideLog.unfinished(dir).single()
        assertTrue(part.name, part.name.matches(Regex("samples_\\d{8}_\\d{6}_sim\\.csv\\.part")))
        assertEquals(Mode.SIM, RideLog.modeOf(part))
        val done = log.close()
        assertTrue(done.name, done.name.endsWith("_sim.csv"))
        assertEquals(Mode.SIM, RideLog.modeOf(done))
        assertTrue(RideLog.unfinished(dir).isEmpty())
        assertEquals(100.0, RideLog.read(done).single().value, 0.0)
    }

    @Test fun cutOffLineIsSkipped() {
        val f = File(tempDir(), "samples_20261127_170000_row.csv")
        f.writeText("${RideLog.HEADER}\n$t0,-1,0,power,100.0\n${t0 + 1000},-1,0,pow")
        assertEquals(1, RideLog.read(f).size)
    }

    @Test fun simulatedFilesAreNamedAsSuch() {
        assertTrue(RideExport.fitName(Mode.SIM, t0).startsWith("sim_"))
        assertTrue(RideExport.fitName(Mode.ROWER, t0).startsWith("row_"))
        assertTrue(RideExport.fitName(Mode.ANT, t0).startsWith("ride_"))
    }

    @Test fun rowingFileHasAllChannelsAndTotals() {
        val log = RideLog.start(tempDir(), Mode.ROWER, t0)
        for (i in 0..9) {
            val t = t0 + i * 1000L
            val totals = RowTotals()
            totals.update(RowSnapshot(20.0, 0, 0.0, 4.0, 114, 0))
            totals.update(RowSnapshot(20.0, i / 3L, 4.0 * i, 4.0, 114, i))
            log.add(rowingSamples(t, Source.ROWER, RowSnapshot(20.0, i / 3L, 4.0 * i, 4.0, if (i < 5) 100 else 120, i), totals))
            log.add(listOf(
                Sample(t, Source.BLE_HR, 0, Metrics.HEART_RATE, 130.0 + i),
                Sample(t, 120, 7, Metrics.HEART_RATE, 90.0),   // an ANT+ strap too: not preferred
                Sample(t, Source.APP, 0, Metrics.TIMER, i.toDouble()),
            ))
        }
        val fit = File(tempDir(), "a.fit")
        val result = FitExporter.export(RideLog.read(log.close()), fit, Mode.ROWER, preferBleHr = true)!!
        assertEquals(10, result.records)
        assertEquals(110, result.avgPower)   // five seconds at 100 W, five at 120 W
        val (records, sessions) = decode(fit)
        assertEquals(10, records.size)
        assertEquals(130.toShort(), records[0].heartRate)
        assertEquals(20.toShort(), records[0].cadence)
        assertEquals(4.0f, records[0].speed, 0.01f)
        assertEquals(36.0f, records[9].distance, 0.01f)
        val s = sessions.single()
        assertEquals(Sport.ROWING, s.sport)
        assertEquals(SubSport.INDOOR_ROWING, s.subSport)
        assertEquals(36.0f, s.totalDistance, 0.01f)
        assertEquals(110, s.avgPower)
        assertEquals(120, s.maxPower)
        assertEquals(139.toShort(), s.maxHeartRate)
        assertEquals(3L, s.totalCycles)
    }

    @Test fun antFileIsCyclingAndTheCadenceSensorWins() {
        val samples = listOf(
            Sample(t0, 11, 7, Metrics.CADENCE, 80.0),
            Sample(t0, 122, 3, Metrics.CSC_CADENCE, 85.0),
            Sample(t0, 120, 9, Metrics.HEART_RATE, 95.0),   // only ANT+ heart rate: used although Bluetooth is preferred
        )
        val fit = File(tempDir(), "b.fit")
        FitExporter.export(samples, fit, Mode.ANT, preferBleHr = true)
        val (records, sessions) = decode(fit)
        assertEquals(85.toShort(), records[0].cadence)
        assertEquals(95.toShort(), records[0].heartRate)
        assertEquals(Sport.CYCLING, sessions.single().sport)
    }

    @Test fun clockStandsStillWhilePaused() {
        val c = RecordingClock(1000)
        assertEquals(4000L, c.activeMs(5000))
        c.pause(5000)
        c.pause(7000)                              // a second pause changes nothing
        assertEquals(4000L, c.activeMs(60_000))
        c.resume(65_000)
        c.resume(70_000)
        assertEquals(6000L, c.activeMs(67_000))
    }

    /** Recorded seconds 0..4, paused from 4.5 s to 60.5 s, then seconds 61..65. */
    private fun withPause(): List<Sample> {
        val out = ArrayList<Sample>()
        for (i in listOf(0, 1, 2, 3, 4, 61, 62, 63, 64, 65)) {
            out += Sample(t0 + i * 1000L, Source.SIM, 0, Metrics.POWER, if (i < 10) 100.0 else 200.0)
        }
        out += Sample(t0 + 4500, Source.APP, 0, Metrics.PAUSE, 1.0)
        out += Sample(t0 + 60_500, Source.APP, 0, Metrics.PAUSE, 0.0)
        return out
    }

    @Test fun pauseStopsTheTimerAndLeavesNoRecords() {
        val fit = File(tempDir(), "d.fit")
        val result = FitExporter.export(withPause(), fit, Mode.SIM)!!
        assertEquals(10, result.records)
        assertEquals(10, result.seconds)           // 66 s elapsed, 56 s of them paused
        assertEquals(150, result.avgPower)
        val (records, sessions) = decode(fit)
        assertEquals(10, records.size)
        assertEquals(66.0f, sessions.single().totalElapsedTime, 0.01f)
        assertEquals(10.0f, sessions.single().totalTimerTime, 0.01f)
        val events = ArrayList<EventType>()
        val bc = MesgBroadcaster(Decode())
        bc.addListener(EventMesgListener { events.add(it.eventType) })
        bc.run(FileInputStream(fit))
        assertEquals(listOf(EventType.START, EventType.STOP_ALL, EventType.START, EventType.STOP_ALL), events)
    }

    @Test fun aRecordingEndedWhilePausedEndsWhereThePauseBegan() {
        val samples = withPause().filter { it.tsMs <= t0 + 4500 } +
            Sample(t0 + 90_000, 120, 7, Metrics.HEART_RATE, 90.0) // a straggler during the pause
        val fit = File(tempDir(), "e.fit")
        val result = FitExporter.export(samples, fit, Mode.SIM)!!
        assertEquals(5, result.records)
        assertEquals(5, result.seconds)
        assertEquals(5.0f, decode(fit).second.single().totalElapsedTime, 0.01f)
    }

    /** A recording without heart rate is a valid file. */
    @Test fun noHeartRateIsFine() {
        val fit = File(tempDir(), "c.fit")
        val r = FitExporter.export(listOf(Sample(t0, Source.SIM, 0, Metrics.POWER, 100.0)), fit, Mode.SIM)!!
        assertEquals(null, r.avgHr)
        assertEquals(1, decode(fit).first.size)
    }
}
