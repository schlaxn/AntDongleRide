package app.antlogger

import kotlin.math.floor
import kotlin.math.ln
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Expected values follow ROWER_INTERFACE.md (91.8 ticks per metre, W = 1.78 v^3, fill factor 1 + 0.054 per litre). */
class S4Test {
    @Test fun parsesLines() {
        assertEquals(S4Line.Pulse(10), parseS4Line("P0A"))
        assertEquals(S4Line.Pulse(16), parseS4Line("P10"))
        assertEquals(S4Line.Pulse(1), parseS4Line("P01\r"))
        assertEquals(S4Line.StrokeStart, parseS4Line("SS"))
        assertEquals(S4Line.StrokeEnd, parseS4Line("SE"))
        assertEquals(S4Line.Ping, parseS4Line("PING"))
        assertEquals(S4Line.Other, parseS4Line("AKR"))
        assertEquals(S4Line.Other, parseS4Line("P1"))
        assertEquals(S4Line.Other, parseS4Line(""))
    }

    @Test fun splitsLinesAcrossReads() {
        val s = LineSplitter()
        val a = "SS\r\nP0".toByteArray()
        assertEquals(listOf("SS"), s.feed(a, a.size))
        val b = "A\r\nPING\r\n".toByteArray()
        assertEquals(listOf("P0A", "PING"), s.feed(b, b.size))
    }

