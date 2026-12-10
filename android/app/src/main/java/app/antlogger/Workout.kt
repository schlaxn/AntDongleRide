package app.antlogger

/**
 * The interval plan of the Train page, after the desktop app's `workout.py`: a warm-up ramp, [blocks] blocks of [reps]
 * times work and recovery with a longer rest between the blocks, and a cool-down. Unlike there, every target is a
 * percentage of the one FTP, and the warm-up raises it step by step. The plan runs on the recording's clock. Pure
 * logic, no Android.
 */
enum class Phase(
    val label: String,
    val seconds: IntRange, val secondsStep: Int, val defaultSeconds: Int,
    val percent: IntRange, val defaultPercent: Int,
) {
    /** The ramp: [defaultSeconds] is the length of one step, [defaultPercent] the first step's target. */
    WARMUP("WARM-UP", 0..600, 15, 60, 5..200, 60),
    WORK("WORK", 5..600, 5, 30, 0..200, 120),
    RECOVER("RECOVER", 0..600, 5, 15, 0..200, 50),
    REST("REST", 0..900, 30, 240, 0..200, 60),
    COOLDOWN("COOL-DOWN", 0..3600, 60, 180, 0..200, 60),
}

/** [block], [rep] and [step] (of the ramp) count from 1; 0 where the segment is not part of one. */
data class Segment(
    val phase: Phase, val startS: Int, val durationS: Int, val percent: Int,
    val block: Int = 0, val rep: Int = 0, val step: Int = 0,
) {
    val endS get() = startS + durationS
}

/** Where a plan stands: the running segment with the seconds left in it, and the one after it. */
data class PlanPosition(val current: Segment, val leftS: Int, val next: Segment?)

