package app.antlogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkoutTest {
    private val std = WorkoutPlan.STANDARD

    @Test fun standardPlan() {
        assertEquals("3-12-30-15", std.shorthand)
        assertEquals(170, std.ftpW)
        // 5 x 60 ramp + 3 x (12 x 30 + 11 x 15 = 525) + 2 x 240 rest + 180 cool-down = 42:15
        assertEquals(2535, std.totalS)
        assertEquals(5 + 3 * 23 + 2 + 1, std.segments.size)
    }

    @Test fun sweetSpotBlock() {
        val p = WorkoutPlan.SWEET_SPOT
        assertEquals("1-3-480-180", p.shorthand)
        assertEquals(listOf(50, 55, 60, 65, 70, 75, 80), p.rampPercents)
        assertEquals(420, p.rampSeconds)                         // 7 minutes
        // ramp 7:00, 3 x 8:00 work with 2 x 3:00 between (the last recovery is skipped), cool-down 5:00 = 42:00
        assertEquals(2520, p.totalS)
        assertEquals(7 + 3 + 2 + 1, p.segments.size)
        val work = p.segments.filter { it.phase == Phase.WORK }
        assertEquals(listOf(480, 480, 480), work.map { it.durationS })
        assertEquals(listOf(153, 153, 153), work.map { p.watts(it.percent) })    // 90 % of 170
        assertEquals(102, p.watts(p.percentOf(Phase.RECOVER)))                    // 60 %
        assertEquals(102, p.watts(p.percentOf(Phase.COOLDOWN)))
        assertEquals(85, p.watts(p.segments.first().percent))                     // the ramp starts at 50 %
        assertEquals(136, p.watts(p.segments[6].percent))                         // and ends at 80 %
        assertEquals(Phase.COOLDOWN, p.segments.last().phase)
    }

    @Test fun rampTest() {
        val p = WorkoutPlan.RAMP_TEST
        assertEquals(0, p.blocks)
        assertEquals((40..160 step 5).toList(), p.rampPercents)
        assertEquals(25, p.rampPercents.size)
        assertEquals(1500, p.rampSeconds)                       // 25 minutes
        assertEquals(1800, p.totalS)                            // and 5 minutes of cool-down
        assertEquals(26, p.segments.size)
        val breakdown = p.at(19 * 60)!!                         // the 20th minute
        assertEquals(135, breakdown.current.percent)
        assertEquals(20, breakdown.current.step)
        assertEquals(230, p.watts(breakdown.current.percent))   // 135 % of 170 W
        assertEquals(68, p.watts(p.segments.first().percent))   // 40 %
        assertEquals(272, p.watts(p.segments[24].percent))      // 160 %
        assertEquals(Segment(Phase.COOLDOWN, 1500, 300, 60), p.segments.last())
        assertEquals(p, WorkoutPlan.decode(p.encode()))
    }

    @Test fun targetsArePercentagesOfTheFtp() {
        assertEquals(204, std.watts(std.percentOf(Phase.WORK)))    // 120 % of 170
        assertEquals(85, std.watts(std.percentOf(Phase.RECOVER)))  // 50 % of 170
        assertEquals(102, std.watts(std.percentOf(Phase.REST)))    // 60 % of 170
        assertEquals(102, std.watts(std.percentOf(Phase.COOLDOWN)))
        assertEquals(111, std.watts(65))                           // 110.5 rounded up
        assertEquals(240, std.withFtp(200).watts(120))
    }

    @Test fun warmUpRisesEveryMinute() {
        assertEquals(listOf(60, 65, 70, 75, 80), std.rampPercents)
        assertEquals(300, std.rampSeconds)
        val steps = std.segments.take(5)
        assertEquals(listOf(0, 60, 120, 180, 240), steps.map { it.startS })
        assertEquals(listOf(102, 111, 119, 128, 136), steps.map { std.watts(it.percent) })
        assertEquals(listOf(1, 2, 3, 4, 5), steps.map { it.step })
        assertEquals(Phase.WORK, std.segments[5].phase)
    }

    @Test fun rampEndsExactlyAtItsEnd() {
        assertEquals(listOf(60, 75, 80), std.withRampStep(15).rampPercents)
        assertEquals(listOf(80), std.withPercent(Phase.WARMUP, 80).rampPercents)
    }

    @Test fun rampOnlyRises() {
        val up = std.withPercent(Phase.WARMUP, 90)
        assertEquals(90, up.rampToPercent)
        val down = std.withRampTo(40)
        assertEquals(40, down.percentOf(Phase.WARMUP))
        assertEquals(40, down.rampToPercent)
    }

    @Test fun positionCountsDownAndNamesTheNextSegment() {
        val start = std.at(0)!!
        assertEquals(Phase.WARMUP, start.current.phase)
        assertEquals(60, start.leftS)
        assertEquals(65, start.next!!.percent)
        assertEquals(1, std.at(299)!!.leftS)
        val work = std.at(300)!!
        assertEquals(Segment(Phase.WORK, 300, 30, 120, 1, 1), work.current)
        assertEquals(30, work.leftS)
        assertEquals(Segment(Phase.RECOVER, 330, 15, 50, 1, 1), std.at(330)!!.current)
    }

    @Test fun restTakesTheLastRecoverysPlace() {
        // one block: 12 x 30 + 11 x 15 = 525 s
        val last = std.at(300 + 524)!!
        assertEquals(12, last.current.rep)
        assertEquals(Phase.REST, last.next!!.phase)
        val rest = std.at(300 + 525)!!
        assertEquals(Phase.REST, rest.current.phase)
        assertEquals(240, rest.leftS)
        assertEquals(2, rest.next!!.block)
        assertEquals(2580, std.copy(skipLastRecover = false).totalS) // three more recoveries of 15 s
    }

    @Test fun nothingBeforeTheStartOrAfterTheEnd() {
        val end = std.at(2534)!!
        assertEquals(Phase.COOLDOWN, end.current.phase)
        assertEquals(1, end.leftS)
        assertNull(end.next)
        assertNull(std.at(2535))
        assertNull(std.at(-1))
    }

    @Test fun segmentsOfNoDurationAreLeftOut() {
        val quick = std.withBlocks(1).withReps(3).withSeconds(Phase.WARMUP, 5).withSeconds(Phase.WORK, 20)
            .withSeconds(Phase.RECOVER, 10).withSeconds(Phase.COOLDOWN, 15)
        assertEquals(120, quick.totalS) // 5 x 5 + 3 x 20 + 2 x 10 + 15
        val bare = std.withSeconds(Phase.WARMUP, 0).withSeconds(Phase.REST, 0)
        assertEquals(Phase.WORK, bare.at(0)!!.current.phase)
        assertEquals(Phase.WORK, bare.at(525)!!.current.phase) // block 2 follows at once
    }

    @Test fun valuesStayInTheirRanges() {
        assertEquals(200, std.withPercent(Phase.WORK, 250).percentOf(Phase.WORK))
        assertEquals(5, std.withSeconds(Phase.WORK, 0).secondsOf(Phase.WORK))
        assertEquals(50, std.withFtp(0).ftpW)
        assertEquals(0, std.withBlocks(-1).blocks)
        assertEquals(10, std.withBlocks(11).blocks)
        assertEquals(50, std.withReps(99).reps)
        assertEquals(1, std.withRampStep(0).rampStepPercent)
    }

    @Test fun stepsSnapToMultiples() {
        assertEquals(35, WorkoutPlan.stepped(30, 5, true, 5..600))
        assertEquals(25, WorkoutPlan.stepped(30, 5, false, 5..600))
        assertEquals(60, WorkoutPlan.stepped(15, 60, true, 0..3600))
        assertEquals(0, WorkoutPlan.stepped(15, 60, false, 0..3600))
        assertEquals(0, WorkoutPlan.stepped(0, 60, false, 0..3600))
        assertEquals(171, WorkoutPlan.stepped(170, 1, true, 50..500))
    }

    @Test fun planSurvivesTheSettingsFile() {
        val plan = std.withFtp(182).withBlocks(2).withReps(8).withSeconds(Phase.WORK, 40)
            .withPercent(Phase.RECOVER, 55).withPercent(Phase.WARMUP, 50).withRampTo(75).withRampStep(10)
            .copy(skipLastRecover = false)
        assertEquals("v2,182,2,8,0,75,10,60,40,15,240,180,50,120,55,60,60", plan.encode())
        assertEquals(plan, WorkoutPlan.decode(plan.encode()))
        assertEquals(std, WorkoutPlan.decode(null))
        assertEquals(std, WorkoutPlan.decode("v2,170"))
        assertEquals(std, WorkoutPlan.decode("3,13,1,600,30,15,300,600,90,150,70,50,80")) // the earlier watt format
        assertEquals(std, WorkoutPlan.decode("v2,a,2,8,0,75,10,60,40,15,300,600,50,120,55,50,50"))
    }

    @Test fun intervalAverageIsWorkOverTime() {
        val p = IntervalPower()
        p.add(0, 1000.0, 10.0)
        assertNull(p.watts(0))                 // one reading is not an interval yet
        p.add(0, 1100.0, 11.0)
        p.add(0, 1400.0, 12.0)
        assertEquals(200.0, p.watts(0)!!, 1e-9) // 400 J in 2 s
        assertNull(p.watts(30))
    }

    @Test fun intervalAverageStartsAnewWithEachSegment() {
        val p = IntervalPower()
        p.add(0, 0.0, 0.0)
        p.add(0, 100.0, 1.0)
        p.add(30, 600.0, 2.0)                  // the work across the change belongs to neither
        assertNull(p.watts(30))
        p.add(30, 680.0, 3.0)
        assertEquals(80.0, p.watts(30)!!, 1e-9)
    }

    @Test fun intervalAverageSkipsGapsAndRestarts() {
        val p = IntervalPower()
        p.add(0, 0.0, 0.0)
        p.add(0, 100.0, 1.0)
        p.gap()
        p.add(0, 5000.0, 60.0)                 // 59 s without data: not counted
        p.add(0, 5100.0, 61.0)
        assertEquals(100.0, p.watts(0)!!, 1e-9)
        p.add(0, 0.0, 62.0)                    // the source starts again from zero
        assertEquals(200.0 / 3, p.watts(0)!!, 1e-9)
    }

    @Test fun predictionHoldsThePresentPowerToTheEnd() {
        val p = IntervalPower()
        assertEquals(180.0, p.predicted(0, 180.0, 30.0), 0.0)   // nothing counted yet
        p.add(0, 0.0, 0.0)
        p.add(0, 1500.0, 10.0)                                  // 10 s at 150 W
        assertEquals(190.0, p.predicted(0, 210.0, 20.0), 1e-9)  // (1500 + 20 x 210) / 30
        assertEquals(150.0, p.predicted(0, 210.0, 0.0), 1e-9)   // at the end nothing can change
        assertEquals(150.0, p.predicted(0, 210.0, -0.2), 1e-9)
        assertEquals(210.0, p.predicted(30, 210.0, 15.0), 0.0)  // another segment
    }

    @Test fun arrowBandShrinksFromTenToThreePercent() {
        assertEquals(20.0, Push.band(200, 0.0), 1e-9)
        assertEquals(13.0, Push.band(200, 0.5), 1e-9)
        assertEquals(6.0, Push.band(200, 1.0), 1e-9)
        assertEquals(20.0, Push.band(200, -0.1), 1e-9)
        assertEquals(6.0, Push.band(200, 1.2), 1e-9)
    }

    @Test fun arrowOnlyOutsideTheBand() {
        assertNull(Push.needed(181.0, 200, 0.0))                  // 19 W under at the start: still fine
        assertEquals(Push.UP, Push.needed(179.0, 200, 0.0))
        assertEquals(Push.DOWN, Push.needed(221.0, 200, 0.0))
        assertNull(Push.needed(195.0, 200, 1.0))
        assertEquals(Push.UP, Push.needed(193.0, 200, 1.0))       // 7 W under at the end
        assertEquals(Push.DOWN, Push.needed(207.0, 200, 1.0))
    }

    @Test fun clockTexts() {
        assertEquals("0:05", clockText(5))
        assertEquals("41:45", clockText(2505))
        assertEquals("1:00:00", clockText(3600))
    }
}