    @Test fun onlyTheHandshakeMayBeSent() {
        S4.requireHandshakeOnly(S4.HANDSHAKE)
        for (bad in listOf("IV?\r\n", "USB", "reset\r\n", "")) {
            try {
                S4.requireHandshakeOnly(bad.toByteArray())
                fail("allowed: $bad")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun fillFactorIsTheLineThrough17Litres() {
        assertEquals(1.0, S4.fillFactor(17.0), 1e-12)
        assertEquals(1.108, S4.fillFactor(19.0), 1e-9)
        assertEquals(0.892, S4.fillFactor(15.0), 1e-9)
        assertEquals(1.162, S4.fillFactor(20.0), 1e-9)
    }

    @Test fun distanceCountsTicksFromTheFirstStrokeOnly() {
        val d = S4Decoder()
        d.onLine("P0A", 0.0)                       // 10 ticks before the first stroke: not counted
        d.onLine("SS", 1.0)
        repeat(9) { d.onLine("P66", 1.0 + 0.1 * (it + 1)) } // 0x66 = 102 ticks each, 918 in all = 10.0 m
        assertEquals(10.0, d.snapshot(2.0).distanceM, 1e-9)
    }

    @Test fun speedIsAveragedOverAtLeastFifteenSeconds() {
        val d = S4Decoder()
        for (i in 0 until 10) d.onLine("P0A", 0.1 * i)     // 100 ticks in 0.9 s
        // only 1 s has passed since the first pulse, so the average covers 1 s (the minimum divisor)
        assertEquals(100 / 1.0 / 91.8, d.snapshot(1.0).speedMps, 1e-9)
        // at 20 s the pulses are older than the 15 s window: standing still
        assertEquals(0.0, d.snapshot(20.0).speedMps, 1e-12)
    }

    @Test fun speedSpreadsAcrossTheWindow() {
        val d = S4Decoder()
        // 10 lines a second of 10 ticks: at t = 15 s the pulse at t = 0 has left the window; 149 pulses = 1490 ticks over 15 s
        for (i in 0 until 150) d.onLine("P0A", 0.1 * i)
        assertEquals(1490.0 / 15 / 91.8, d.snapshot(15.0).speedMps, 1e-9)
    }

    @Test fun strokeRateFromStrokeIntervals() {
        val d = S4Decoder()
        d.onLine("SS", 0.0)
        d.onLine("SS", 2.0)                         // 2 s per stroke = 30 spm
        assertEquals(30.0, d.snapshot(2.1).strokeRateSpm, 1e-9)
        assertEquals(2L, d.snapshot(2.1).strokeCount)
        assertEquals(0.0, d.snapshot(10.0).strokeRateSpm, 1e-12)   // no stroke for over 5 s
    }

    /**
     * Feeds one tick message per 25 ms for the periods [from] until [until], with a stroke every 2 s (80 periods).
     * [burst] messages arrive together, stamped with the time of the last of them, as over USB.
     */
    private fun feed(d: S4Decoder, from: Int, until: Int, burst: Int = 1, ticks: (Int) -> Int) {
        for (i in from until until) {
            val ts = minOf(i - i % burst + burst - 1, until - 1) * 0.025
            if (i % 80 == 0) d.onLine("SS", ts)
            d.onLine("P%02X".format(ticks(i)), ts)
        }
    }

    // 8 ticks per 25 ms = 320 / 91.8 = 3.4858 m/s; 1.78 x v^3 = 75.4 W
    @Test fun steadyRowingGivesTheMonitorsWatts() {
        val d = S4Decoder()
        feed(d, 0, 400) { 8 }
        assertEquals(75, d.snapshot(399 * 0.025).powerW)
    }

    @Test fun burstsOfMessagesChangeNothing() {
        val d = S4Decoder()
        feed(d, 0, 400, burst = 8) { 8 }
        assertEquals(75, d.snapshot(399 * 0.025).powerW)
    }

    // 9 s at 8 ticks, then 1 s at 10. The latest 2 s window holds 40 periods of each: mean 9 ticks = 3.9216 m/s; the
    // window before holds only 8s: 3.4858 m/s. Mean of the cubed 0.2 s speeds in the window: 40 periods at 8 ticks,
    // 7 in between (8.25, 8.5 ... 9.75), 33 at 10 = 732.88 ticks^3 = 60.629 (m/s)^3.
    // 1.78 x (60.629 + 12.2 x (3.9216^2 - 3.4858^2) / 4) = 1.78 x (60.629 + 9.844) = 125.4 W
    @Test fun speedingUpAddsThePowerThatSpinsUpTheWater() {
        val d = S4Decoder()
        feed(d, 0, 400) { if (it < 360) 8 else 10 }
        assertEquals(125, d.snapshot(399 * 0.025).powerW)       // the cube law alone would say 108 W
    }

    // the monitor applies the cube law moment by moment: strokes swinging between 6 and 10 ticks (mean 8) read more
    // than a steady 8. Half the time each, in blocks of 20 periods: about (6^3 + 10^3) / 2 = 608 against 512.
    @Test fun speedSwingsWithinAStrokeRaiseThePower() {
        val d = S4Decoder()
        feed(d, 0, 800) { if (it / 20 % 2 == 0) 6 else 10 }
        val watts = d.snapshot(799 * 0.025).powerW
        assertTrue("power $watts", watts in 84..90)             // 1.78 x about 49 = 87 W; a steady 8 gives 75 W
    }

    /** Snapshots four times a second, as the app takes them, and returns the power of each from [from] on. */
    private fun powers(d: S4Decoder, from: Int, until: Int, ticks: (Int) -> Int): List<Int> {
        val out = ArrayList<Int>()
        for (i in from until until) {
            feed(d, i, i + 1) { ticks(it) }
            if (i % 10 == 9) out += d.snapshot(i * 0.025).powerW
        }
        return out
    }

    // one period in ten at 9 ticks instead of 8 in one stroke, none in the next: a few percent, within the band
    @Test fun smallStrokeToStrokeDifferencesAreCalmedAway() {
        val d = S4Decoder()
        powers(d, 0, 800) { 8 }
        val later = powers(d, 800, 1600) { if (it / 80 % 2 == 0 && it % 10 == 0) 9 else 8 }
        assertTrue("range ${later.minOrNull()}..${later.maxOrNull()}", later.maxOrNull()!! - later.minOrNull()!! <= 3)
    }

    // one weak stroke (every fourth period 7 ticks instead of 8: about 3 % slower, some 10-20 % less power) in steady rowing
    @Test fun aSingleWeakStrokeShowsOnlyInPart() {
        val d = S4Decoder()
        powers(d, 0, 800) { 8 }
        val around = powers(d, 800, 1280) { if (it in 800 until 880 && it % 4 == 0) 7 else 8 }
        assertTrue("range ${around.minOrNull()}..${around.maxOrNull()}", around.minOrNull()!! >= 68 && around.maxOrNull()!! <= 80)
    }

    @Test fun calmingTakesABigChangeAfterASecondAndOtherwiseAveragesSlowly() {
        fun run(value: Double, seconds: Double): Double {
            val calm = PowerCalm()
            var shown = calm.update(100.0, 0.25)
            repeat((seconds / 0.25).toInt()) { shown = calm.update(value, 0.25) }
            return shown
        }
        assertEquals(114.1, run(180.0, 0.75), 0.1)    // not yet confirmed: only the slow average has moved
        assertEquals(180.0, run(180.0, 1.0), 1e-9)
        assertEquals(92.9, run(85.0, 2.5), 0.1)       // a weaker stroke: about half of it shows, and it keeps moving
        assertEquals(100.0 + 6.0 * 0.25 / 4.0, run(106.0, 0.25), 1e-9)   // inside the band: the slow average
    }

    @Test fun aChangeThatFlipsSideIsStartedAgain() {
        val calm = PowerCalm()
        calm.update(100.0, 0.25)
        var shown = 100.0
        repeat(40) { shown = calm.update(if (it / 8 % 2 == 0) 85.0 else 115.0, 0.25) }   // 2 s low, 2 s high, ...
        assertTrue("shown $shown", shown in 93.0..107.0)
    }

    // 8 ticks = 75 W, 10 ticks = 147 W: a real change is followed within a few seconds
    @Test fun aRealChangeIsFollowedQuickly() {
        val d = S4Decoder()
        assertEquals(75, powers(d, 0, 800) { 8 }.last())
        val after = powers(d, 800, 1280) { 10 }
        assertTrue("after 3 s ${after[11]}", after[11] > 130)
        assertTrue("after 12 s ${after.last()}", after.last() in 144..151)
    }

    // coasting: v = v0 / (1 + v0 t / D), distance D ln(1 + v0 t / D). No effort, so (almost) no power.
    @Test fun coastingGivesNoPowerAlthoughThePaddleStillTurns() {
        val d = S4Decoder()
        fun ticksUpTo(i: Int) = floor(12.2 * ln(1 + 4.0 * i * 0.025 / 12.2) * 91.8).toInt()
        feed(d, 0, 160) { ticksUpTo(it + 1) - ticksUpTo(it) }
        val s = d.snapshot(159 * 0.025)
        assertTrue("speed ${s.speedMps}", s.speedMps > 2.0)      // the cube law alone would still show 30 W and more
        assertTrue("power ${s.powerW}", s.powerW <= 8)
    }

    @Test fun silenceMeansNoPower() {
        val d = S4Decoder()
        feed(d, 0, 200) { 8 }
        assertEquals(0, d.snapshot(200 * 0.025 + 4.0).powerW)
    }

    @Test fun powerScalesWithTheFillSetting() {
        val a = S4Decoder(17.0); feed(a, 0, 400) { 8 }
        val b = S4Decoder(19.0); feed(b, 0, 400) { 8 }
        assertEquals(84, b.snapshot(399 * 0.025).powerW)         // 75.4 x 1.108 = 83.5
        assertEquals(75, a.snapshot(399 * 0.025).powerW)
    }

    @Test fun elapsedFreezesWhenTheFlywheelStops() {
        val d = S4Decoder()
        d.onLine("SS", 10.0)
        d.onLine("P05", 70.0)
        assertEquals(60, d.snapshot(200.0).elapsedS)
    }

    @Test fun resetClearsTheSession() {
        val d = S4Decoder()
        feed(d, 0, 240) { 5 }
        d.reset()
        val s = d.snapshot(7.0)
        assertEquals(0L, s.strokeCount)
        assertEquals(0.0, s.distanceM, 1e-12)
        assertEquals(0, s.powerW)
    }
}