data class WorkoutPlan(
    val ftpW: Int = 170,
    val blocks: Int = 3,
    val reps: Int = 12,
    val seconds: Map<Phase, Int> = Phase.entries.associateWith { it.defaultSeconds },
    val percent: Map<Phase, Int> = Phase.entries.associateWith { it.defaultPercent },
    val rampToPercent: Int = 80,   // the ramp's last step
    val rampStepPercent: Int = 5,
    val skipLastRecover: Boolean = true, // the rest (or the cool-down) takes the last recovery's place
) {
    fun secondsOf(p: Phase) = seconds.getValue(p)
    fun percentOf(p: Phase) = percent.getValue(p)

    /** A percentage of the FTP in watts, rounded. */
    fun watts(percentOfFtp: Int) = (ftpW * percentOfFtp + 50) / 100

    fun withFtp(w: Int) = copy(ftpW = w.coerceIn(FTP))
    fun withBlocks(n: Int) = copy(blocks = n.coerceIn(BLOCKS))
    fun withReps(n: Int) = copy(reps = n.coerceIn(REPS))
    fun withSeconds(p: Phase, s: Int) = copy(seconds = seconds + (p to s.coerceIn(p.seconds)))

    /** For the warm-up this is the ramp's start; the ramp only rises, so its end moves along if needed. */
    fun withPercent(p: Phase, v: Int): WorkoutPlan {
        val value = v.coerceIn(p.percent)
        val plan = copy(percent = percent + (p to value))
        return if (p == Phase.WARMUP && rampToPercent < value) plan.copy(rampToPercent = value) else plan
    }

    fun withRampTo(v: Int): WorkoutPlan {
        val value = v.coerceIn(Phase.WARMUP.percent)
        val from = minOf(percentOf(Phase.WARMUP), value)
        return copy(rampToPercent = value, percent = percent + (Phase.WARMUP to from))
    }

    fun withRampStep(v: Int) = copy(rampStepPercent = v.coerceIn(RAMP_STEP))

    /** "3-12-30-15": blocks, reps, seconds of work, seconds of recovery. */
    val shorthand get() = "$blocks-$reps-${secondsOf(Phase.WORK)}-${secondsOf(Phase.RECOVER)}"

    /** The targets of the warm-up's steps: from its start in equal steps, ending exactly at [rampToPercent]. */
    val rampPercents: List<Int>
        get() {
            val list = ArrayList<Int>()
            var p = percentOf(Phase.WARMUP)
            while (p < rampToPercent) {
                list += p
                p += rampStepPercent
            }
            list += rampToPercent
            return list
        }

    val rampSeconds get() = rampPercents.size * secondsOf(Phase.WARMUP)

    /** The segments in order; those of no duration are left out. */
    val segments: List<Segment> by lazy {
        val list = ArrayList<Segment>()
        var t = 0
        fun add(p: Phase, block: Int = 0, rep: Int = 0, step: Int = 0, target: Int = percentOf(p)) {
            val d = secondsOf(p)
            if (d <= 0) return
            list += Segment(p, t, d, target, block, rep, step)
            t += d
        }
        for ((i, target) in rampPercents.withIndex()) add(Phase.WARMUP, step = i + 1, target = target)
        for (b in 1..blocks) {
            for (r in 1..reps) {
                add(Phase.WORK, b, r)
                if (!(r == reps && skipLastRecover)) add(Phase.RECOVER, b, r)
            }
            if (b < blocks) add(Phase.REST, b)
        }
        add(Phase.COOLDOWN)
        list
    }

    val totalS get() = segments.lastOrNull()?.endS ?: 0

    /** The position [elapsedS] seconds after the start; null before the start and from the end on. */
    fun at(elapsedS: Int): PlanPosition? {
        val i = segments.indexOfFirst { elapsedS >= it.startS && elapsedS < it.endS }
        if (i < 0) return null
        return PlanPosition(segments[i], segments[i].endS - elapsedS, segments.getOrNull(i + 1))
    }

    /** One line of text for the settings file. */
    fun encode(): String = (listOf(ftpW, blocks, reps, if (skipLastRecover) 1 else 0, rampToPercent, rampStepPercent) +
        Phase.entries.map { secondsOf(it) } + Phase.entries.map { percentOf(it) }).joinToString(",", prefix = "$FORMAT,")

    companion object {
        val FTP = 50..500
        val BLOCKS = 0..10 // none at all makes a plan of the ramp and the cool-down
        val REPS = 1..50
        val RAMP_STEP = 1..20
        const val PERCENT_STEP = 5
        private const val FORMAT = "v2" // v1 held watts
        private const val FIXED = 6     // the values before the per-phase ones

        /** The usual 3-12-30-15. */
        val STANDARD = WorkoutPlan()

        /** Sweet spot for rowing: 3 x 8 min at 90 % FTP with 3 min at 60 %; 60 % for rest and cool-down; ramp 50 to 80 % in 7 min. */
        val SWEET_SPOT = WorkoutPlan(
            blocks = 1, reps = 3,
            seconds = Phase.entries.associateWith { it.defaultSeconds } + (Phase.WORK to 480) + (Phase.RECOVER to 180) +
                (Phase.REST to 300) + (Phase.COOLDOWN to 300),
            percent = mapOf(
                Phase.WARMUP to 50, Phase.WORK to 90, Phase.RECOVER to 60, Phase.REST to 60, Phase.COOLDOWN to 60,
            ),
        )

        /**
         * Ramp test: no blocks, a ramp from 40 to 160 % FTP in 5 % steps of one minute (25 min), then 5 min of cool-down. The
         * FTP is expected at 75 % of the power at which the rowing breaks down, about 135 % after some 20 minutes.
         */
        val RAMP_TEST = WorkoutPlan(
            blocks = 0,
            seconds = Phase.entries.associateWith { it.defaultSeconds } + (Phase.COOLDOWN to 300),
            percent = Phase.entries.associateWith { it.defaultPercent } + (Phase.WARMUP to 40),
            rampToPercent = 160,
        )

        /** Reads [encode]'s line back; the standard plan when there is none or it is not readable. */
        fun decode(line: String?): WorkoutPlan {
            val parts = line?.split(',') ?: return STANDARD
            val n = Phase.entries.size
            if (parts.size != 1 + FIXED + 2 * n || parts[0] != FORMAT) return STANDARD
            val v = parts.drop(1).map { it.toIntOrNull() ?: return STANDARD }
            var plan = STANDARD.withFtp(v[0]).withBlocks(v[1]).withReps(v[2]).copy(skipLastRecover = v[3] != 0)
            for ((i, p) in Phase.entries.withIndex()) {
                plan = plan.withSeconds(p, v[FIXED + i]).withPercent(p, v[FIXED + n + i])
            }
            return plan.withRampTo(v[4]).withRampStep(v[5])
        }

        /** One press of - or +: to the next multiple of [step] in that direction, inside [range]. */
        fun stepped(value: Int, step: Int, up: Boolean, range: IntRange): Int {
            val next = if (up) (value / step + 1) * step else (value + step - 1) / step * step - step
            return next.coerceIn(range)
        }
    }
}

