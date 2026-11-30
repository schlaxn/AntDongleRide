package app.antlogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelTest {
    private fun row(speed: Double, rate: Double, distance: Double = 0.0, strokes: Long = 0) =
        RowSnapshot(rate, strokes, distance, speed, rowingPowerW(speed, 17.0), 0)

    @Test fun modeFollowsTheUsbPort() {
        assertEquals(Mode.ROWER, Mode.of(rowerPluggedIn = true, stickPluggedIn = false))
        assertEquals(Mode.ANT, Mode.of(rowerPluggedIn = false, stickPluggedIn = true))
        assertEquals(Mode.SIM, Mode.of(rowerPluggedIn = false, stickPluggedIn = false))
    }

    @Test fun onlyRowerAndSimulationBroadcast() {
        assertTrue(Mode.ROWER.broadcasts)
        assertTrue(Mode.SIM.broadcasts)
        assertFalse(Mode.ANT.broadcasts)
    }

    @Test fun cubeLawPower() = assertEquals(114, rowingPowerW(4.0, 17.0))   // 1.78 x 64 = 113.92

    @Test fun recordedValuesAreTheMeasuredOnes() {
        val m = rowingSamples(5000, Source.ROWER, row(4.0, 20.0), RowTotals()).associate { it.metric to it.value }
        assertEquals(14.4, m[Metrics.SPEED_KMH]!!, 1e-9)
        assertEquals(114.0, m[Metrics.POWER]!!, 0.0)
        assertEquals(20.0, m[Metrics.CADENCE]!!, 0.0)
    }

    @Test fun simulatedWorkIsThePowerOverTime() {
        val sim = ManualRower()
        repeat(40) { sim.advance(Targets(4.0, 20.0), 250.0, 17.0) } // 10 s at 114 W
        assertEquals(1140.0, sim.snapshot().workJ, 1e-9)
    }

    @Test fun bikePoseScalesOnlyWhatIsSent() {
        val real = row(4.0, 20.0)
        val pose = BikePose()
        var v = pose.advance(real, 1.5, 3.5, 1000.0)
        repeat(30) { v = pose.advance(real, 1.5, 3.5, 1000.0) }
        assertEquals(385, v.powerW)          // the measured 114 W x 1.5^3 = 384.75
        assertEquals(70.0, v.cadence, 1e-9)  // 20 x 3.5
        assertEquals(36L, v.crankRevs)       // 31 s at 70 rpm = 36.2 revolutions
        assertEquals(4.0, real.speedMps, 0.0)
        assertEquals(114, real.powerW)
    }

    @Test fun totalsCountFromTheResetAndSurviveASourceRestart() {
        val t = RowTotals()
        t.update(row(4.0, 20.0, distance = 100.0, strokes = 10))
        t.reset()
        t.update(row(4.0, 20.0, distance = 105.0, strokes = 12))
        t.update(row(0.0, 0.0, distance = 0.0, strokes = 0))    // rower replugged: counts from zero again
        t.update(row(4.0, 20.0, distance = 3.0, strokes = 1))
        assertEquals(8.0, t.distanceM, 1e-9)
        assertEquals(3L, t.strokes)
    }

    @Test fun totalsLeaveOutWhatIsSkipped() {
        val t = RowTotals()
        t.update(row(4.0, 20.0, distance = 0.0, strokes = 0))
        t.update(row(4.0, 20.0, distance = 10.0, strokes = 3))
        t.skip(row(4.0, 20.0, distance = 90.0, strokes = 25))   // rowed on while paused
        t.update(row(4.0, 20.0, distance = 94.0, strokes = 26))
        assertEquals(14.0, t.distanceM, 1e-9)
        assertEquals(4L, t.strokes)
    }

    @Test fun recordingNeedsALiveHeartRateFromEitherSource() {
        val live = LiveValues()
        assertFalse(live.hasHeartRate(10_000))
        live.put(Sample(10_000, Source.SIM, 0, Metrics.POWER, 100.0))
        assertFalse(live.hasHeartRate(10_000))
        live.put(Sample(10_000, 120, 7, Metrics.HEART_RATE, 100.0))
        assertTrue(live.hasHeartRate(11_000))
        assertFalse(live.hasHeartRate(20_000))   // stale
        live.put(Sample(20_000, Source.BLE_HR, 0, Metrics.HEART_RATE, 110.0))
        assertTrue(live.hasHeartRate(21_000))
    }

    @Test fun preferredHeartRateWinsAndTheOtherFillsIn() {
        val live = LiveValues()
        live.put(Sample(10_000, 120, 7, Metrics.HEART_RATE, 100.0))
        live.put(Sample(10_000, Source.BLE_HR, 0, Metrics.HEART_RATE, 110.0))
        assertEquals(110.0, live.get(Metrics.HEART_RATE, 11_000)!!, 0.0)
        live.preferBleHr = false
        assertEquals(100.0, live.get(Metrics.HEART_RATE, 11_000)!!, 0.0)
        live.put(Sample(20_000, Source.BLE_HR, 0, Metrics.HEART_RATE, 120.0))
        assertEquals(120.0, live.get(Metrics.HEART_RATE, 21_000)!!, 0.0)   // ANT+ value is stale
        assertNull(live.get(Metrics.HEART_RATE, 60_000))
    }
}
