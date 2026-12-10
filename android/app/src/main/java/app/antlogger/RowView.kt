package app.antlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * Live page for the rower and the simulation. Always the same four values in two rows: time and stroke rate above power
 * and heart rate. With a plan they take the right half and the plan the left (the running phase, its countdown, its
 * target beside the average power so far in it, the next phase); without one they take the whole width. All numbers have
 * one size. During a recorded work interval, an arrow under the power says which way to go when holding it would miss the
 * target (see [Push]). While a simulation runs, its sliders sit beside this view, in the same two rows.
 */
class RowView(context: Context, session: () -> Training?) : DashView(context, session) {

    private val arrow = Path()

    /** For the small text: the status line. */
    override fun unit() = minOf(width / 38f, height / 17f)

    override fun onDraw(c: Canvas) {
        val s = session()
        val elapsedMs = if (s?.recording == true) s.recordedMs() else null
        if (Controls.planOn) drawPlan(c, s, elapsedMs) else drawMine(c, s, elapsedMs, 0f, numberSize(width / 2f, false, elapsedMs))
        drawStatus(c, s)
        // redraw right when the next second begins, so the countdown does not stutter
        if (elapsedMs != null && s?.paused == false) postInvalidateDelayed(1000 - elapsedMs % 1000 + 10)
    }

    private fun drawPlan(c: Canvas, s: Training?, elapsedMs: Long?) {
        val w = width.toFloat()
        val h = height.toFloat()
        val pad = w * 0.015f
        val plan = Controls.plan
        val elapsed = elapsedMs?.let { (it / 1000).toInt() }
        // before the recording the first phase is shown as it will start
        val pos = plan.at(elapsed ?: 0)
        val half = w / 2          // the plan on the left, my values on the right
        val cell = w / 4          // two columns of numbers in each half
        val size = numberSize(cell, plan.totalS >= 3600, elapsedMs)

        // the phase, on its colour
        val color = pos?.let { phaseColor(it.current.phase) } ?: track
        fill.color = color
        c.drawRoundRect(RectF(pad, h * 0.02f, half - pad, h * 0.17f), h * 0.02f, h * 0.02f, fill)
        val inner = half - 4 * pad
        val phaseName = pos?.current?.phase?.label ?: if (elapsed == null) "NO PHASES" else "DONE"
        val onColor = if (pos == null) fg else Color.BLACK
        fitted(c, phaseName, 2 * pad, h * 0.135f, h * 0.11f, inner * 0.6f, onColor)
        val count = when {
            elapsed == null -> "starts with recording"
            s?.paused == true -> "PAUSED"
            pos != null && pos.current.step > 0 -> "step ${pos.current.step}/${plan.rampPercents.size}"
            pos == null || pos.current.block == 0 -> ""
            pos.current.rep == 0 -> "block ${pos.current.block}/${plan.blocks}"
            else -> "block ${pos.current.block}/${plan.blocks} · rep ${pos.current.rep}/${plan.reps}"
        }
        fitted(c, count, half - 2 * pad, h * 0.12f, h * 0.065f, inner * 0.4f, onColor, Paint.Align.RIGHT)

        // countdown; target and the average so far; next segment
        number(c, pos?.let { clockText(it.leftS.toLong()) } ?: "-", cell, FIRST_ROW, size, cell)
        val average = pos?.let { p -> elapsed?.let { s?.intervalWatts(p.current.startS) } }
        val target = pos?.let { "${plan.watts(it.current.percent)}" } ?: "-"
        named(c, "target watt", target, 0.5f * cell, SECOND_ROW, size, cell, if (pos == null) dim else color)
        named(c, "average watt", average?.let { "${Math.round(it)}" } ?: "-", 1.5f * cell, SECOND_ROW, size, cell)
        val next = pos?.next
        val nextLine = when {
            next != null -> "next: ${next.phase.label} ${clockText(next.durationS.toLong())} · ${plan.watts(next.percent)} W"
            pos != null -> "next: DONE"
            else -> ""
        }
        val nextColor = next?.let { phaseColor(it.phase) } ?: dim
        fitted(c, nextLine, cell, h * 0.895f, h * 0.08f, half - 2 * pad, nextColor, Paint.Align.CENTER)

        fill.color = track
        c.drawRect(half - 1.5f, h * 0.04f, half + 1.5f, h * 0.9f, fill)
        drawMine(c, s, elapsedMs, half, size)

        // load only: would holding the present power miss the target at the end of this interval?
        val power = v(Metrics.POWER)
        if (s != null && elapsedMs != null && !s.paused && pos?.current?.phase == Phase.WORK && power != null) {
            val remaining = pos.current.endS - elapsedMs / 1000.0
            val end = s.predictedWatts(pos.current.startS, power, remaining)
            val progress = 1 - remaining / pos.current.durationS
            Push.needed(end, plan.watts(pos.current.percent), progress)?.let { drawArrow(c, it, half + cell / 2) }
        }
    }

