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

    // 9 ticks in every period: 9 / 0.025 s / 91.8 = 3.922 m/s, a stroke every 2 s
    @Test fun speedIsTheMeanOverTheLastTwoStrokes() {
        val d = S4Decoder()
        feed(d, 0, 800) { 9 }
        assertEquals(9 / 0.025 / 91.8, d.snapshot(799 * 0.025).speedMps, 1e-9)
    }

    // swinging between 6 and 10 ticks in blocks of 20 periods: over whole strokes the mean is 8 wherever the stroke is cut
    @Test fun speedDoesNotRippleWithinAStroke() {
        val d = S4Decoder()
        feed(d, 0, 700) { if (it / 20 % 2 == 0) 6 else 10 }
        val seen = (0 until 8).map { i ->
            feed(d, 700 + 10 * i, 710 + 10 * i) { if (it / 20 % 2 == 0) 6 else 10 }
            d.snapshot((709 + 10 * i) * 0.025).speedMps
        }
        for (v in seen) assertEquals(8 / 0.025 / 91.8, v, 8 / 0.025 / 91.8 * 0.03)
    }

    @Test fun speedFollowsAChangeWithinTwoStrokes() {
        val d = S4Decoder()
        feed(d, 0, 400) { 6 }
        feed(d, 400, 480) { 12 }
        assertEquals(9 / 0.025 / 91.8, d.snapshot(479 * 0.025).speedMps, 1e-9)    // two seconds in: half of the window
        feed(d, 480, 560) { 12 }
        assertEquals(12 / 0.025 / 91.8, d.snapshot(559 * 0.025).speedMps, 1e-9)   // four seconds in: all of it
    }

    @Test fun speedReadsZeroWithoutStrokes() {
        val d = S4Decoder()
        feed(d, 0, 200) { 8 }
        assertEquals(0.0, d.snapshot(9.1).speedMps, 0.0)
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

    // strokes of 2 s, so the window is 4 s = 160 periods. 8 ticks until period 320, then 10: the window holds 80 periods
    // at 8, 7 in between (8.25 ... 9.75) and 73 at 10 = 744.44 ticks^3 = 61.59 (m/s)^3; x 1.78 = 109.6 W
    @Test fun afterOneOfTwoStrokesTheChangeShowsAboutHalf() {
        val d = S4Decoder()
        feed(d, 0, 400) { if (it < 320) 8 else 10 }
        assertEquals(110, d.snapshot(399 * 0.025).powerW)
    }

    // after two strokes (and the 0.2 s of the short speed) only the new speed is left: 1.78 x 4.3573^3 = 147.3 W
    @Test fun afterTwoStrokesTheChangeIsComplete() {
        val d = S4Decoder()
        feed(d, 0, 400) { if (it < 232) 8 else 10 }
        assertEquals(147, d.snapshot(399 * 0.025).powerW)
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

    // a weak stroke and a normal one alternate (every tenth period 9 ticks in every second stroke): two strokes always
    // hold one of each, so the reading hardly moves
    @Test fun alternatingStrokesCancelOverTwo() {
        val d = S4Decoder()
        powers(d, 0, 800) { if (it / 80 % 2 == 0 && it % 10 == 0) 9 else 8 }
        val later = powers(d, 800, 1600) { if (it / 80 % 2 == 0 && it % 10 == 0) 9 else 8 }
        assertTrue("range ${later.minOrNull()}..${later.maxOrNull()}", later.maxOrNull()!! - later.minOrNull()!! <= 2)
    }

    // one stroke with every fourth period at 7 ticks (cube 8 % lower) is half of the window: about 4 % lower, 72 W,
    // and two strokes later it is gone
    @Test fun aSingleWeakStrokeCountsHalf() {
        val d = S4Decoder()
        powers(d, 0, 800) { 8 }
        val around = powers(d, 800, 1280) { if (it in 800 until 880 && it % 4 == 0) 7 else 8 }
        assertTrue("lowest ${around.minOrNull()}", around.minOrNull()!! in 71..73)
        assertEquals(75, around.last())
    }

    // the last stroke starts at 4 s, the messages stop at 5 s: the 4 s window empties, and 5 s after that stroke it is 0
    @Test fun silenceMeansNoPower() {
        val d = S4Decoder()
        feed(d, 0, 200) { 8 }
        val emptying = d.snapshot(7.0).powerW
        assertTrue("power $emptying", emptying in 30..55)         // about 2.5 s of the 4 s window still hold ticks
        assertEquals(0, d.snapshot(9.1).powerW)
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

    // 9 ticks in every period: 3.922 m/s, 1.78 v^3 = 107.4 W, so 10 s of it are 1074 J
    @Test fun workIsThePowerOverTime() {
        val d = S4Decoder()
        var atStart = 0.0
        var atEnd = 0.0
        for (i in 0 until 600) {
            feed(d, i, i + 1) { 9 }
            if (i % 10 == 9) {
                val work = d.snapshot(i * 0.025).workJ
                if (i == 199) atStart = work
                if (i == 599) atEnd = work
            }
        }
        assertEquals(1074.0, atEnd - atStart, 5.0)
    }

    // ticks without a stroke for more than 5 s (the tank spinning down) are no work, as the shown power is zero
    @Test fun aSpinningTankIsNoWork() {
        val d = S4Decoder()
        d.onLine("SS", 0.0)
        for (i in 0 until 400) {
            d.onLine("P09", i * 0.025)               // pulses only: no further stroke
            if (i % 10 == 9) d.snapshot(i * 0.025)
        }
        val before = d.snapshot(399 * 0.025).workJ   // 10 s after the only stroke
        for (i in 400 until 600) d.onLine("P09", i * 0.025)
        assertEquals(before, d.snapshot(599 * 0.025).workJ, 0.0)
        assertTrue("work $before", before in 480.0..560.0)   // the first 5 s at 107 W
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