/**
 * The average power of the running segment, from the source's running total of work: the work done in the segment over
 * the time with data. Unlike an average of the shown power, which trails by two strokes, this does not carry the
 * previous segment's effort into the next one.
 */
class IntervalPower {
    private var segment = -1
    private var lastWorkJ: Double? = null
    private var lastS = 0.0
    private var workJ = 0.0
    private var timeS = 0.0

    fun reset() {
        segment = -1
        lastWorkJ = null
        workJ = 0.0
        timeS = 0.0
    }

    /** Call at every tick with data: the running segment's start, the source's total work and the time in seconds. */
    fun add(segmentStartS: Int, totalWorkJ: Double, nowS: Double) {
        if (segmentStartS != segment) {
            reset()
            segment = segmentStartS
        } else {
            lastWorkJ?.let {
                workJ += (totalWorkJ - it).coerceAtLeast(0.0) // a source that starts again from zero adds nothing
                timeS += nowS - lastS
            }
        }
        lastWorkJ = totalWorkJ
        lastS = nowS
    }

    /** No data at this tick: the time until the next one does not count. */
    fun gap() {
        lastWorkJ = null
    }

    /** Watts of the segment starting at [segmentStartS]; null while there is nothing to show for it. */
    fun watts(segmentStartS: Int): Double? = if (segmentStartS == segment && timeS > 0) workJ / timeS else null

    /**
     * Where the segment's average ends up if [currentW] is held for the [remainingS] seconds still to go. Without
     * anything counted for the segment yet, that is [currentW] itself.
     */
    fun predicted(segmentStartS: Int, currentW: Double, remainingS: Double): Double {
        if (segmentStartS != segment || timeS <= 0) return currentW
        val rest = remainingS.coerceAtLeast(0.0)
        return (workJ + currentW * rest) / (timeS + rest)
    }
}

/** Which way the power has to go to bring the segment's average to its target. */
enum class Push {
    UP, DOWN;

    companion object {
        // how far off its target the forecast may be before an arrow shows: wide while the forecast still rests mostly on
        // the present power, tight when the average is nearly settled (the user's rule)
        const val BAND_AT_START = 0.10
        const val BAND_AT_END = 0.03

        /** That share of [targetW] in watts, [progress] (0 to 1) of the way through the interval. */
        fun band(targetW: Int, progress: Double): Double =
            targetW * (BAND_AT_START + (BAND_AT_END - BAND_AT_START) * progress.coerceIn(0.0, 1.0))

        /** Null while the [predictedW] average is within the [band] around [targetW]. */
        fun needed(predictedW: Double, targetW: Int, progress: Double): Push? {
            val off = predictedW - targetW
            val allowed = band(targetW, progress)
            return if (off < -allowed) UP else if (off > allowed) DOWN else null
        }
    }
}

/** m:ss, with the hours in front from one hour on. */
fun clockText(seconds: Long): String =
    if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds % 3600 / 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)