    /** Under the power, centred at [x]: a green arrow up for more, a red one down for less. */
    private fun drawArrow(c: Canvas, push: Push, x: Float) {
        val top = height * 0.815f
        val bottom = height * 0.925f
        val tip = if (push == Push.UP) top else bottom
        val end = if (push == Push.UP) bottom else top
        val neck = tip + (end - tip) * 0.55f
        val head = (bottom - top) * 0.9f   // half the width of the head
        val shaft = head * 0.4f            // half the width of the shaft
        arrow.reset()
        arrow.moveTo(x, tip)
        arrow.lineTo(x + head, neck)
        arrow.lineTo(x + shaft, neck)
        arrow.lineTo(x + shaft, end)
        arrow.lineTo(x - shaft, end)
        arrow.lineTo(x - shaft, neck)
        arrow.lineTo(x - head, neck)
        arrow.close()
        fill.color = if (push == Push.UP) ok else warn
        c.drawPath(arrow, fill)
    }

    /** Time and stroke rate above power and heart rate, in two columns from [left] to the right edge. */
    private fun drawMine(c: Canvas, s: Training?, elapsedMs: Long?, left: Float, size: Float) {
        val cell = (width - left) / 2
        val first = left + cell / 2
        val second = first + cell
        val hr = v(Metrics.HEART_RATE)
        named(c, "time", elapsedMs?.let { clockText(it / 1000) } ?: "-", first, FIRST_ROW, size, cell)
        named(c, "spm", fmt(v(Metrics.CADENCE), 1), second, FIRST_ROW, size, cell)
        named(c, "watt", fmt(v(Metrics.POWER)), first, SECOND_ROW, size, cell)
        named(c, "bpm", fmt(hr), second, SECOND_ROW, size, cell, if (hr == null) warn else fg)
    }

    /** One line along the bottom, only for what needs attention (and what a bike app receives). */
    private fun drawStatus(c: Canvas, s: Training?) {
        val pad = width * 0.015f
        val line = when {
            s == null -> "Press Start on the Setup page"
            v(Metrics.POWER) == null -> s.sourceStatus
            v(Metrics.HEART_RATE) == null -> Watch.status
            Controls.bike -> s.broadcaster?.let { "Sent ${it.sent}" } ?: ""
            else -> ""
        }
        fitted(c, line, pad, height * 0.975f, minOf(sSmall(), height * 0.06f), width - 2 * pad, dim)
    }

    /** A number centred at [x] in the row [row] (a share of the height), inside a column [cell] wide. */
    private fun number(c: Canvas, value: String, x: Float, row: Float, size: Float, cell: Float, color: Int = fg) =
        fitted(c, value, x, height * row, size, cell - width * 0.015f, color, Paint.Align.CENTER)

    /** A number with its name above it. */
    private fun named(
        c: Canvas, name: String, value: String, x: Float, row: Float, size: Float, cell: Float, color: Int = fg,
    ) {
        val y = height * (row - NAME_RISE)
        fitted(c, name, x, y, height * 0.065f, cell - width * 0.015f, dim, Paint.Align.CENTER)
        number(c, value, x, row, size, cell, color)
    }

    /**
     * The one size of the numbers: the largest at which the widest of them fits a column [cell] wide, at most a quarter of
     * the height. It is worked out from the widest texts they can take, so it does not change while the values do; only a
     * time of an hour or more ([longPlan], or the recording itself) makes it smaller.
     */
    private fun numberSize(cell: Float, longPlan: Boolean, elapsedMs: Long?): Float {
        val hours = longPlan || (elapsedMs ?: 0) >= 3_600_000
        val limit = height * 0.25f
        val room = cell - width * 0.03f
        text.textSize = limit
        val widest = listOf(if (hours) "0:00:00" else "00:00", "00.0", "000").maxOf { text.measureText(it) }
        return if (widest > room) limit * room / widest else limit
    }

    /** Text of at most [size], shrunk until it fits [maxWidth]. */
    private fun fitted(
        c: Canvas, line: String, x: Float, y: Float, size: Float, maxWidth: Float, color: Int,
        align: Paint.Align = Paint.Align.LEFT,
    ) {
        text.textSize = size
        val width = text.measureText(line)
        label(c, line, x, y, if (width > maxWidth) size * maxWidth / width else size, color, align)
    }

    companion object {
        // shares of the height; the sliders beside this view use them too
        const val FIRST_ROW = 0.44f     // the baselines of the two rows of numbers
        const val SECOND_ROW = 0.79f
        private const val NAME_RISE = 0.215f // a name's baseline above its number's
        const val ROW_ABOVE = 0.27f     // a row begins this far above its baseline (the top of its name)
        const val ROW_HEIGHT = 0.28f
    }
}
